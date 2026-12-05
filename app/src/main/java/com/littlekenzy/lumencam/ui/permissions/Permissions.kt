package com.littlekenzy.lumencam.ui.permissions

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.theme.LumenColors

object Permissions {
    const val CAMERA = Manifest.permission.CAMERA
    const val MIC = Manifest.permission.RECORD_AUDIO
    val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Storage permissions needed on this API level (empty on 29+ for our own files). */
    val WRITE_STORAGE: Array<String> =
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyArray()

    /** Read access for the gallery (files from previous installs / other apps). */
    val READ_MEDIA: Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun allGranted(context: Context, permissions: Array<String>) = permissions.all { granted(context, it) }

    fun openAppSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * Gate for the camera screen. Shows a rationale before asking; when the user denied with
 * "don't ask again" it offers a deep link to app settings. Permission state is re-checked
 * on every ON_RESUME so returning from Settings works without restarting.
 */
@Composable
fun CameraPermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    var cameraGranted by remember { mutableStateOf(Permissions.granted(context, Permissions.CAMERA)) }
    var storageGranted by remember { mutableStateOf(Permissions.allGranted(context, Permissions.WRITE_STORAGE)) }
    var askedOnce by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                cameraGranted = Permissions.granted(context, Permissions.CAMERA)
                storageGranted = Permissions.allGranted(context, Permissions.WRITE_STORAGE)
            }
        }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        askedOnce = true
        cameraGranted = result[Permissions.CAMERA] ?: Permissions.granted(context, Permissions.CAMERA)
        storageGranted = Permissions.allGranted(context, Permissions.WRITE_STORAGE)
    }

    if (cameraGranted && storageGranted) {
        content()
        return
    }

    val activity = context.findActivity()
    val permanentlyDenied = askedOnce && activity != null &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Permissions.CAMERA) && !cameraGranted

    RationaleScreen(
        title = if (!cameraGranted) "Lumen Cam needs your camera" else "Allow saving photos",
        body = if (!cameraGranted) {
            "The camera is used only to show the viewfinder and take the photos and videos you ask for. Nothing leaves your device."
        } else {
            "On this Android version, saving to your DCIM/Lumen Cam album needs storage access."
        },
        primaryLabel = if (permanentlyDenied) "Open settings" else "Allow access",
        onPrimary = {
            if (permanentlyDenied) Permissions.openAppSettings(context)
            else launcher.launch(arrayOf(Permissions.CAMERA) + Permissions.WRITE_STORAGE)
        },
        footnote = if (permanentlyDenied) "Permission was denied. Enable Camera in App info → Permissions." else null,
    )
}

@Composable
fun RationaleScreen(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    footnote: String? = null,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF15171C), Color(0xFF0B0C0F), Color(0xFF231B00))))
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(overGpuGlass = false, modifier = Modifier.fillMaxWidth()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier
                        .size(72.dp)
                        .background(LumenColors.Gold.copy(alpha = 0.16f), RoundedCornerShape(24.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = LumenColors.Gold, modifier = Modifier.size(36.dp))
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, color = Color.White, textAlign = TextAlign.Center)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.75f), textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Button(onClick = onPrimary, modifier = Modifier.fillMaxWidth()) { Text(primaryLabel) }
                if (secondaryLabel != null && onSecondary != null) {
                    TextButton(onClick = onSecondary) { Text(secondaryLabel) }
                }
                footnote?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.55f), textAlign = TextAlign.Center)
                }
            }
        }
    }
}
