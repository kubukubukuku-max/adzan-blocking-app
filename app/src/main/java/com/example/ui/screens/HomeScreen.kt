package com.example.ui.screens

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.outlined.AccessAlarm
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.repository.PrayerName
import com.example.ui.components.UpdateDialog
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.HeroCountdownUi
import com.example.ui.viewmodel.PrayerScheduleRowUi
import com.example.ui.viewmodel.ShalatGuardUiState
import com.example.ui.viewmodel.SystemPermissionStatus

@Composable
fun HomeScreen(
    uiState: ShalatGuardUiState,
    onRefreshGpsClick: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestPhoneStatePermission: () -> Unit,
    onTogglePrayerEnabled: (PrayerName, Boolean) -> Unit,
    onTestBlockOverlayClick: () -> Unit,
    onStartUpdateDownload: () -> Unit,
    onCancelUpdateDownload: () -> Unit,
    onOpenInstallPermissionForUpdate: () -> Unit,
    onLaunchUpdateInstaller: () -> Unit,
    onDismissUpdateDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val isWideTablet = maxWidth >= 840.dp
        val scrollState = rememberScrollState()

        if (isWideTablet) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 32.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                LocationHeader(
                    locationName = uiState.locationName,
                    coordinatesText = uiState.coordinatesText,
                    isUpdatingLocation = uiState.isUpdatingLocation,
                    onRefreshGpsClick = onRefreshGpsClick,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        HeroCountdownCard(
                            heroState = uiState.heroState,
                            isUpdatingLocation = uiState.isUpdatingLocation,
                            onDetectLocationClick = onRefreshGpsClick,
                        )
                        PermissionStatusSection(
                            permissions = uiState.permissions,
                            onRequestLocationPermission = onRequestLocationPermission,
                            onOpenOverlaySettings = onOpenOverlaySettings,
                            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                            onOpenExactAlarmSettings = onOpenExactAlarmSettings,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onRequestPhoneStatePermission = onRequestPhoneStatePermission,
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        PrayerScheduleCard(
                            prayerRows = uiState.prayerRows,
                            hasLocation = uiState.locationName != null,
                            onTogglePrayerEnabled = onTogglePrayerEnabled,
                        )
                        TestOverlayActionButton(
                            onClick = onTestBlockOverlayClick,
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                LocationHeader(
                    locationName = uiState.locationName,
                    coordinatesText = uiState.coordinatesText,
                    isUpdatingLocation = uiState.isUpdatingLocation,
                    onRefreshGpsClick = onRefreshGpsClick,
                )

                PermissionStatusSection(
                    permissions = uiState.permissions,
                    onRequestLocationPermission = onRequestLocationPermission,
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenExactAlarmSettings = onOpenExactAlarmSettings,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestPhoneStatePermission = onRequestPhoneStatePermission,
                )

                HeroCountdownCard(
                    heroState = uiState.heroState,
                    isUpdatingLocation = uiState.isUpdatingLocation,
                    onDetectLocationClick = onRefreshGpsClick,
                )

                PrayerScheduleCard(
                    prayerRows = uiState.prayerRows,
                    hasLocation = uiState.locationName != null,
                    onTogglePrayerEnabled = onTogglePrayerEnabled,
                )

                TestOverlayActionButton(
                    onClick = onTestBlockOverlayClick,
                )

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    val activeUpdateState = uiState.updateDialogState
    if (activeUpdateState != null) {
        UpdateDialog(
            updateState = activeUpdateState,
            onStartDownload = onStartUpdateDownload,
            onCancelDownload = onCancelUpdateDownload,
            onOpenInstallPermission = onOpenInstallPermissionForUpdate,
            onLaunchInstaller = onLaunchUpdateInstaller,
            onDismiss = onDismissUpdateDialog,
        )
    }
}

@Composable
private fun LocationHeader(
    locationName: String?,
    coordinatesText: String?,
    isUpdatingLocation: Boolean,
    onRefreshGpsClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.LocationOn,
                    contentDescription = stringResource(R.string.cd_location_icon),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(9.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = locationName ?: stringResource(R.string.home_location_unset),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = coordinatesText ?: stringResource(R.string.home_location_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        FilledTonalButton(
            onClick = onRefreshGpsClick,
            enabled = !isUpdatingLocation,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            modifier = Modifier.testTag("refresh_gps_button"),
        ) {
            if (isUpdatingLocation) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.MyLocation,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.action_update_gps),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun PermissionStatusSection(
    permissions: SystemPermissionStatus,
    onRequestLocationPermission: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestPhoneStatePermission: () -> Unit,
) {
    if (permissions.allGranted) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("permissions_all_active_banner"),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.permissions_all_active),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        return
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("permission_warning_card"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.permissions_card_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = stringResource(
                            R.string.permissions_card_subtitle,
                            permissions.missingCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

            PermissionChecklistRow(
                icon = Icons.Outlined.AccessibilityNew,
                title = stringResource(R.string.perm_accessibility_title),
                subtitle = stringResource(R.string.perm_accessibility_desc),
                granted = permissions.isAccessibilityEnabled,
                onActivateClick = onOpenAccessibilitySettings,
                buttonTestTag = "permission_action_accessibility",
            )

            PermissionChecklistRow(
                icon = Icons.Outlined.Layers,
                title = stringResource(R.string.perm_overlay_title),
                subtitle = stringResource(R.string.perm_overlay_desc),
                granted = permissions.hasOverlayPermission,
                onActivateClick = onOpenOverlaySettings,
                buttonTestTag = "permission_action_overlay",
            )

            PermissionChecklistRow(
                icon = Icons.Outlined.AccessAlarm,
                title = stringResource(R.string.perm_exact_alarm_title),
                subtitle = stringResource(R.string.perm_exact_alarm_desc),
                granted = permissions.canScheduleExactAlarms,
                onActivateClick = onOpenExactAlarmSettings,
                buttonTestTag = "permission_action_exact_alarm",
            )

            PermissionChecklistRow(
                icon = Icons.Outlined.LocationOn,
                title = stringResource(R.string.perm_location_title),
                subtitle = stringResource(R.string.perm_location_desc),
                granted = permissions.hasLocationPermission,
                onActivateClick = onRequestLocationPermission,
                buttonTestTag = "permission_action_location",
            )

            PermissionChecklistRow(
                icon = Icons.Outlined.PhoneInTalk,
                title = stringResource(R.string.perm_phone_state_title),
                subtitle = stringResource(R.string.perm_phone_state_desc),
                granted = permissions.hasPhoneStatePermission,
                onActivateClick = onRequestPhoneStatePermission,
                buttonTestTag = "permission_action_phone_state",
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionChecklistRow(
                    icon = Icons.Outlined.Notifications,
                    title = stringResource(R.string.perm_notification_title),
                    subtitle = stringResource(R.string.perm_notification_desc),
                    granted = permissions.hasNotificationPermission,
                    onActivateClick = onRequestNotificationPermission,
                    buttonTestTag = "permission_action_notification",
                )
            }
        }
    }
}

@Composable
private fun PermissionChecklistRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    onActivateClick: () -> Unit,
    buttonTestTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (granted) Icons.Filled.CheckCircle else icon,
            contentDescription = null,
            tint = if (granted) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.secondary
            },
            modifier = Modifier.size(20.dp),
        )

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
            )
        }

        if (granted) {
            Text(
                text = stringResource(R.string.status_active),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        } else {
            FilledTonalButton(
                onClick = onActivateClick,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag(buttonTestTag),
            ) {
                Text(
                    text = stringResource(R.string.action_activate),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun HeroCountdownCard(
    heroState: HeroCountdownUi,
    isUpdatingLocation: Boolean,
    onDetectLocationClick: () -> Unit,
) {
    val containerColor = when {
        heroState.isBlockingActive && !heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.primaryContainer
        heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.secondaryContainer
        else ->
            MaterialTheme.colorScheme.surfaceContainer
    }

    val badgeContainerColor = when {
        heroState.isBlockingActive && !heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.primary
        heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.secondary
        !heroState.hasAnyEnabledPrayer ->
            MaterialTheme.colorScheme.surfaceVariant
        else ->
            MaterialTheme.colorScheme.primaryContainer
    }

    val badgeTextColor = when {
        heroState.isBlockingActive && !heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.onPrimary
        heroState.isInEmergencyPause ->
            MaterialTheme.colorScheme.onSecondary
        !heroState.hasAnyEnabledPrayer ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else ->
            MaterialTheme.colorScheme.onPrimaryContainer
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("hero_countdown_card"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = badgeContainerColor,
            ) {
                Text(
                    text = heroState.statusBadge,
                    style = MaterialTheme.typography.labelMedium,
                    color = badgeTextColor,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = heroState.countdownText,
                style = MaterialTheme.typography.displayMedium,
                color = if (heroState.isBlockingActive && !heroState.isInEmergencyPause) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )

            Text(
                text = heroState.headlineText,
                style = MaterialTheme.typography.titleMedium,
                color = if (heroState.isBlockingActive && !heroState.isInEmergencyPause) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )

            Text(
                text = heroState.detailText,
                style = MaterialTheme.typography.bodySmall,
                color = if (heroState.isBlockingActive && !heroState.isInEmergencyPause) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            if (!heroState.hasLocation) {
                Spacer(modifier = Modifier.height(6.dp))
                Button(
                    onClick = onDetectLocationClick,
                    enabled = !isUpdatingLocation,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.testTag("hero_detect_location_button"),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MyLocation,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.action_detect_location))
                }
            }
        }
    }
}

@Composable
private fun PrayerScheduleCard(
    prayerRows: List<PrayerScheduleRowUi>,
    hasLocation: Boolean,
    onTogglePrayerEnabled: (PrayerName, Boolean) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("prayer_schedule_card"),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.home_schedule_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.home_schedule_method),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (!hasLocation || prayerRows.isEmpty()) {
                Text(
                    text = stringResource(R.string.home_schedule_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                )
            } else {
                prayerRows.forEachIndexed { index, row ->
                    PrayerScheduleRow(
                        row = row,
                        onToggleEnabled = { enabled ->
                            onTogglePrayerEnabled(row.prayer, enabled)
                        },
                    )
                    if (index < prayerRows.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 20.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PrayerScheduleRow(
    row: PrayerScheduleRowUi,
    onToggleEnabled: (Boolean) -> Unit,
) {
    val highlightColor = when {
        row.isCurrentlyBlocking -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        row.isNextUpcoming -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val contentAlpha = if (row.isEnabled) 1f else 0.48f
    val switchDescription = stringResource(R.string.cd_toggle_prayer, row.prayer.displayName)

    Surface(
        color = highlightColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .alpha(contentAlpha),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = row.prayer.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (row.isCurrentlyBlocking || row.isNextUpcoming) {
                            FontWeight.Bold
                        } else {
                            FontWeight.SemiBold
                        },
                        color = MaterialTheme.colorScheme.onSurface,
                    )

                    if (row.isCurrentlyBlocking) {
                        InlinePillBadge(
                            text = stringResource(R.string.badge_blocking_now),
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else if (row.isNextUpcoming) {
                        InlinePillBadge(
                            text = stringResource(R.string.badge_next),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }

                    if (row.ihtiyatMinutes != 0) {
                        val sign = if (row.ihtiyatMinutes > 0) "+" else ""
                        InlinePillBadge(
                            text = "${sign}${row.ihtiyatMinutes} mnt",
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text(
                    text = row.blockRangeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = row.correctedTimeText,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontFeatureSettings = "tnum",
                ),
                fontWeight = FontWeight.SemiBold,
                color = if (row.isCurrentlyBlocking) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.alpha(contentAlpha),
            )

            Switch(
                checked = row.isEnabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier
                    .semantics { contentDescription = switchDescription }
                    .testTag("prayer_toggle_${row.prayer.name.lowercase()}"),
            )
        }
    }
}

@Composable
private fun InlinePillBadge(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun TestOverlayActionButton(
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("test_overlay_button"),
    ) {
        Icon(
            imageVector = Icons.Filled.Visibility,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.action_test_block_overlay),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
