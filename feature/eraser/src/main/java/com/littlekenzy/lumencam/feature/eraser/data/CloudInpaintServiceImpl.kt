package com.littlekenzy.lumencam.feature.eraser.data

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.domain.CloudInpaintService

/**
 * Default placeholder implementation of [CloudInpaintService] (Section 9).
 *
 * Strictly offline and ships with zero hard-coded API keys. A backend endpoint can be plugged
 * in by binding a real implementation in Hilt without touching any UI or domain use case.
 */
class PlaceholderCloudInpaintService : CloudInpaintService {
    override val isConfigured: Boolean = false

    override suspend fun inpaintHighRes(
        image: Bitmap,
        mask: ByteArray,
        maskW: Int,
        maskH: Int,
        variationSeed: Int,
    ): Result<Bitmap> = Result.failure(
        IllegalStateException("Cloud enhancement backend is not configured; continuing offline on-device."),
    )
}
