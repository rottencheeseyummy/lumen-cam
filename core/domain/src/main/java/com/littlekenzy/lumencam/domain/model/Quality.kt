package com.littlekenzy.lumencam.domain.model

/** Adaptive quality tier. */
enum class DeviceTier { LOW, MID, HIGH }

/**
 * Concrete rendering/capture budget derived from a [DeviceTier]. The renderer and the
 * camera controllers only ever read this object, so changing the tier (auto or manual)
 * immediately re-budgets the whole pipeline.
 */
data class QualityProfile(
    val tier: DeviceTier,
    /** Max long edge of the camera preview stream in px. */
    val previewMaxLongEdge: Int,
    /** Enable the expensive shader branches (grain, high quality LUT interpolation, sharpen). */
    val heavyShaders: Boolean,
    /** Real refraction + blur liquid glass over the preview (GPU composite). */
    val glassRefraction: Boolean,
    /** Blur radius budget for glass/portrait passes, expressed as downsample factor. */
    val blurDownsample: Int,
    val portraitBlur: Boolean,
    val livePhoto: Boolean,
    val focusPeaking: Boolean,
    val histogram: Boolean,
    val maxVideoLongEdge: Int,
    val allow60FpsVideo: Boolean,
    /** Long edge cap for GPU photo post-processing (protects RAM on low-end devices). */
    val maxProcessLongEdge: Int,
) {
    companion object {
        fun forTier(tier: DeviceTier): QualityProfile = when (tier) {
            DeviceTier.LOW -> QualityProfile(
                tier = tier,
                previewMaxLongEdge = 1280,
                heavyShaders = false,
                glassRefraction = false,
                blurDownsample = 8,
                portraitBlur = false,
                livePhoto = false,
                focusPeaking = false,
                histogram = false,
                maxVideoLongEdge = 1280,
                allow60FpsVideo = false,
                maxProcessLongEdge = 2560,
            )
            DeviceTier.MID -> QualityProfile(
                tier = tier,
                previewMaxLongEdge = 1920,
                heavyShaders = false,
                glassRefraction = true,
                blurDownsample = 4,
                portraitBlur = true,
                livePhoto = true,
                focusPeaking = true,
                histogram = true,
                maxVideoLongEdge = 3840,
                allow60FpsVideo = true,
                maxProcessLongEdge = 4096,
            )
            DeviceTier.HIGH -> QualityProfile(
                tier = tier,
                previewMaxLongEdge = 1920,
                heavyShaders = true,
                glassRefraction = true,
                blurDownsample = 4,
                portraitBlur = true,
                livePhoto = true,
                focusPeaking = true,
                histogram = true,
                maxVideoLongEdge = 3840,
                allow60FpsVideo = true,
                maxProcessLongEdge = 8192,
            )
        }
    }
}

/**
 * Pure scoring function that turns hardware facts into a tier. Kept free of Android
 * APIs so it is covered by JVM unit tests (see DeviceTierClassifierTest).
 *
 * Score components (0..100):
 *  - RAM         up to 35 pts  (>= 8 GB full marks)
 *  - CPU         up to 25 pts  (cores * max frequency)
 *  - Camera HAL  up to 20 pts  (LEGACY .. LEVEL_3)
 *  - OS/PerfClass up to 20 pts (Media Performance Class is a strong OEM-certified signal)
 */
object DeviceTierClassifier {
    fun score(specs: DeviceSpecs): Int {
        val ramGb = specs.totalRamMb / 1024f
        val ram = when {
            ramGb >= 8f -> 35
            ramGb >= 6f -> 28
            ramGb >= 4f -> 20
            ramGb >= 3f -> 12
            else -> 4
        }
        val ghz = if (specs.maxCpuFreqMhz > 0) specs.maxCpuFreqMhz / 1000f else 1.8f
        val cpuRaw = specs.cpuCores * ghz // e.g. 8 * 2.8 = 22.4
        val cpu = when {
            cpuRaw >= 20f -> 25
            cpuRaw >= 15f -> 19
            cpuRaw >= 10f -> 12
            else -> 5
        }
        val hal = when (specs.bestHardwareLevel) {
            HardwareLevel.LEVEL_3 -> 20
            HardwareLevel.FULL -> 15
            HardwareLevel.LIMITED, HardwareLevel.EXTERNAL -> 8
            HardwareLevel.LEGACY -> 2
        }
        val os = when {
            specs.mediaPerformanceClass >= 33 -> 20
            specs.mediaPerformanceClass >= 31 -> 16
            specs.mediaPerformanceClass >= 30 -> 12
            specs.sdkInt >= 31 -> 9
            specs.sdkInt >= 28 -> 6
            else -> 2
        }
        var total = ram + cpu + hal + os
        if (specs.isLowRamDevice) total = minOf(total, 30)
        if (specs.glesVersionMajor < 3) total = minOf(total, 20)
        return total.coerceIn(0, 100)
    }

    fun classify(specs: DeviceSpecs): DeviceTier {
        val s = score(specs)
        return when {
            s >= 70 -> DeviceTier.HIGH
            s >= 42 -> DeviceTier.MID
            else -> DeviceTier.LOW
        }
    }
}
