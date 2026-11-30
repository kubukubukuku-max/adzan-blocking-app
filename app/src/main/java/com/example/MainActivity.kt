package com.example

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.ShalatGuardTheme
import com.example.ui.util.PermissionNavigationHelper
import com.example.ui.viewmodel.ShalatGuardViewModel

private enum class ShalatGuardTab(
    val labelResId: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
) {
    HOME(
        labelResId = R.string.nav_home,
        selectedIcon = Icons.Filled.Home,
        unselectedIcon = Icons.Outlined.Home,
        testTag = "nav_tab_home",
    ),
    SETTINGS(
        labelResId = R.string.nav_settings,
        selectedIcon = Icons.Filled.Tune,
        unselectedIcon = Icons.Outlined.Tune,
        testTag = "nav_tab_settings",
    ),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ShalatGuardTheme {
                ShalatGuardApp()
            }
        }
    }
}

@Composable
fun ShalatGuardApp(
    viewModel: ShalatGuardViewModel = viewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(ShalatGuardTab.HOME) }
    val snackbarHostState = remember { SnackbarHostState() }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        viewModel.refreshPermissions()
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            viewModel.refreshGpsLocation()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.refreshPermissions()
    }

    val phoneStatePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.resyncScheduleOnResume()
    }

    // Periksa ulang seluruh izin & sinkronkan alarm setiap kali aplikasi kembali dibuka (ON_RESUME).
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.resyncScheduleOnResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val message = uiState.snackbarMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearSnackbarMessage()
        }
    }

    BackHandler(enabled = selectedTab != ShalatGuardTab.HOME) {
        selectedTab = ShalatGuardTab.HOME
    }

    val requestLocationOrRefresh: () -> Unit = {
        if (uiState.permissions.hasLocationPermission) {
            viewModel.refreshGpsLocation()
        } else {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    val requestNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            PermissionNavigationHelper.openNotificationSettings(context)
        }
    }

    val requestPhoneStatePermission: () -> Unit = {
        phoneStatePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 840.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 0.dp,
                    ) {
                        ShalatGuardTab.entries.forEach { tab ->
                            val isSelected = selectedTab == tab
                            NavigationBarItem(
                                selected = isSelected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (isSelected) {
                                            tab.selectedIcon
                                        } else {
                                            tab.unselectedIcon
                                        },
                                        contentDescription = stringResource(tab.labelResId),
                                    )
                                },
                                label = {
                                    Text(text = stringResource(tab.labelResId))
                                },
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        ShalatGuardTab.entries.forEach { tab ->
                            val isSelected = selectedTab == tab
                            NavigationRailItem(
                                selected = isSelected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (isSelected) {
                                            tab.selectedIcon
                                        } else {
                                            tab.unselectedIcon
                                        },
                                        contentDescription = stringResource(tab.labelResId),
                                    )
                                },
                                label = {
                                    Text(text = stringResource(tab.labelResId))
                                },
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        ShalatGuardTab.HOME -> {
                            HomeScreen(
                                uiState = uiState,
                                onRefreshGpsClick = requestLocationOrRefresh,
                                onRequestLocationPermission = {
                                    locationPermissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.ACCESS_FINE_LOCATION,
                                            Manifest.permission.ACCESS_COARSE_LOCATION,
                                        )
                                    )
                                },
                                onOpenOverlaySettings = {
                                    PermissionNavigationHelper.openOverlaySettings(context)
                                },
                                onOpenAccessibilitySettings = {
                                    PermissionNavigationHelper.openAccessibilitySettings(context)
                                },
                                onOpenExactAlarmSettings = {
                                    PermissionNavigationHelper.openExactAlarmSettings(context)
                                },
                                onRequestNotificationPermission = requestNotificationPermission,
                                onRequestPhoneStatePermission = requestPhoneStatePermission,
                                onTogglePrayerEnabled = { prayer, enabled ->
                                    viewModel.setPrayerEnabled(prayer, enabled)
                                },
                                onTestBlockOverlayClick = {
                                    viewModel.triggerTestBlockOverlay()
                                },
                                onStartUpdateDownload = {
                                    viewModel.startInAppUpdateDownload()
                                },
                                onCancelUpdateDownload = {
                                    viewModel.cancelInAppUpdateDownload()
                                },
                                onOpenInstallPermissionForUpdate = {
                                    viewModel.openUnknownAppSourcesForUpdate()
                                },
                                onLaunchUpdateInstaller = {
                                    viewModel.triggerDownloadedApkInstall()
                                },
                                onDismissUpdateDialog = {
                                    viewModel.dismissUpdateDialog()
                                },
                            )
                        }

                        ShalatGuardTab.SETTINGS -> {
                            SettingsScreen(
                                uiState = uiState,
                                onTogglePrayerEnabled = { prayer, enabled ->
                                    viewModel.setPrayerEnabled(prayer, enabled)
                                },
                                onDurationChange = { prayer, minutes ->
                                    viewModel.updateBlockDuration(prayer, minutes)
                                },
                                onApplyAllDurations = { minutes ->
                                    viewModel.applyDurationToAllPrayers(minutes)
                                },
                                onIhtiyatChange = { prayer, offsetMinutes ->
                                    viewModel.updateIhtiyat(prayer, offsetMinutes)
                                },
                                onResetScheduleDefaults = {
                                    viewModel.resetSchedulePreferences()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
