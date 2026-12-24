package com.littlekenzy.lumencam.domain.camera

import com.littlekenzy.lumencam.domain.model.PhotoRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.io.File

/** Motion clip of a Live Photo; the still was exposed [stillUs] into [file]. */
data class LiveClip(val file: File, val stillUs: Long) {
    companion object {
        /** Motion kept from before the photo was taken. */
        const val PRE_ROLL_MS = 1_500L

        /** Motion kept from after the photo was taken. */
        const val POST_ROLL_MS = 1_500L
    }
}

/**
 * Reports when the still was really exposed, which can be long after the tap (autofocus, flash).
 * Pass [watch]ed requests to the camera and call [mark] once the photo has been delivered, in case
 * the backend never announced the start of the exposure.
 */
class ShutterMark {
    private val exposed = CompletableDeferred<Long>()

    /** Exposure start on the [System.nanoTime] clock. */
    val exposedAtNs: Deferred<Long> get() = exposed

    fun mark() {
        exposed.complete(System.nanoTime())
    }

    fun watch(request: PhotoRequest): PhotoRequest = request.copy(
        onCaptureStarted = {
            mark()
            request.onCaptureStarted?.invoke()
        },
    )
}

/** Records the motion around [shutter] into a new file in [dir], or returns null if there is none. */
suspend fun LivePhotoRecorder.recordAround(shutter: ShutterMark, dir: File, orientationHint: Int): LiveClip? {
    val file = File(dir, "live_${System.nanoTime()}.mp4")
    val stillUs = capture(
        output = file,
        orientationHint = orientationHint,
        shutterNs = shutter.exposedAtNs,
        postRollMs = LiveClip.POST_ROLL_MS,
        preRollMs = LiveClip.PRE_ROLL_MS,
    )
    if (stillUs != null && file.length() > 0L) return LiveClip(file, stillUs)
    file.delete()
    return null
}
