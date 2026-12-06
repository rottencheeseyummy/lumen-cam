package com.littlekenzy.lumencam.feature.livetovideo.engine

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.livetovideo.domain.EncoderCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runtime hardware encoder capability probe, storage verifier, and thermal/battery guard.
 * Never assumes 4K, HEVC, HDR or 60 fps support — degrades gracefully on API 24+.
 */
@Singleton
class EncoderCapabilityProbe @Inject constructor(
    @ApplicationContext private val context: Context,
    private val interpolator: FrameInterpolator,
) {
    @Volatile private var cachedTier: DeviceTier? = null
    @Volatile private var cachedCaps: EncoderCapabilities? = null

    data class ThermalBatteryStatus(
        val isOverheating: Boolean,
        val batteryPercent: Int,
        val isLowBattery: Boolean,
        val warningMessage: String?,
    ) {
        val shouldThrottle: Boolean get() = isOverheating || isLowBattery
    }

    data class StorageCheck(
        val availableBytes: Long,
        val requiredBytes: Long,
        val hasEnoughSpace: Boolean,
    )

    fun probe(tier: DeviceTier): EncoderCapabilities {
        val existing = cachedCaps
        if (existing != null && cachedTier == tier) return existing

        val codecs = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }
            .getOrDefault(emptyArray())

        val avcEncoders = codecs.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
        val hevcEncoders = codecs.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } }

        val hwAvc = avcEncoders.firstOrNull { isHardware(it) }
        val bestAvc = hwAvc ?: avcEncoders.firstOrNull()
        val hwHevc = hevcEncoders.firstOrNull { isHardware(it) }
        val bestHevc = hwHevc ?: hevcEncoders.firstOrNull()

        val avcCaps = bestAvc?.let { runCatching { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }.getOrNull() }
        val hevcCaps = bestHevc?.let { runCatching { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() }
        val hevcVideo = hevcCaps?.videoCapabilities

        val supports4kAvc = avcCaps?.isSizeSupported(3840, 2160) == true || avcCaps?.isSizeSupported(2160, 3840) == true
        val supports4kHevc = hevcVideo?.isSizeSupported(3840, 2160) == true || hevcVideo?.isSizeSupported(2160, 3840) == true
        val supports1440p = avcCaps?.isSizeSupported(2560, 1440) == true || hevcVideo?.isSizeSupported(2560, 1440) == true
        val supports1080p60 = avcCaps?.areSizeAndRateSupported(1920, 1080, 60.0) == true ||
            hevcVideo?.areSizeAndRateSupported(1920, 1080, 60.0) == true
        val supports4k60 = hevcVideo?.areSizeAndRateSupported(3840, 2160, 60.0) == true ||
            avcCaps?.areSizeAndRateSupported(3840, 2160, 60.0) == true

        val supportsHdrHlg = tier == DeviceTier.HIGH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            hevcCaps?.profileLevels?.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
            } == true

        val maxBitrate = maxOf(
            avcCaps?.bitrateRange?.upper ?: 20_000_000,
            hevcVideo?.bitrateRange?.upper ?: 20_000_000,
        ).coerceIn(10_000_000, 100_000_000)

        return EncoderCapabilities(
            tier = tier,
            supportsAvcHardware = hwAvc != null,
            supportsHevcHardware = hwHevc != null,
            supportsHevcAny = bestHevc != null,
            supports4kAvc = supports4kAvc && tier != DeviceTier.LOW,
            supports4kHevc = supports4kHevc && tier != DeviceTier.LOW,
            supports1440p = supports1440p && tier != DeviceTier.LOW,
            supports1080p60 = supports1080p60 && tier != DeviceTier.LOW,
            supports4k60 = supports4k60 && tier == DeviceTier.HIGH,
            supportsHdrHlg = supportsHdrHlg,
            maxBitrateBps = maxBitrate,
            avcEncoderName = bestAvc?.name ?: "c2.android.avc.encoder",
            hevcEncoderName = bestHevc?.name,
            mlInterpolationAvailable = interpolator.isMlModelAvailable(),
            gpuOpticalFlowAvailable = true,
        ).also {
            cachedTier = tier
            cachedCaps = it
        }
    }

    fun checkThermalAndBattery(): ThermalBatteryStatus {
        val overheating = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val st = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            st >= PowerManager.THERMAL_STATUS_MODERATE
        } else false

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: 100
        val charging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) bm?.isCharging == true else false
        val lowBatt = pct < 15 && !charging

        val msg = when {
            overheating && lowBatt -> "Device is warm and battery is $pct%. Lower quality recommended."
            overheating -> "Device is warm. Preview reduced; continue export at lower quality?"
            lowBatt -> "Battery is low ($pct%). Continue export at lower quality?"
            else -> null
        }
        return ThermalBatteryStatus(overheating, pct, lowBatt, msg)
    }

    fun checkStorage(requiredBytes: Long): StorageCheck {
        val avail = runCatching {
            val st = StatFs(context.cacheDir.absolutePath)
            st.availableBytes
        }.getOrDefault(Long.MAX_VALUE)
        // Require 2.5x headroom for temporary mux + fast-start rewrite
        val needed = (requiredBytes * 2.5).toLong().coerceAtLeast(16L * 1024L * 1024L)
        return StorageCheck(avail, needed, avail >= needed)
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        val n = info.name.lowercase()
        return !n.startsWith("omx.google.") && !n.startsWith("c2.android.") && !n.contains(".sw.")
    }
}
