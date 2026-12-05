package com.littlekenzy.lumencam.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.littlekenzy.lumencam.update.AppUpdateInfo
import java.util.Locale

@Composable
fun UpdateDialog(
    info: AppUpdateInfo,
    onUpdateNow: () -> Unit,
    onRemindTomorrow: () -> Unit,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(26.dp)
    val sizeText = info.apkSizeBytes?.let { bytes ->
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    Dialog(
        onDismissRequest = onRemindTomorrow,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .widthIn(max = 420.dp)
                .clip(shape)
                .background(Color(0xEB101216), shape)
                .liquidGlass(shape)
                .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
                .padding(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Top badges: UPDATE + APK size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "UPDATE TERSEDIA",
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

                // Title & version delta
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

                // Scrollable release notes
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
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

                Spacer(Modifier.height(2.dp))

                // Primary CTA: Download / Update now
                Button(
                    onClick = {
                        openExternalUrl(context, info.bestDownloadUrl)
                        onUpdateNow()
                    },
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

                // Secondary CTA: Remind 1 day later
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

                // Subtle link to GitHub release page
                if (info.apkDownloadUrl != null) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(
                            onClick = { openExternalUrl(context, info.releasePageUrl) },
                        ) {
                            Text(
                                text = "Lihat detail di GitHub",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun openExternalUrl(context: Context, url: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "Gagal membuka browser: $url", Toast.LENGTH_SHORT).show()
    }
}
