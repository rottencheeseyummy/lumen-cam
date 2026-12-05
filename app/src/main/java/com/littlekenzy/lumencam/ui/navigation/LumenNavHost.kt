package com.littlekenzy.lumencam.ui.navigation

import android.widget.Toast
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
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
    const val SETTINGS = "settings"
    fun viewer(id: Long) = "viewer/$id"
    fun editor(id: Long) = "editor/$id"
}

@Composable
fun LumenNavHost(
    checkingUpdate: Boolean = false,
    onCheckUpdate: () -> Unit = {},
) {
    val nav = rememberNavController()
    val context = LocalContext.current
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
            )
        }
        composable(Routes.GALLERY) {
            GalleryScreen(onBack = { nav.popBackStack() }, onOpen = { nav.navigate(Routes.viewer(it.id)) })
        }
        composable(Routes.VIEWER, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
            MediaViewerScreen(
                mediaId = entry.arguments?.getLong("id") ?: -1L,
                onBack = { nav.popBackStack() },
                onEdit = { nav.navigate(Routes.editor(it.id)) },
            )
        }
        composable(Routes.EDITOR, arguments = listOf(navArgument("id") { type = NavType.LongType })) {
            EditorScreen(
                onBack = { nav.popBackStack() },
                onDone = { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    nav.popBackStack(Routes.GALLERY, inclusive = false)
                },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { nav.popBackStack() },
                checkingUpdate = checkingUpdate,
                onCheckUpdate = onCheckUpdate,
            )
        }
    }
}
