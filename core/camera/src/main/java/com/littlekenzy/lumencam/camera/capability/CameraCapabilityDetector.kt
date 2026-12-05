package com.littlekenzy.lumencam.camera.capability

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Log
import android.util.SizeF
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.CameraLens
import com.littlekenzy.lumencam.domain.model.DeviceSpecs
import com.littlekenzy.lumencam.domain.model.FloatSpan
import com.littlekenzy.lumencam.domain.model.HardwareLevel
import com.littlekenzy.lumencam.domain.model.IntSpan
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LensKind
import com.littlekenzy.lumencam.domain.model.LongSpan
import com.littlekenzy.lumencam.domain.model.SizePx
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "CapabilityDetector"

/**
 * Runtime camera discovery using CameraManager + CameraCharacteristics.
 *
 * Produces:
 *  - one [CameraCapabilities] per camera id (RAW, manual sensor, OIS, 60 fps, high speed,
 *    depth, flash, zoom/ISO/shutter ranges…),
 *  - the list of [CameraLens]es for the dynamic lens switcher. Only lenses that really
 *    exist are returned: stand-alone camera ids AND the physical sensors hidden behind a
 *    logical multi-camera (reached through CONTROL_ZOOM_RATIO, API 30+).
 */
class CameraCapabilityDetector(private val context: Context) {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    data class Result(val lenses: List<CameraLens>, val capabilities: Map<String, CameraCapabilities>)

    fun detect(): Result {
        val ids = runCatching { manager.cameraIdList.toList() }.getOrElse {
            Log.e(TAG, "cameraIdList failed", it)
            emptyList()
        }
        val caps = LinkedHashMap<String, CameraCapabilities>()
        val eqFocal = HashMap<String, Float>()
        val physicalEq = HashMap<String, List<Float>>()
        val depthOnly = HashSet<String>()

        for (id in ids) {
            val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val available = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            val backwardCompatible = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in available
            val depth = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in available
            if (!backwardCompatible) {
                if (depth) depthOnly.add(id)
                continue
            }
            caps[id] = readCapabilities(id, ch, available)
            eqFocal[id] = equivalentFocal(ch)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in available
            ) {
                physicalEq[id] = ch.physicalCameraIds.mapNotNull { pid ->
                    runCatching { equivalentFocal(manager.getCameraCharacteristics(pid)) }.getOrNull()
                }.filter { it > 0f }
            }
        }

        // A separate depth camera enables depth/portrait hints on the back cameras.
        if (depthOnly.isNotEmpty()) {
            caps.replaceAll { _, c -> if (c.facing == LensFacing.BACK) c.copy(supportsDepth = true) else c }
        }

        return Result(buildLenses(caps, eqFocal, physicalEq), caps)
    }

    private fun readCapabilities(id: String, ch: CameraCharacteristics, available: IntArray): CameraCapabilities {
        val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> LensFacing.FRONT
            CameraCharacteristics.LENS_FACING_BACK -> LensFacing.BACK
            else -> LensFacing.EXTERNAL
        }
        val level = when (ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> HardwareLevel.LEGACY
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> HardwareLevel.LIMITED
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> HardwareLevel.FULL
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> HardwareLevel.LEVEL_3
            else -> HardwareLevel.EXTERNAL
        }
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { IntSpan(it.lower, it.upper) }.orEmpty()
        val highSpeed = runCatching { map?.highSpeedVideoFpsRanges?.maxOfOrNull { it.upper } ?: 0 }.getOrDefault(0)
        val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val vstabModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        val vstab = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in vstabModes
        val pstab = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in vstabModes
        val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { FloatSpan(it.lower, it.upper) }
        } else null
        val maxDigital = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in available
        val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val ev = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val iso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        fun largest(sizes: Array<android.util.Size>?) =
            sizes?.maxByOrNull { it.width.toLong() * it.height }?.let { SizePx(it.width, it.height) }

        return CameraCapabilities(
            cameraId = id,
            facing = facing,
            hardwareLevel = level,
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            supportsRaw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in available &&
                map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true,
            supportsManualSensor = manualSensor,
            supportsManualFocus = manualSensor && minFocus > 0f,
            supportsManualWhiteBalance = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in available,
            supportsOis = ois,
            supportsVideoStabilization = vstab,
            supportsPreviewStabilization = pstab,
            supports60Fps = fpsRanges.any { it.upper >= 60 },
            supportsHighSpeed = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO in available && highSpeed >= 120,
            maxHighSpeedFps = highSpeed,
            supportsDepth = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in available,
            supportsLogicalMultiCamera = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in available,
            hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            zoomRange = zoom ?: FloatSpan(1f, maxDigital),
            isoRange = iso?.let { IntSpan(it.lower, it.upper) },
            exposureTimeRangeNs = exp?.let { LongSpan(it.lower, it.upper) },
            minFocusDistanceDiopters = minFocus,
            evRange = ev?.let { IntSpan(it.lower, it.upper) } ?: IntSpan(0, 0),
            evStep = evStep,
            aeFpsRanges = fpsRanges,
            maxAeFps = fpsRanges.maxOfOrNull { it.upper } ?: 30,
            maxPreviewSize = largest(map?.getOutputSizes(SurfaceTexture::class.java)),
            maxJpegSize = largest(map?.getOutputSizes(ImageFormat.JPEG)),
            rawSize = largest(map?.getOutputSizes(ImageFormat.RAW_SENSOR)),
        )
    }

    /** 35 mm-equivalent focal length = f * 43.27 / sensor diagonal (mm). */
    private fun equivalentFocal(ch: CameraCharacteristics): Float {
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return 0f
        val size: SizeF = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diag = sqrt(size.width * size.width + size.height * size.height)
        return if (diag > 0f) f * 43.27f / diag else 0f
    }

    private fun buildLenses(
        caps: Map<String, CameraCapabilities>,
        eqFocal: Map<String, Float>,
        physicalEq: Map<String, List<Float>>,
    ): List<CameraLens> {
        val lenses = ArrayList<CameraLens>()
        val backIds = caps.values.filter { it.facing == LensFacing.BACK }.map { it.cameraId }
        val mainId = backIds.firstOrNull()

        if (mainId != null) {
            val main = caps.getValue(mainId)
            val mainEq = eqFocal[mainId]?.takeIf { it > 0f } ?: 26f
            lenses += CameraLens("back-wide", mainId, LensFacing.BACK, LensKind.WIDE, "1", 1f, 0f, mainEq)

            // Virtual lenses behind a logical multi-camera, reached through zoom ratio.
            var hasUw = false
            if (main.zoomRange.lower < 0.95f) {
                lenses += CameraLens("back-uw", mainId, LensFacing.BACK, LensKind.ULTRA_WIDE,
                    formatRatio(main.zoomRange.lower), main.zoomRange.lower, 0f, mainEq * main.zoomRange.lower)
                hasUw = true
            }
            val teleRatios = physicalEq[mainId].orEmpty()
                .map { it / mainEq }
                .filter { it > 1.6f && it <= main.zoomRange.upper }
                .map { (it * 2).roundToInt() / 2f }
                .distinct()
                .sorted()
            teleRatios.forEach { r ->
                lenses += CameraLens("back-tele-$r", mainId, LensFacing.BACK, LensKind.TELEPHOTO, formatRatio(r), r, 0f, mainEq * r)
            }

            // Stand-alone back cameras published with their own id.
            backIds.drop(1).forEach { id ->
                val eq = eqFocal[id] ?: 0f
                val ratio = if (eq > 0f) eq / mainEq else 1f
                val kind = when {
                    ratio < 0.8f -> LensKind.ULTRA_WIDE
                    ratio > 1.6f -> LensKind.TELEPHOTO
                    else -> null // duplicate wide (e.g. macro/mono aux) – not user facing
                }
                if (kind == LensKind.ULTRA_WIDE && hasUw) return@forEach
                if (kind == LensKind.TELEPHOTO && teleRatios.any { abs(it - ratio) < 0.4f }) return@forEach
                if (kind != null) {
                    lenses += CameraLens("cam-$id", id, LensFacing.BACK, kind, formatRatio(ratio), 1f, 0f, eq)
                    if (kind == LensKind.ULTRA_WIDE) hasUw = true
                }
            }
        }

        caps.values.firstOrNull { it.facing == LensFacing.FRONT }?.let {
            lenses += CameraLens("front", it.cameraId, LensFacing.FRONT, LensKind.FRONT, "Front", 1f, 0f, eqFocal[it.cameraId] ?: 0f)
        }
        caps.values.filter { it.facing == LensFacing.EXTERNAL }.forEach {
            lenses += CameraLens("ext-${it.cameraId}", it.cameraId, LensFacing.EXTERNAL, LensKind.EXTERNAL, "USB", 1f)
        }
        // Back lenses ordered by field of view (widest first) for the switcher.
        return lenses.sortedWith(compareBy<CameraLens> { it.facing.ordinal }.thenBy { lensOrder(it) })
    }

    private fun lensOrder(l: CameraLens): Float = when (l.kind) {
        LensKind.ULTRA_WIDE -> 0f
        LensKind.WIDE -> 1f
        LensKind.TELEPHOTO -> 2f + l.zoomRatio + l.equivalentFocalMm / 1000f
        else -> 10f
    }

    private fun formatRatio(r: Float): String =
        if (abs(r - r.roundToInt()) < 0.05f) r.roundToInt().toString() else String.format(Locale.US, "%.1f", r).trimEnd('0').trimEnd('.')

    /** Reads RAM / CPU / GLES facts for the tier classifier. */
    fun readSpecs(caps: Collection<CameraCapabilities>): DeviceSpecs {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val cores = Runtime.getRuntime().availableProcessors()
        val maxFreqKhz = (0 until cores).maxOfOrNull { i ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toInt()
            }.getOrDefault(0)
        } ?: 0
        val mpc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0
        val gles = am.deviceConfigurationInfo.reqGlEsVersion shr 16
        val best = caps.filter { it.facing == LensFacing.BACK }.maxByOrNull { it.hardwareLevel.rank }?.hardwareLevel
            ?: caps.maxByOrNull { it.hardwareLevel.rank }?.hardwareLevel
            ?: HardwareLevel.LEGACY
        return DeviceSpecs(
            totalRamMb = mem.totalMem / (1024 * 1024),
            cpuCores = cores,
            maxCpuFreqMhz = maxFreqKhz / 1000,
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = am.isLowRamDevice,
            mediaPerformanceClass = mpc,
            bestHardwareLevel = best,
            glesVersionMajor = gles,
        )
    }

    /** Focal length / sensor width & height ratios used by gyro EIS (pinhole model). */
    fun focalRatios(cameraId: String): Pair<Float, Float>? = runCatching {
        val ch = manager.getCameraCharacteristics(cameraId)
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        // Sensor is landscape; in a portrait viewfinder the short side is horizontal.
        (f / size.height) to (f / size.width)
    }.getOrNull()

    /** Physical sensor long-edge / short-edge aspect ratio (typically 4/3 = 1.333). */
    fun sensorAspect(cameraId: String): Float? = runCatching {
        val ch = manager.getCameraCharacteristics(cameraId)
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        if (size.width <= 0f || size.height <= 0f) return null
        maxOf(size.width, size.height) / minOf(size.width, size.height)
    }.getOrNull()
}
