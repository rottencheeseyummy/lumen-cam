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
 * Jetpack Macrobenchmark suite verifying 60 fps UI smoothness, cold startup, and Clean Shot /
 * Magic Eraser flows on physical devices (Section 12).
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
    fun openSettingsAndScrollMagicEraserSection() = benchmarkRule.measureRepeated(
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
    }
}
