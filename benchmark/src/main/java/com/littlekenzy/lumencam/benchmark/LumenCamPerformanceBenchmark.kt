package com.littlekenzy.lumencam.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Jetpack Macrobenchmark suite verifying 60 fps UI smoothness, cold startup, Magic Eraser /
 * Clean Shot settings, and Live to Video editor preview & settings performance (Section 13).
 *
 * Run on a connected device via:
 *   ./gradlew :benchmark:connectedBenchmarkAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class LumenCamPerformanceBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupAndCameraPreviewFrames() = benchmarkRule.measureRepeated(
        packageName = "com.littlekenzy.lumencam",
        metrics = listOf(StartupTimingMetric(), FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 3,
        startupMode = StartupMode.COLD,
    ) {
        pressHome()
        startActivityAndWait()
        device.wait(Until.hasObject(By.descContains("Settings")), 5_000)
    }

    @Test
    fun openSettingsAndScrollMagicEraserAndLiveToVideoSections() = benchmarkRule.measureRepeated(
        packageName = "com.littlekenzy.lumencam",
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 3,
        startupMode = StartupMode.WARM,
    ) {
        startActivityAndWait()
        val settingsBtn = device.wait(Until.findObject(By.desc("Settings")), 5_000)
        settingsBtn?.click()
        device.wait(Until.hasObject(By.text("Magic Eraser & Clean Shot")), 4_000)
        device.swipe(500, 1600, 500, 400, 20)
        device.wait(Until.hasObject(By.text("Live to Video")), 4_000)
    }

    @Test
    fun openGalleryAndLaunchLiveToVideoEditorPreview() = benchmarkRule.measureRepeated(
        packageName = "com.littlekenzy.lumencam",
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 3,
        startupMode = StartupMode.WARM,
    ) {
        startActivityAndWait()
        val galleryBtn = device.wait(Until.findObject(By.descContains("Gallery")), 5_000)
        galleryBtn?.click()
        val makeVideoBtn = device.wait(Until.findObject(By.text("Make Video")), 4_000)
        makeVideoBtn?.click()
        device.wait(Until.hasObject(By.text("Duration")), 4_000)
        // Exercise tab switching (Duration -> Quality -> Export) to verify steady 60 fps UI
        device.findObject(By.text("Quality"))?.click()
        device.wait(Until.hasObject(By.text("Resolution")), 2_000)
        device.findObject(By.text("Export"))?.click()
        device.wait(Until.hasObject(By.text("Export Summary")), 2_000)
    }

    @Test
    fun openLutStudioScrollLibraryAndSwitchLookBuilderTabs() = benchmarkRule.measureRepeated(
        packageName = "com.littlekenzy.lumencam",
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 3,
        startupMode = StartupMode.WARM,
    ) {
        startActivityAndWait()
        val lutBtn = device.wait(Until.findObject(By.desc("Open LUT Studio")), 5_000)
        lutBtn?.click()
        device.wait(Until.hasObject(By.text("LUT Studio")), 4_000)
        // Scroll library and exercise Look Builder + Community tabs for 60 fps verification
        device.swipe(500, 1500, 500, 400, 20)
        device.findObject(By.text("Look Builder"))?.click()
        device.wait(Until.hasObject(By.text("Colour")), 3_000)
        device.findObject(By.text("Quality"))?.click()
        device.findObject(By.text("HDR"))?.click()
        device.findObject(By.text("Cinematic"))?.click()
        device.findObject(By.text("Community"))?.click()
        device.wait(Until.hasObject(By.text("Community LUTs (GitHub)")), 3_000)
    }
}
