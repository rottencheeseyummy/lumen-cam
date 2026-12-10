package com.littlekenzy.lumencam.ui.gallery

import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import com.littlekenzy.lumencam.domain.model.MediaItem as GalleryMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Full video player with transport controls for [MediaType.VIDEO] items.
 * The player is released when the composable leaves the composition.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayer(
    uri: String,
    modifier: Modifier = Modifier,
    autoPlay: Boolean = true,
    fillCrop: Boolean = false,
) {
    val context = LocalContext.current
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
            setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = autoPlay
            prepare()
        }
    }
    LaunchedEffect(player, autoPlay) {
        player.playWhenReady = autoPlay
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = true
                resizeMode = if (fillCrop) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                this.player = player
            }
        },
        update = { it.player = player },
    )
}

/**
 * TextureView-backed Live Photo / Android Motion Photo motion player.
 *
 * Accepts either a single-file Android Motion Photo ([GalleryMediaItem.isMotionPhoto], where
 * the MP4 is embedded inside the JPEG after EOI) or a legacy companion clip URI. Embedded
 * clips are extracted lazily into private app cache (never creating a separate MediaStore
 * video) and pre-buffered on the active viewer page so holding starts motion immediately.
 */
@Composable
fun LivePhotoOverlay(
    item: GalleryMediaItem,
    playing: Boolean,
    modifier: Modifier = Modifier,
    fillCrop: Boolean = false,
) {
    val context = LocalContext.current
    var resolvedUri by remember(item.id, item.sizeBytes, item.liveVideoUri) {
        mutableStateOf(item.liveVideoUri?.let(Uri::parse))
    }

    LaunchedEffect(item.id, item.sizeBytes, item.isMotionPhoto, item.liveVideoUri) {
        if (resolvedUri == null && item.isMotionPhoto) {
            resolvedUri = withContext(Dispatchers.IO) {
                runCatching {
                    extractMotionMp4(context, item.uri, "${item.id}_${item.sizeBytes}")
                }.getOrNull()
            }
        }
    }

    val uri = resolvedUri ?: return
    LiveTexturePlayer(uri = uri, playing = playing, modifier = modifier, fillCrop = fillCrop)
}

@OptIn(UnstableApi::class)
@Composable
private fun LiveTexturePlayer(
    uri: Uri,
    playing: Boolean,
    modifier: Modifier,
    fillCrop: Boolean,
) {
    val context = LocalContext.current
    var hasRenderedFrame by remember(uri) { mutableStateOf(false) }
    var videoW by remember(uri) { mutableIntStateOf(0) }
    var videoH by remember(uri) { mutableIntStateOf(0) }
    var textureView by remember(uri) { mutableStateOf<TextureView?>(null) }

    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            playWhenReady = playing
            prepare()
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasRenderedFrame = true
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoW = videoSize.width
                    videoH = videoSize.height
                    textureView?.let { applyTextureTransform(it, videoW, videoH, fillCrop) }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.clearVideoTextureView(textureView)
            player.release()
        }
    }

    LaunchedEffect(player, playing) {
        if (playing) {
            if (player.currentPosition > 50L) player.seekTo(0)
            player.playWhenReady = true
            player.play()
        } else {
            // Let the 120 ms cross-fade dissolve back to the still before pausing & rewinding.
            if (player.isPlaying) delay(130L)
            player.playWhenReady = false
            player.pause()
            if (player.currentPosition > 0L) player.seekTo(0)
        }
    }

    // Keep alpha slightly > 0 while playing so HWUI always draws the TextureView and
    // allocates its SurfaceTexture (alpha == 0 can skip draw() and stall first-frame delivery).
    val targetAlpha = when {
        playing && hasRenderedFrame -> 1f
        playing -> 0.02f
        else -> 0f
    }
    val alphaState = animateFloatAsState(targetAlpha, tween(durationMillis = 120), label = "liveAlpha")

    AndroidView(
        modifier = modifier.graphicsLayer { alpha = alphaState.value },
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                isClickable = false
                isFocusable = false
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    applyTextureTransform(v as TextureView, videoW, videoH, fillCrop)
                }
                textureView = this
                player.setVideoTextureView(this)
            }
        },
        update = { tv ->
            textureView = tv
            if (videoW > 0 && videoH > 0) applyTextureTransform(tv, videoW, videoH, fillCrop)
        },
    )
}

/** Extracts the appended MP4 from an Android Motion Photo into private app cache. */
private fun extractMotionMp4(context: Context, contentUri: String, cacheKey: String): Uri? {
    val dir = File(context.cacheDir, "motion_cache").apply { mkdirs() }
    val out = File(dir, "mp_$cacheKey.mp4")
    if (out.isFile && out.length() > 1024L) {
        out.setLastModified(System.currentTimeMillis())
        return Uri.fromFile(out)
    }
    val parsed = Uri.parse(contentUri)
    val head = ByteArray(128 * 1024)
    val headLen = context.contentResolver.openInputStream(parsed)?.use { input ->
        var total = 0
        while (total < head.size) {
            val n = input.read(head, total, head.size - total)
            if (n <= 0) break
            total += n
        }
        total
    } ?: return null
    val mp4Len = MotionPhotoCodec.findMp4Length(if (headLen == head.size) head else head.copyOf(headLen)) ?: return null

    val ok = context.contentResolver.openFileDescriptor(parsed, "r")?.use { pfd ->
        FileInputStream(pfd.fileDescriptor).use { fis ->
            val totalSize = pfd.statSize.takeIf { it > 0L } ?: fis.channel.size()
            if (totalSize <= mp4Len) return@use false
            fis.channel.position(totalSize - mp4Len)
            val tmp = File(dir, "mp_$cacheKey.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    var remaining = mp4Len
                    while (remaining > 0L) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        remaining -= n
                    }
                    if (remaining != 0L) return@use false
                }
                if (out.exists()) out.delete()
                tmp.renameTo(out)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    } ?: false
    if (!ok) return null
    dir.listFiles()?.filter { it.extension == "mp4" }?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
    return Uri.fromFile(out)
}

private fun applyTextureTransform(view: TextureView, videoW: Int, videoH: Int, fillCrop: Boolean) {
    val vw = view.width.toFloat()
    val vh = view.height.toFloat()
    if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
    val viewAspect = vw / vh
    val videoAspect = videoW.toFloat() / videoH.toFloat()
    val sx: Float
    val sy: Float
    if (fillCrop) {
        if (videoAspect > viewAspect) {
            sx = videoAspect / viewAspect
            sy = 1f
        } else {
            sx = 1f
            sy = viewAspect / videoAspect
        }
    } else {
        if (videoAspect > viewAspect) {
            sx = 1f
            sy = viewAspect / videoAspect
        } else {
            sx = videoAspect / viewAspect
            sy = 1f
        }
    }
    val m = Matrix()
    m.setScale(sx, sy, vw / 2f, vh / 2f)
    view.setTransform(m)
}
