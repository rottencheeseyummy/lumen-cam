package com.littlekenzy.lumencam.feature.cleanshot.data

import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotResult
import java.io.File

/**
 * In-process handoff cache between Clean Shot capture -> Clean Shot Review Screen -> Magic Eraser Fix Area.
 */
class CleanShotSessionCache {
    @Volatile var latestResult: CleanShotResult? = null
    @Volatile var exportedForEraserFile: File? = null

    fun clear() {
        latestResult = null
        exportedForEraserFile?.delete()
        exportedForEraserFile = null
    }
}
