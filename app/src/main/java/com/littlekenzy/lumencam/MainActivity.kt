package com.littlekenzy.lumencam

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.littlekenzy.lumencam.designsystem.theme.LumenTheme
import com.littlekenzy.lumencam.domain.model.ThemeMode
import com.littlekenzy.lumencam.feature.livetovideo.data.LiveToVideoSessionBridge
import com.littlekenzy.lumencam.ui.components.UpdateDialog
import com.littlekenzy.lumencam.ui.navigation.LumenNavHost
import com.littlekenzy.lumencam.ui.settings.SettingsViewModel
import com.littlekenzy.lumencam.update.ManualCheckResult
import com.littlekenzy.lumencam.update.UpdateViewModel
import com.littlekenzy.lumencam.util.HardwareKeyBus
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var keyBus: HardwareKeyBus
    @Inject lateinit var liveToVideoBridge: LiveToVideoSessionBridge

    private val incomingEditUri = mutableStateOf<String?>(null)
    private val incomingLiveToVideoTrigger = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Edge-to-edge: content draws behind status/navigation bars and display cutouts;
        // every screen applies WindowInsets explicitly.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)

        setContent {
            val settingsVm: SettingsViewModel = hiltViewModel()
            val updateVm: UpdateViewModel = hiltViewModel()
            val settings by settingsVm.settings.collectAsStateWithLifecycle()
            val pendingUpdate by updateVm.pendingUpdate.collectAsStateWithLifecycle()
            val downloadState by updateVm.downloadState.collectAsStateWithLifecycle()
            val manualStatus by updateVm.manualStatus.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) { updateVm.checkOnStartup() }
            LaunchedEffect(manualStatus) {
                if (manualStatus is ManualCheckResult.UpToDate) {
                    Toast.makeText(
                        this@MainActivity,
                        "Lumen Cam sudah versi terbaru (v${BuildConfig.VERSION_NAME})",
                        Toast.LENGTH_SHORT,
                    ).show()
                    updateVm.consumeManualStatus()
                } else if (manualStatus is ManualCheckResult.UpdateFound) {
                    updateVm.consumeManualStatus()
                }
            }

            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }
            LumenTheme(darkTheme = dark) {
                LumenNavHost(
                    checkingUpdate = manualStatus is ManualCheckResult.Checking,
                    onCheckUpdate = { updateVm.checkManually() },
                    incomingEditUri = incomingEditUri.value,
                    onIncomingEditConsumed = { incomingEditUri.value = null },
                    incomingLiveToVideoTrigger = incomingLiveToVideoTrigger.value,
                    onIncomingLiveToVideoConsumed = { incomingLiveToVideoTrigger.value = 0 },
                    liveToVideoBridge = liveToVideoBridge,
                )
                pendingUpdate?.let { info ->
                    UpdateDialog(
                        info = info,
                        downloadState = downloadState,
                        onStartDownload = { updateVm.startDownload(info) },
                        onCancelDownload = { updateVm.cancelDownload() },
                        onRemindTomorrow = { updateVm.remindInOneDay() },
                        onDismiss = { updateVm.dismissForSession() },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris: List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                }
                if (uris.isNotEmpty()) {
                    liveToVideoBridge.stage(
                        LiveToVideoSessionBridge.LaunchPayload(
                            uris = uris.map { it.toString() },
                            titleHint = "Shared Live Video",
                        ),
                    )
                    incomingLiveToVideoTrigger.value++
                }
            }
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: return
                if (intent.type?.startsWith("video/", ignoreCase = true) == true) {
                    liveToVideoBridge.stage(
                        LiveToVideoSessionBridge.LaunchPayload(
                            uris = listOf(uri.toString()),
                            titleHint = "Shared Video",
                        ),
                    )
                    incomingLiveToVideoTrigger.value++
                } else {
                    incomingEditUri.value = uri.toString()
                }
            }
            Intent.ACTION_EDIT -> {
                intent.data?.toString()?.let { incomingEditUri.value = it }
            }
        }
    }

    /** Volume keys act as a shutter (configurable) – consumed only when the camera listens. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_CAMERA) &&
            event.repeatCount == 0 && keyBus.tryEmitShutter()
        ) return true
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) && keyBus.isListening) return true
        return super.onKeyDown(keyCode, event)
    }
}
