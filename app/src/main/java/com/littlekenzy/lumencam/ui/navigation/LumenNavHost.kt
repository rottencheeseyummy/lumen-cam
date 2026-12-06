package com.littlekenzy.lumencam.ui.navigation

import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.littlekenzy.lumencam.feature.cleanshot.ui.CleanShotReviewScreen
import com.littlekenzy.lumencam.feature.eraser.ui.MagicEraserScreen
import com.littlekenzy.lumencam.feature.livetovideo.data.LiveToVideoSessionBridge
import com.littlekenzy.lumencam.feature.livetovideo.ui.LiveToVideoScreen
import com.littlekenzy.lumencam.feature.lutstudio.ui.LutStudioScreen
import com.littlekenzy.lumencam.ui.camera.CameraRoute
import com.littlekenzy.lumencam.ui.editor.EditorScreen
import com.littlekenzy.lumencam.ui.gallery.GalleryScreen
import com.littlekenzy.lumencam.ui.gallery.MediaViewerScreen
import com.littlekenzy.lumencam.ui.settings.SettingsScreen

object Routes {
    const val CAMERA = "camera"
    const val GALLERY = "gallery"
    const val VIEWER = "viewer/{id}"
    const val EDITOR = "editor/{id}"
    const val MAGIC_ERASER = "eraser?uri={uri}"
    const val CLEAN_SHOT_REVIEW = "cleanshot_review"
    const val LIVE_TO_VIDEO = "live_to_video"
    const val LUT_STUDIO = "lut_studio"
    const val SETTINGS = "settings"
    fun viewer(id: Long) = "viewer/$id"
    fun editor(id: Long) = "editor/$id"
    fun magicEraser(uri: String) = "eraser?uri=${Uri.encode(uri)}"
}

@Composable
fun LumenNavHost(
    checkingUpdate: Boolean = false,
    onCheckUpdate: () -> Unit = {},
    incomingEditUri: String? = null,
    onIncomingEditConsumed: () -> Unit = {},
    incomingLiveToVideoTrigger: Int = 0,
    onIncomingLiveToVideoConsumed: () -> Unit = {},
    incomingLutStudioTrigger: Int = 0,
    onIncomingLutStudioConsumed: () -> Unit = {},
    liveToVideoBridge: LiveToVideoSessionBridge? = null,
) {
    val nav = rememberNavController()
    val context = LocalContext.current

    // Entry point: Android Share Sheet ("Edit in LumenCam") opens Magic Eraser directly.
    LaunchedEffect(incomingEditUri) {
        if (!incomingEditUri.isNullOrBlank()) {
            nav.navigate(Routes.magicEraser(incomingEditUri))
            onIncomingEditConsumed()
        }
    }

    // Entry point: Android Share Sheet ("Make video with LumenCam") opens Live to Video.
    LaunchedEffect(incomingLiveToVideoTrigger) {
        if (incomingLiveToVideoTrigger > 0) {
            nav.navigate(Routes.LIVE_TO_VIDEO)
            onIncomingLiveToVideoConsumed()
        }
    }

    // Entry point: Android Share Sheet ("Add to LumenCam LUTs") opens LUT Studio Importer.
    LaunchedEffect(incomingLutStudioTrigger) {
        if (incomingLutStudioTrigger > 0) {
            nav.navigate(Routes.LUT_STUDIO)
            onIncomingLutStudioConsumed()
        }
    }

    NavHost(
        navController = nav,
        startDestination = Routes.CAMERA,
        enterTransition = { fadeIn() + scaleIn(initialScale = 0.96f) },
        exitTransition = { fadeOut() },
        popEnterTransition = { fadeIn() },
        popExitTransition = { fadeOut() + scaleOut(targetScale = 0.96f) },
    ) {
        composable(Routes.CAMERA) {
            CameraRoute(
                onOpenGallery = { nav.navigate(Routes.GALLERY) },
                onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                onOpenMagicEraser = { uri -> nav.navigate(Routes.magicEraser(uri)) },
                onOpenCleanShotReview = { nav.navigate(Routes.CLEAN_SHOT_REVIEW) },
                onOpenLutStudio = { nav.navigate(Routes.LUT_STUDIO) },
            )
        }
        composable(Routes.GALLERY) {
            GalleryScreen(
                onBack = { nav.popBackStack() },
                onOpen = { nav.navigate(Routes.viewer(it.id)) },
                onMakeVideo = { selectedItems ->
                    val companions = selectedItems.mapNotNull { i -> i.liveVideoUri?.let { i.uri to it } }.toMap()
                    liveToVideoBridge?.stage(
                        LiveToVideoSessionBridge.LaunchPayload(
                            uris = selectedItems.map { it.uri },
                            companionVideoByStillUri = companions,
                            titleHint = "${selectedItems.size} Live Photos",
                        ),
                    )
                    nav.navigate(Routes.LIVE_TO_VIDEO)
                },
                onOpenLiveToVideo = {
                    liveToVideoBridge?.stage(LiveToVideoSessionBridge.LaunchPayload())
                    nav.navigate(Routes.LIVE_TO_VIDEO)
                },
            )
        }
        composable(Routes.VIEWER, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
            MediaViewerScreen(
                mediaId = entry.arguments?.getLong("id") ?: -1L,
                onBack = { nav.popBackStack() },
                onEdit = { nav.navigate(Routes.editor(it.id)) },
                onErase = { nav.navigate(Routes.magicEraser(it.uri)) },
                onExportAsVideo = { item, quickLoopSec ->
                    val companions = item.liveVideoUri?.let { mapOf(item.uri to it) } ?: emptyMap()
                    liveToVideoBridge?.stage(
                        LiveToVideoSessionBridge.LaunchPayload(
                            uris = listOf(item.uri),
                            companionVideoByStillUri = companions,
                            initialDurationSec = quickLoopSec,
                            quickLoopAutoExport = quickLoopSec != null,
                            titleHint = item.displayName.substringBeforeLast('.'),
                        ),
                    )
                    nav.navigate(Routes.LIVE_TO_VIDEO)
                },
            )
        }
        composable(Routes.EDITOR, arguments = listOf(navArgument("id") { type = NavType.LongType })) {
            EditorScreen(
                onBack = { nav.popBackStack() },
                onDone = { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    nav.popBackStack(Routes.GALLERY, inclusive = false)
                },
                onOpenMagicEraser = { uri -> nav.navigate(Routes.magicEraser(uri)) },
            )
        }
        composable(
            route = Routes.MAGIC_ERASER,
            arguments = listOf(navArgument("uri") { type = NavType.StringType; defaultValue = "" }),
        ) { entry ->
            val encoded = entry.arguments?.getString("uri").orEmpty()
            val decoded = Uri.decode(encoded)
            MagicEraserScreen(
                sourceUri = decoded,
                onBack = { nav.popBackStack() },
                onSaved = { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    nav.popBackStack()
                },
            )
        }
        composable(Routes.CLEAN_SHOT_REVIEW) {
            CleanShotReviewScreen(
                onBack = { nav.popBackStack() },
                onOpenMagicEraser = { uri -> nav.navigate(Routes.magicEraser(uri)) },
                onMakeVideoFromBurst = { burstUris ->
                    liveToVideoBridge?.stage(
                        LiveToVideoSessionBridge.LaunchPayload(
                            uris = burstUris,
                            initialDurationSec = 5.0,
                            titleHint = "Clean Shot Moment",
                        ),
                    )
                    nav.navigate(Routes.LIVE_TO_VIDEO)
                },
                onSaved = {
                    Toast.makeText(context, "Saved Clean Shot", Toast.LENGTH_SHORT).show()
                    nav.popBackStack()
                },
            )
        }
        composable(Routes.LIVE_TO_VIDEO) {
            LiveToVideoScreen(onBack = { nav.popBackStack() })
        }
        composable(Routes.LUT_STUDIO) {
            LutStudioScreen(onBack = { nav.popBackStack() })
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { nav.popBackStack() },
                checkingUpdate = checkingUpdate,
                onCheckUpdate = onCheckUpdate,
                onOpenLutStudio = { nav.navigate(Routes.LUT_STUDIO) },
            )
        }
    }
}
