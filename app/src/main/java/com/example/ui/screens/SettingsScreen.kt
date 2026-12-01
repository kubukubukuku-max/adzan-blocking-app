package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerName
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.ShalatGuardUiState
import com.example.ui.viewmodel.ShalatGuardViewModel

@Composable
fun SettingsScreen(
    uiState: ShalatGuardUiState,
    onRefreshPermissions: () -> Unit,
    onTogglePrayerEnabled: (PrayerName, Boolean) -> Unit,
    onDurationChange: (PrayerName, Int) -> Unit,
    onApplyAllDurations: (Int) -> Unit,
    onIhtiyatChange: (PrayerName, Int) -> Unit,
    onResetScheduleDefaults: () -> Unit,
    onRequestPhoneStatePermission: () -> Unit,
    onCheckForUpdateClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentRefreshPermissions = rememberUpdatedState(onRefreshPermissions)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                currentRefreshPermissions.value()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val scrollState = rememberScrollState()
    val enabledCount = PrayerName.entries.count { uiState.enabledPrayers.isEnabled(it) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 680.dp)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_screen_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )

            // Bagian 1 — Pilihan Waktu Shalat Aktif
            SettingsSectionCard(
                title = stringResource(R.string.settings_active_prayers_title),
                subtitle = stringResource(R.string.settings_active_prayers_subtitle, enabledCount),
            ) {
                PrayerName.entries.forEachIndexed { index, prayer ->
                    val isEnabled = uiState.enabledPrayers.isEnabled(prayer)
                    val toggleDescription = stringResource(R.string.cd_toggle_prayer, prayer.displayName)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .alpha(if (isEnabled) 1f else 0.55f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = prayer.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (isEnabled) {
                                    stringResource(R.string.settings_prayer_enabled_status)
                                } else {
                                    stringResource(R.string.settings_prayer_disabled_status)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Switch(
                            checked = isEnabled,
                            onCheckedChange = { checked ->
                                onTogglePrayerEnabled(prayer, checked)
                            },
                            modifier = Modifier
                                .semantics { contentDescription = toggleDescription }
                                .testTag("settings_prayer_toggle_${prayer.name.lowercase()}"),
                        )
                    }
                    if (index < PrayerName.entries.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }

            // Bagian 2 — Durasi Blokir (Menit)
            SettingsSectionCard(
                title = stringResource(R.string.settings_duration_title),
                subtitle = stringResource(R.string.settings_duration_subtitle),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_quick_preset),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    listOf(15, 20, 30).forEach { presetMinutes ->
                        val allMatch = PrayerName.entries.all {
                            uiState.blockDurations.durationFor(it) == presetMinutes
                        }
                        FilterChip(
                            selected = allMatch,
                            onClick = { onApplyAllDurations(presetMinutes) },
                            label = {
                                Text(
                                    text = "$presetMinutes mnt",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            modifier = Modifier.testTag("duration_preset_$presetMinutes"),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                PrayerName.entries.forEachIndexed { index, prayer ->
                    val currentMinutes = uiState.blockDurations.durationFor(prayer)
                    NumberStepperRow(
                        label = prayer.displayName,
                        valueText = "$currentMinutes mnt",
                        canDecrement = currentMinutes > PrayerDurationConfig.MIN_BLOCK_DURATION_MINUTES,
                        canIncrement = currentMinutes < PrayerDurationConfig.MAX_BLOCK_DURATION_MINUTES,
                        onDecrement = { onDurationChange(prayer, currentMinutes - 1) },
                        onIncrement = { onDurationChange(prayer, currentMinutes + 1) },
                        decrementTag = "duration_dec_${prayer.name.lowercase()}",
                        incrementTag = "duration_inc_${prayer.name.lowercase()}",
                    )
                    if (index < PrayerName.entries.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }

            // Bagian 3 — Koreksi Jadwal / Ihtiyat (Menit)
            SettingsSectionCard(
                title = stringResource(R.string.settings_ihtiyat_title),
                subtitle = stringResource(R.string.settings_ihtiyat_subtitle),
                headerAction = {
                    TextButton(
                        onClick = onResetScheduleDefaults,
                        modifier = Modifier.testTag("reset_schedule_defaults_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.action_reset_default),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                },
            ) {
                PrayerName.entries.forEachIndexed { index, prayer ->
                    val currentOffset = uiState.ihtiyatOffsets.offsetFor(prayer)
                    val formattedOffset = when {
                        currentOffset > 0 -> "+$currentOffset mnt"
                        else -> "$currentOffset mnt"
                    }
                    NumberStepperRow(
                        label = prayer.displayName,
                        valueText = formattedOffset,
                        canDecrement = currentOffset > ShalatGuardViewModel.MIN_UI_IHTIYAT_MINUTES,
                        canIncrement = currentOffset < ShalatGuardViewModel.MAX_UI_IHTIYAT_MINUTES,
                        onDecrement = { onIhtiyatChange(prayer, currentOffset - 1) },
                        onIncrement = { onIhtiyatChange(prayer, currentOffset + 1) },
                        decrementTag = "ihtiyat_dec_${prayer.name.lowercase()}",
                        incrementTag = "ihtiyat_inc_${prayer.name.lowercase()}",
                    )
                    if (index < PrayerName.entries.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }

            // Bagian 4 — Info Mode Kunci Total
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("full_screen_lock_info_card"),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_total_lock_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.settings_total_lock_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!uiState.permissions.hasPhoneStatePermission) {
                            Spacer(modifier = Modifier.height(6.dp))
                            TextButton(
                                onClick = onRequestPhoneStatePermission,
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("settings_phone_state_permission_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.action_enable_phone_call_detection),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            // Bagian 5 — Tentang & Pembaruan
            SettingsSectionCard(
                title = stringResource(R.string.settings_about_update_title),
                subtitle = stringResource(R.string.settings_about_update_subtitle),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .testTag("about_update_card"),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(
                                    R.string.settings_version_format,
                                    BuildConfig.VERSION_NAME,
                                ),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("app_version_text"),
                            )
                        }

                        FilledTonalButton(
                            onClick = onCheckForUpdateClick,
                            enabled = !uiState.isCheckingForUpdate,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            modifier = Modifier.testTag("check_update_button"),
                        ) {
                            if (uiState.isCheckingForUpdate) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.action_checking_update),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.SystemUpdate,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.action_check_update),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    subtitle: String,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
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
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (headerAction != null) {
                    headerAction()
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun NumberStepperRow(
    label: String,
    valueText: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    decrementTag: String,
    incrementTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onDecrement,
                enabled = canDecrement,
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                modifier = Modifier
                    .size(48.dp)
                    .testTag(decrementTag),
            ) {
                Icon(
                    imageVector = Icons.Filled.Remove,
                    contentDescription = stringResource(R.string.cd_decrease, label),
                    modifier = Modifier.size(18.dp),
                )
            }

            Text(
                text = valueText,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontFeatureSettings = "tnum",
                ),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(74.dp),
            )

            IconButton(
                onClick = onIncrement,
                enabled = canIncrement,
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                modifier = Modifier
                    .size(48.dp)
                    .testTag(incrementTag),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.cd_increase, label),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
