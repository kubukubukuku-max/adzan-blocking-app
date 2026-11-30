package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.UpdateDialogState
import com.example.update.ApkDownloader

@Composable
fun UpdateDialog(
    updateState: UpdateDialogState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenInstallPermission: () -> Unit,
    onLaunchInstaller: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isDownloading = updateState is UpdateDialogState.Downloading
    val release = updateState.releaseInfo

    AlertDialog(
        onDismissRequest = {
            if (!isDownloading) {
                onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !isDownloading,
            dismissOnClickOutside = !isDownloading,
        ),
        shape = RoundedCornerShape(24.dp),
        icon = {
            val iconVector = when (updateState) {
                is UpdateDialogState.ReadyToInstall -> Icons.Filled.CheckCircle
                is UpdateDialogState.NeedsInstallPermission -> Icons.Outlined.Security
                is UpdateDialogState.Error -> Icons.Outlined.ErrorOutline
                else -> Icons.Filled.SystemUpdate
            }
            val iconTint = when (updateState) {
                is UpdateDialogState.Error -> MaterialTheme.colorScheme.error
                is UpdateDialogState.NeedsInstallPermission -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.primary
            }
            Icon(
                imageVector = iconVector,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = when (updateState) {
                    is UpdateDialogState.Available -> stringResource(R.string.update_dialog_title_available)
                    is UpdateDialogState.Downloading -> stringResource(R.string.update_dialog_title_downloading)
                    is UpdateDialogState.NeedsInstallPermission -> stringResource(R.string.update_dialog_title_permission)
                    is UpdateDialogState.ReadyToInstall -> stringResource(R.string.update_dialog_title_ready)
                    is UpdateDialogState.Error -> stringResource(R.string.update_dialog_title_error)
                },
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("in_app_update_dialog"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                ) {
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}  →  ${release.tagName}",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                            fontFeatureSettings = "tnum",
                        ),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                when (updateState) {
                    is UpdateDialogState.Available -> {
                        val notes = release.releaseNotes.ifBlank {
                            stringResource(R.string.update_default_release_notes)
                        }
                        Text(
                            text = notes,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                        if (release.apkSizeBytes > 0L) {
                            Text(
                                text = stringResource(
                                    R.string.update_file_size_label,
                                    ApkDownloader.formatByteSize(release.apkSizeBytes),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    is UpdateDialogState.Downloading -> {
                        val fraction = (updateState.progressPercent.coerceIn(0, 100) / 100f)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.update_downloading_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "${updateState.progressPercent}%",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("update_progress_percent"),
                                )
                            }

                            if (updateState.totalBytes > 0L) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .testTag("update_progress_bar"),
                                )
                                Text(
                                    text = "${ApkDownloader.formatByteSize(updateState.downloadedBytes)} / ${ApkDownloader.formatByteSize(updateState.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .testTag("update_progress_bar"),
                                )
                                Text(
                                    text = ApkDownloader.formatByteSize(updateState.downloadedBytes),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    is UpdateDialogState.NeedsInstallPermission -> {
                        Text(
                            text = stringResource(R.string.update_permission_explanation),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is UpdateDialogState.ReadyToInstall -> {
                        Text(
                            text = stringResource(R.string.update_ready_explanation),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is UpdateDialogState.Error -> {
                        Text(
                            text = updateState.errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (updateState) {
                is UpdateDialogState.Available -> {
                    Button(
                        onClick = onStartDownload,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("update_now_button"),
                    ) {
                        Text(text = stringResource(R.string.action_update_now))
                    }
                }

                is UpdateDialogState.Downloading -> {
                    Spacer(modifier = Modifier.width(0.dp))
                }

                is UpdateDialogState.NeedsInstallPermission -> {
                    Button(
                        onClick = onOpenInstallPermission,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("update_open_permission_button"),
                    ) {
                        Text(text = stringResource(R.string.action_open_install_permission))
                    }
                }

                is UpdateDialogState.ReadyToInstall -> {
                    Button(
                        onClick = onLaunchInstaller,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("update_install_button"),
                    ) {
                        Text(text = stringResource(R.string.action_install_now))
                    }
                }

                is UpdateDialogState.Error -> {
                    Button(
                        onClick = onStartDownload,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("update_retry_button"),
                    ) {
                        Text(text = stringResource(R.string.action_retry))
                    }
                }
            }
        },
        dismissButton = {
            when (updateState) {
                is UpdateDialogState.Available -> {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("update_later_button"),
                    ) {
                        Text(text = stringResource(R.string.action_later))
                    }
                }

                is UpdateDialogState.Downloading -> {
                    TextButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.testTag("update_cancel_button"),
                    ) {
                        Text(text = stringResource(R.string.action_cancel))
                    }
                }

                is UpdateDialogState.NeedsInstallPermission,
                is UpdateDialogState.ReadyToInstall,
                is UpdateDialogState.Error,
                -> {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("update_dismiss_button"),
                    ) {
                        Text(text = stringResource(R.string.action_close))
                    }
                }
            }
        },
    )
}
