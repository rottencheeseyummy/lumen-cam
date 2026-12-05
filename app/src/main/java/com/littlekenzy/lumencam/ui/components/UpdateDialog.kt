package com.littlekenzy.lumencam.ui.components

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.littlekenzy.lumencam.BuildConfig
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidGlassGlow
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.update.ApkDownloader
import com.littlekenzy.lumencam.update.AppUpdateInfo
import com.littlekenzy.lumencam.update.DownloadState
import com.littlekenzy.lumencam.update.InstallLaunchResult
import java.io.File
import java.util.Locale

@Composable
fun UpdateDialog(
    info: AppUpdateInfo,
    downloadState: DownloadState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onRemindTomorrow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(26.dp)
    val sizeText = info.apkSizeBytes?.let { formatMb(it) }

    // Automatically invoke Android's native APK installer the moment download completes.
    LaunchedEffect(downloadState) {
        if (downloadState is DownloadState.ReadyToInstall) {
            triggerInstall(context, downloadState.apkFile)
        }
    }

    val isDownloading = downloadState is DownloadState.Downloading
    Dialog(
        onDismissRequest = { if (!isDownloading) onRemindTomorrow() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !isDownloading,
            dismissOnClickOutside = !isDownloading,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .widthIn(max = 420.dp)
                .liquidTouchStretch(maxTranslateDp = 3.dp, maxScaleDelta = 0.015f)
                .clip(shape)
                .background(Color(0xD80D1118), shape)
                .liquidGlass(shape, overGpuGlass = false, rimWidth = 1.3.dp)
                .liquidGlassGlow(
                    shape = shape,
                    active = isDownloading || downloadState is DownloadState.ReadyToInstall,
                    intensity = 0.52f,
                )
                .padding(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val badgeText = when (downloadState) {
                        is DownloadState.Downloading -> "MENGUNDUH UPDATE"
                        is DownloadState.ReadyToInstall -> "SIAP DI-INSTALL"
                        is DownloadState.Error -> "GAGAL MENGUNDUH"
                        DownloadState.Idle -> "UPDATE TERSEDIA"
                    }
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                RoundedCornerShape(999.dp),
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                    if (sizeText != null) {
                        Text(
                            text = sizeText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = info.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFF5F4F0),
                    )
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}  →  v${info.versionName}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 170.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White.copy(alpha = 0.06f))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    Text(
                        text = info.releaseNotes,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD0D5DD),
                    )
                }

                when (downloadState) {
                    is DownloadState.Downloading -> {
                        val frac = downloadState.progress
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (frac != null) "${(frac * 100).toInt()}%" else "Mengunduh…",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFF5F4F0),
                                )
                                Text(
                                    text = if (downloadState.totalBytes > 0L) {
                                        "${formatMb(downloadState.downloadedBytes)} / ${formatMb(downloadState.totalBytes)}"
                                    } else {
                                        formatMb(downloadState.downloadedBytes)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (frac != null) {
                                LinearProgressIndicator(
                                    progress = { frac },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp)),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = Color.White.copy(alpha = 0.14f),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp)),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = Color.White.copy(alpha = 0.14f),
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = onCancelDownload,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                text = "Batal",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFF5F4F0),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }

                    is DownloadState.ReadyToInstall -> {
                        Spacer(Modifier.height(2.dp))
                        Button(
                            onClick = { triggerInstall(context, downloadState.apkFile) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = Color(0xFF101113),
                            ),
                        ) {
                            Text(
                                text = "Install Sekarang",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                text = "Tutup",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFF5F4F0),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }

                    is DownloadState.Error -> {
                        Text(
                            text = downloadState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF8A8A),
                        )
                        Button(
                            onClick = onStartDownload,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = Color(0xFF101113),
                            ),
                        ) {
                            Text(
                                text = "Coba Download Lagi",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = onRemindTomorrow,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                text = "Ingatkan 1 Hari Lagi",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFF5F4F0),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }

                    DownloadState.Idle -> {
                        Spacer(Modifier.height(2.dp))
                        Button(
                            onClick = onStartDownload,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = Color(0xFF101113),
                            ),
                        ) {
                            Text(
                                text = "Update Sekarang",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = onRemindTomorrow,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                text = "Ingatkan 1 Hari Lagi",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFF5F4F0),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun triggerInstall(context: Context, apkFile: File) {
    when (val res = ApkDownloader.installApk(context, apkFile)) {
        InstallLaunchResult.Launched -> Unit
        InstallLaunchResult.NeedsUnknownSourcesPermission -> {
            Toast.makeText(
                context,
                "Aktifkan 'Izinkan dari sumber ini', lalu kembali dan tekan Install Sekarang",
                Toast.LENGTH_LONG,
            ).show()
        }
        is InstallLaunchResult.Failed -> {
            Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
        }
    }
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
