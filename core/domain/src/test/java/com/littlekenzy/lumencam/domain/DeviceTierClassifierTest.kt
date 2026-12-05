package com.littlekenzy.lumencam.domain

import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceSpecs
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.DeviceTierClassifier
import com.littlekenzy.lumencam.domain.model.FeatureFlags
import com.littlekenzy.lumencam.domain.model.HardwareLevel
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.usecase.GetAvailableModesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTierClassifierTest {

    private fun specs(ramMb: Long, cores: Int, mhz: Int, level: HardwareLevel, sdk: Int, mpc: Int = 0, lowRam: Boolean = false) =
        DeviceSpecs(ramMb, cores, mhz, sdk, lowRam, mpc, level, 3)

    @Test
    fun budgetPhoneIsLow() {
        assertEquals(DeviceTier.LOW, DeviceTierClassifier.classify(specs(2048, 4, 1400, HardwareLevel.LEGACY, 24)))
    }

    @Test
    fun midRangePhoneIsMid() {
        assertEquals(DeviceTier.MID, DeviceTierClassifier.classify(specs(6144, 8, 2200, HardwareLevel.LIMITED, 30)))
    }

    @Test
    fun flagshipIsHigh() {
        assertEquals(DeviceTier.HIGH, DeviceTierClassifier.classify(specs(12288, 8, 3200, HardwareLevel.LEVEL_3, 34, mpc = 34)))
    }

    @Test
    fun lowRamFlagForcesLowTier() {
        assertEquals(DeviceTier.LOW, DeviceTierClassifier.classify(specs(12288, 8, 3200, HardwareLevel.LEVEL_3, 34, lowRam = true)))
    }

    @Test
    fun unsupportedModesAreHidden() {
        val caps = CameraCapabilities(
            cameraId = "0", facing = LensFacing.BACK, hardwareLevel = HardwareLevel.LEGACY, sensorOrientation = 90,
            supportsRaw = false, supportsManualSensor = false, supportsManualFocus = false,
            supportsManualWhiteBalance = false, supportsOis = false, supportsVideoStabilization = false,
            supports60Fps = false, supportsHighSpeed = false, maxHighSpeedFps = 0, supportsDepth = false,
            supportsLogicalMultiCamera = false, hasFlash = false, maxAeFps = 30,
        )
        val modes = GetAvailableModesUseCase()(FeatureFlags(), caps)
        assertTrue(CaptureMode.PHOTO in modes)
        assertTrue(CaptureMode.VIDEO in modes)
        assertFalse(CaptureMode.PRO in modes)
        assertFalse(CaptureMode.SLOW_MOTION in modes)
    }
}
