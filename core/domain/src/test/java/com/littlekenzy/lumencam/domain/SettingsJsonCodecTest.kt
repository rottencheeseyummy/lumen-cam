package com.littlekenzy.lumencam.domain

import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.CurvePoint
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.SettingsJsonCodec
import com.littlekenzy.lumencam.domain.model.ShutterSoundStyle
import com.littlekenzy.lumencam.domain.model.StabilizationMode
import com.littlekenzy.lumencam.domain.model.SuperResZoomMode
import com.littlekenzy.lumencam.domain.model.ThemeMode
import com.littlekenzy.lumencam.domain.model.TimerMode
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.model.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class SettingsJsonCodecTest {

    @Test
    fun roundTripPreservesEverySettingAcrossUpdates() {
        val original = AppSettings(
            tierOverride = DeviceTier.HIGH,
            saveRawWithJpeg = true,
            geotag = true,
            showGrid = false,
            showLevel = false,
            stabilization = StabilizationMode.GYRO_EIS,
            livePhoto = true,
            superResZoomMode = SuperResZoomMode.ALWAYS,
            force100xZoom = false,
            videoResolution = VideoResolution.UHD,
            videoFps = 60,
            shutterSound = true,
            shutterSoundStyle = ShutterSoundStyle.SOFT,
            shutterVolume = 0.42f,
            haptics = false,
            themeMode = ThemeMode.DARK,
            showPerformanceHud = true,
            preferCamera2 = true,
            jpegQuality = 98,
            aspectRatio = AspectRatioMode.RATIO_16_9,
            lastFilterId = "pro_cine",
            volumeKeyShutter = false,
            mirrorFrontPhotos = false,
            glassReflectivity = 0.68f,
            lastCaptureMode = CaptureMode.VIDEO,
            flashMode = FlashMode.AUTO,
            timerMode = TimerMode.THREE,
            hdrEnabled = true,
            focusPeaking = true,
            zebraStripes = true,
            histogramEnabled = true,
            filterIntensity = 0.75f,
            portraitStrength = 0.65f,
            lookAdjustments = LookAdjustments.PRO_VIDEO,
            toneCurve = ToneCurve(
                master = listOf(CurvePoint(0f, 0.02f), CurvePoint(0.35f, 0.28f), CurvePoint(1f, 0.98f)),
            ),
        )

        val encoded = SettingsJsonCodec.encode(original)
        val decoded = SettingsJsonCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun olderVersionPartialJsonKeepsExistingValuesAndFillsNewDefaults() {
        val oldJson = """{"schema":1,"stabilization":"GYRO_EIS","videoFps":60,"shutterVolume":0.35,"lastFilterId":"amber"}"""
        val decoded = SettingsJsonCodec.decode(oldJson)
        assertNotNull(decoded)
        assertEquals(StabilizationMode.GYRO_EIS, decoded!!.stabilization)
        assertEquals(60, decoded.videoFps)
        assertEquals(0.35f, decoded.shutterVolume, 0.001f)
        assertEquals("amber", decoded.lastFilterId)
        // New fields default cleanly without wiping old preferences
        assertEquals(CaptureMode.PHOTO, decoded.lastCaptureMode)
        assertEquals(ShutterSoundStyle.CLASSIC, decoded.shutterSoundStyle)
        assertEquals(SuperResZoomMode.AUTO, decoded.superResZoomMode)
        assertEquals(true, decoded.force100xZoom)
    }
}
