package com.littlekenzy.lumencam.ui.gallery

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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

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
 * TextureView-backed Live Photo motion player.
 *
 * Uses [TextureView] instead of [PlayerView]'s default SurfaceView so it composites
 * cleanly inside HorizontalPager / LazyVerticalGrid without Z-order punch-holes,
 * clipping artefacts or touch interception. When mounted on the active viewer page
 * with [playing] toggled from false -> true, ExoPlayer is already prepared and starts
 * moving immediately with a smooth cross-fade once the first frame renders.
 */
@Composable
fun LivePhotoOverlay(
    uri: String,
    playing: Boolean,
    modifier: Modifier = Modifier,
    fillCrop: Boolean = false,
) {
    val context = LocalContext.current
    var hasRenderedFrame by remember(uri) { mutableStateOf(false) }
    var videoW by remember(uri) { mutableIntStateOf(0) }
    var videoH by remember(uri) { mutableIntStateOf(0) }
    var textureView by remember(uri) { mutableStateOf<TextureView?>(null) }

    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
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
            player.seekTo(0)
            player.playWhenReady = true
            player.play()
        } else {
            player.playWhenReady = false
            player.pause()
            player.seekTo(0)
        }
    }

    // Keep alpha slightly > 0 while playing so HWUI always draws the TextureView and
    // allocates its SurfaceTexture (alpha == 0 can skip draw() and stall first-frame delivery).
    val targetAlpha = when {
        playing && hasRenderedFrame -> 1f
        playing -> 0.02f
        else -> 0f
    }
    val alpha by animateFloatAsState(targetAlpha, tween(durationMillis = 120), label = "liveAlpha")

    AndroidView(
        modifier = modifier.alpha(alpha),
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
