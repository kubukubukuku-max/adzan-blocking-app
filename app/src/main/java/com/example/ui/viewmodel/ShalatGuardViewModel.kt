package com.example.ui.viewmodel

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.alarm.PrayerAlarmReceiver
import com.example.alarm.PrayerAlarmScheduler
import com.example.data.repository.ActiveBlockState
import com.example.data.repository.AppSettings
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerIhtiyatConfig
import com.example.data.repository.PrayerName
import com.example.domain.calculator.DailyPrayerSchedule
import com.example.domain.calculator.PrayerBlockWindow
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.location.LocationHelper
import com.example.location.LocationResult
import com.example.overlay.BlockOverlayManager
import com.example.service.ShalatBlockAccessibilityService
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SystemPermissionStatus(
    val hasLocationPermission: Boolean = false,
    val hasOverlayPermission: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val canScheduleExactAlarms: Boolean = false,
    val hasNotificationPermission: Boolean = true,
) {
    val allCriticalGranted: Boolean
        get() = hasLocationPermission &&
            hasOverlayPermission &&
            isAccessibilityEnabled &&
            canScheduleExactAlarms

    val allGranted: Boolean
        get() = allCriticalGranted && hasNotificationPermission

    val missingCount: Int
        get() = listOf(
            hasLocationPermission,
            hasOverlayPermission,
            isAccessibilityEnabled,
            canScheduleExactAlarms,
            hasNotificationPermission,
        ).count { !it }
}

data class InstalledAppUi(
    val packageName: String,
    val appName: String,
    val icon: ImageBitmap?,
    val isSystemApp: Boolean,
)

data class PrayerScheduleRowUi(
    val prayer: PrayerName,
    val correctedTimeText: String,
    val blockRangeText: String,
    val ihtiyatMinutes: Int,
    val blockDurationMinutes: Int,
    val isCurrentlyBlocking: Boolean,
    val isNextUpcoming: Boolean,
)

data class HeroCountdownUi(
    val hasLocation: Boolean = false,
    val isBlockingActive: Boolean = false,
    val isInEmergencyPause: Boolean = false,
    val focusPrayer: PrayerName? = null,
    val statusBadge: String = "Menunggu Lokasi",
    val countdownText: String = "--:--",
    val headlineText: String = "Atur lokasi untuk mulai menghitung jadwal shalat",
    val detailText: String = "Tekan Perbarui GPS di atas agar jadwal offline Kemenag RI otomatis terhitung.",
)

data class ShalatGuardUiState(
    val locationName: String? = null,
    val coordinatesText: String? = null,
    val isUpdatingLocation: Boolean = false,
    val permissions: SystemPermissionStatus = SystemPermissionStatus(),
    val heroState: HeroCountdownUi = HeroCountdownUi(),
    val prayerRows: List<PrayerScheduleRowUi> = emptyList(),
    val blockDurations: PrayerDurationConfig = PrayerDurationConfig(),
    val ihtiyatOffsets: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
    val whitelistedPackages: Set<String> = emptySet(),
    val installedApps: List<InstalledAppUi> = emptyList(),
    val isLoadingInstalledApps: Boolean = false,
    val snackbarMessage: String? = null,
)

class ShalatGuardViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val settingsRepository = AppSettingsRepository(appContext)
    private val locationHelper = LocationHelper(appContext, settingsRepository)
    private val prayerCalculator = PrayerTimeCalculator()
    private val alarmScheduler = PrayerAlarmScheduler(appContext, settingsRepository, prayerCalculator)
    private val testOverlayManager = BlockOverlayManager(appContext)

    private val nowTickerFlow = MutableStateFlow(System.currentTimeMillis())
    private val permissionStatusFlow = MutableStateFlow(readCurrentPermissionStatus())
    private val isUpdatingLocationFlow = MutableStateFlow(false)
    private val installedAppsFlow = MutableStateFlow<List<InstalledAppUi>>(emptyList())
    private val isLoadingAppsFlow = MutableStateFlow(false)
    private val snackbarMessageFlow = MutableStateFlow<String?>(null)

    private var cachedScheduleKey: ScheduleCacheKey? = null
    private var cachedSchedule: DailyPrayerSchedule? = null

    private data class ScheduleCacheKey(
        val latitude: Double,
        val longitude: Double,
        val date: LocalDate,
        val zoneId: ZoneId,
        val ihtiyat: PrayerIhtiyatConfig,
        val durations: PrayerDurationConfig,
    )

    private data class AuxiliaryUiState(
        val isUpdatingLocation: Boolean,
        val installedApps: List<InstalledAppUi>,
        val isLoadingApps: Boolean,
        val snackbarMessage: String?,
    )

    private val auxiliaryFlow = combine(
        isUpdatingLocationFlow,
        installedAppsFlow,
        isLoadingAppsFlow,
        snackbarMessageFlow,
    ) { isUpdatingLocation, apps, isLoadingApps, snackbar ->
        AuxiliaryUiState(
            isUpdatingLocation = isUpdatingLocation,
            installedApps = apps,
            isLoadingApps = isLoadingApps,
            snackbarMessage = snackbar,
        )
    }

    val uiState: StateFlow<ShalatGuardUiState> = combine(
        settingsRepository.settingsFlow,
        nowTickerFlow,
        permissionStatusFlow,
        auxiliaryFlow,
    ) { settings, nowMillis, permissions, aux ->
        buildUiState(
            settings = settings,
            nowMillis = nowMillis,
            permissions = permissions,
            aux = aux,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ShalatGuardUiState(
            permissions = permissionStatusFlow.value,
        ),
    )

    init {
        startRealtimeClockTicker()
        resyncScheduleOnResume()
    }

    override fun onCleared() {
        testOverlayManager.hide()
        super.onCleared()
    }

    fun refreshPermissions() {
        permissionStatusFlow.value = readCurrentPermissionStatus()
    }

    fun resyncScheduleOnResume() {
        refreshPermissions()
        viewModelScope.launch(Dispatchers.IO) {
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
        }
    }

    fun refreshGpsLocation() {
        if (isUpdatingLocationFlow.value) return
        viewModelScope.launch {
            isUpdatingLocationFlow.value = true
            try {
                when (val result = locationHelper.fetchAndSaveCurrentLocation()) {
                    is LocationResult.Success -> {
                        withContext(Dispatchers.IO) {
                            alarmScheduler.scheduleForSavedSettings()
                            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
                        }
                        snackbarMessageFlow.value =
                            "Lokasi diperbarui: ${result.location.locationName}"
                    }

                    LocationResult.PermissionDenied -> {
                        snackbarMessageFlow.value =
                            "Izin lokasi belum diberikan. Aktifkan izin lokasi terlebih dahulu."
                    }

                    LocationResult.LocationServicesDisabled -> {
                        snackbarMessageFlow.value =
                            "GPS perangkat nonaktif. Nyalakan layanan lokasi lalu coba lagi."
                    }

                    LocationResult.Unavailable -> {
                        snackbarMessageFlow.value =
                            "Sinyal GPS belum ditemukan. Coba di area terbuka beberapa saat lagi."
                    }

                    is LocationResult.Error -> {
                        snackbarMessageFlow.value = result.message
                    }
                }
            } finally {
                isUpdatingLocationFlow.value = false
                refreshPermissions()
            }
        }
    }

    fun updateBlockDuration(prayer: PrayerName, durationMinutes: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.setBlockDuration(prayer, durationMinutes)
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
        }
    }

    fun applyDurationToAllPrayers(durationMinutes: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val clamped = durationMinutes.coerceIn(
                PrayerDurationConfig.MIN_BLOCK_DURATION_MINUTES,
                PrayerDurationConfig.MAX_BLOCK_DURATION_MINUTES,
            )
            settingsRepository.setAllBlockDurations(
                PrayerDurationConfig(
                    subuhMinutes = clamped,
                    zuhurMinutes = clamped,
                    asarMinutes = clamped,
                    maghribMinutes = clamped,
                    isyaMinutes = clamped,
                )
            )
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
            snackbarMessageFlow.value = "Durasi semua waktu shalat diatur ke $clamped menit."
        }
    }

    fun updateIhtiyat(prayer: PrayerName, offsetMinutes: Int) {
        val clamped = offsetMinutes.coerceIn(MIN_UI_IHTIYAT_MINUTES, MAX_UI_IHTIYAT_MINUTES)
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.setIhtiyat(prayer, clamped)
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
        }
    }

    fun resetSchedulePreferences() {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.resetSchedulePreferencesToDefaults()
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
            snackbarMessageFlow.value = "Durasi blokir (20 mnt) dan ihtiyat (0 mnt) dikembalikan ke default."
        }
    }

    fun toggleWhitelistedPackage(packageName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.toggleWhitelistedPackage(packageName)
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
        }
    }

    fun loadInstalledAppsIfNeeded(forceReload: Boolean = false) {
        if (isLoadingAppsFlow.value) return
        if (!forceReload && installedAppsFlow.value.isNotEmpty()) return

        viewModelScope.launch {
            isLoadingAppsFlow.value = true
            try {
                val loaded = withContext(Dispatchers.IO) {
                    queryLaunchableInstalledApps()
                }
                installedAppsFlow.value = loaded
            } finally {
                isLoadingAppsFlow.value = false
            }
        }
    }

    fun triggerTestBlockOverlay() {
        refreshPermissions()
        if (!testOverlayManager.canDrawOverlays()) {
            snackbarMessageFlow.value =
                "Aktifkan izin Display Over Other Apps terlebih dahulu untuk menguji layar blokir."
            return
        }

        val previewPrayer = uiState.value.heroState.focusPrayer ?: PrayerName.ZUHUR
        val previewEndMillis = System.currentTimeMillis() + TEST_OVERLAY_DURATION_MILLIS

        testOverlayManager.show(
            prayer = previewPrayer,
            blockEndEpochMillis = previewEndMillis,
            onCloseApp = {
                testOverlayManager.hide()
                snackbarMessageFlow.value = "Simulasi layar blokir ditutup."
            },
            onEmergencyGranted = { reason ->
                testOverlayManager.hide()
                snackbarMessageFlow.value =
                    "Tes Akses Darurat berhasil (${reason.length} karakter terverifikasi)."
            },
            onBlockExpired = {
                testOverlayManager.hide()
            },
        )
    }

    fun clearSnackbarMessage() {
        snackbarMessageFlow.value = null
    }

    private fun startRealtimeClockTicker() {
        viewModelScope.launch {
            while (isActive) {
                nowTickerFlow.value = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    private fun buildUiState(
        settings: AppSettings,
        nowMillis: Long,
        permissions: SystemPermissionStatus,
        aux: AuxiliaryUiState,
    ): ShalatGuardUiState {
        val location = settings.savedLocation
        if (location == null) {
            return ShalatGuardUiState(
                locationName = null,
                coordinatesText = null,
                isUpdatingLocation = aux.isUpdatingLocation,
                permissions = permissions,
                heroState = HeroCountdownUi(),
                prayerRows = emptyList(),
                blockDurations = settings.blockDurations,
                ihtiyatOffsets = settings.ihtiyatOffsets,
                whitelistedPackages = settings.whitelistedPackages,
                installedApps = aux.installedApps,
                isLoadingInstalledApps = aux.isLoadingApps,
                snackbarMessage = aux.snackbarMessage,
            )
        }

        val zoneId = ZoneId.systemDefault()
        val nowZoned = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val today = nowZoned.toLocalDate()

        val schedule = getOrComputeDailySchedule(
            latitude = location.latitude,
            longitude = location.longitude,
            date = today,
            zoneId = zoneId,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
        )

        val liveActiveWindow = schedule.windows.firstOrNull { it.isBlockingAt(nowZoned) }
            ?: prayerCalculator.findActiveBlockWindow(
                now = nowZoned,
                latitude = location.latitude,
                longitude = location.longitude,
                ihtiyat = settings.ihtiyatOffsets,
                durations = settings.blockDurations,
            )

        val storedActive = settings.activeBlockState
        val isBlockingWindowNow = liveActiveWindow != null || storedActive.isWithinBlockWindowAt(nowMillis)
        val isInEmergencyPause = isBlockingWindowNow && storedActive.isInEmergencyPauseAt(nowMillis)

        val nextWindow = prayerCalculator.findNextBlockWindow(
            now = nowZoned,
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
        )

        val activePrayer = liveActiveWindow?.prayer ?: storedActive.activePrayer
        val activeEndMillis = liveActiveWindow?.blockEndEpochMillis
            ?: storedActive.blockEndEpochMillis

        val heroState = buildHeroCountdownState(
            nowMillis = nowMillis,
            zoneId = zoneId,
            isBlockingWindowNow = isBlockingWindowNow,
            isInEmergencyPause = isInEmergencyPause,
            activePrayer = activePrayer,
            activeEndMillis = activeEndMillis,
            storedActive = storedActive,
            nextWindow = nextWindow,
        )

        val rows = schedule.windows.map { window ->
            val startFormatted = window.blockStartTime.format(TIME_FORMATTER)
            val endFormatted = window.blockEndTime.format(TIME_FORMATTER)
            PrayerScheduleRowUi(
                prayer = window.prayer,
                correctedTimeText = window.correctedPrayerTime.format(TIME_FORMATTER),
                blockRangeText = "Blokir $startFormatted – $endFormatted",
                ihtiyatMinutes = window.ihtiyatMinutes,
                blockDurationMinutes = window.blockDurationMinutes,
                isCurrentlyBlocking = isBlockingWindowNow && activePrayer == window.prayer,
                isNextUpcoming = !isBlockingWindowNow &&
                    nextWindow.prayer == window.prayer &&
                    nextWindow.correctedPrayerTime.toLocalDate() == today,
            )
        }

        val displayLocationName = location.locationName.ifBlank {
            LocationHelper.formatCoordinates(location.latitude, location.longitude)
        }

        return ShalatGuardUiState(
            locationName = displayLocationName,
            coordinatesText = LocationHelper.formatCoordinates(location.latitude, location.longitude),
            isUpdatingLocation = aux.isUpdatingLocation,
            permissions = permissions,
            heroState = heroState,
            prayerRows = rows,
            blockDurations = settings.blockDurations,
            ihtiyatOffsets = settings.ihtiyatOffsets,
            whitelistedPackages = settings.whitelistedPackages,
            installedApps = aux.installedApps,
            isLoadingInstalledApps = aux.isLoadingApps,
            snackbarMessage = aux.snackbarMessage,
        )
    }

    private fun buildHeroCountdownState(
        nowMillis: Long,
        zoneId: ZoneId,
        isBlockingWindowNow: Boolean,
        isInEmergencyPause: Boolean,
        activePrayer: PrayerName?,
        activeEndMillis: Long,
        storedActive: ActiveBlockState,
        nextWindow: PrayerBlockWindow,
    ): HeroCountdownUi {
        if (isBlockingWindowNow && activePrayer != null && activeEndMillis > nowMillis) {
            val endTimeFormatted = Instant.ofEpochMilli(activeEndMillis)
                .atZone(zoneId)
                .format(TIME_FORMATTER)

            if (isInEmergencyPause) {
                val pauseRemaining = storedActive.remainingEmergencyPauseMillisAt(nowMillis)
                return HeroCountdownUi(
                    hasLocation = true,
                    isBlockingActive = true,
                    isInEmergencyPause = true,
                    focusPrayer = activePrayer,
                    statusBadge = "Jeda Darurat Aktif",
                    countdownText = formatCountdown(pauseRemaining),
                    headlineText = "Waktu ${activePrayer.displayName} (Dijeda 5 Menit)",
                    detailText = "Otomatis terkunci kembali setelah jeda selesai • Blokir berakhir $endTimeFormatted",
                )
            }

            val remainingBlock = (activeEndMillis - nowMillis).coerceAtLeast(0L)
            return HeroCountdownUi(
                hasLocation = true,
                isBlockingActive = true,
                isInEmergencyPause = false,
                focusPrayer = activePrayer,
                statusBadge = "Blokir Sedang Aktif",
                countdownText = formatCountdown(remainingBlock),
                headlineText = "Waktu ${activePrayer.displayName}",
                detailText = "Aplikasi non-whitelist terkunci hingga pukul $endTimeFormatted",
            )
        }

        val untilNextBlock = (nextWindow.blockStartEpochMillis - nowMillis).coerceAtLeast(0L)
        val blockStartFormatted = nextWindow.blockStartTime.format(TIME_FORMATTER)
        val prayerTimeFormatted = nextWindow.correctedPrayerTime.format(TIME_FORMATTER)

        return HeroCountdownUi(
            hasLocation = true,
            isBlockingActive = false,
            isInEmergencyPause = false,
            focusPrayer = nextWindow.prayer,
            statusBadge = "Menuju Blokir Berikutnya",
            countdownText = formatCountdown(untilNextBlock),
            headlineText = "Blokir ${nextWindow.prayer.displayName} pukul $blockStartFormatted",
            detailText = "Azan ${nextWindow.prayer.displayName} $prayerTimeFormatted • Durasi blokir ${nextWindow.blockDurationMinutes} menit",
        )
    }

    private fun getOrComputeDailySchedule(
        latitude: Double,
        longitude: Double,
        date: LocalDate,
        zoneId: ZoneId,
        ihtiyat: PrayerIhtiyatConfig,
        durations: PrayerDurationConfig,
    ): DailyPrayerSchedule {
        val key = ScheduleCacheKey(
            latitude = latitude,
            longitude = longitude,
            date = date,
            zoneId = zoneId,
            ihtiyat = ihtiyat,
            durations = durations,
        )
        val existing = cachedSchedule
        if (existing != null && cachedScheduleKey == key) {
            return existing
        }
        val computed = prayerCalculator.calculateDailySchedule(
            latitude = latitude,
            longitude = longitude,
            date = date,
            zoneId = zoneId,
            ihtiyat = ihtiyat,
            durations = durations,
        )
        cachedScheduleKey = key
        cachedSchedule = computed
        return computed
    }

    private fun readCurrentPermissionStatus(): SystemPermissionStatus {
        val hasLocation = locationHelper.hasLocationPermission()
        val hasOverlay = Settings.canDrawOverlays(appContext)
        val isAccessibility = isShalatBlockAccessibilityEnabled()
        val exactAlarms = alarmScheduler.canScheduleExactAlarms()
        val hasNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        return SystemPermissionStatus(
            hasLocationPermission = hasLocation,
            hasOverlayPermission = hasOverlay,
            isAccessibilityEnabled = isAccessibility,
            canScheduleExactAlarms = exactAlarms,
            hasNotificationPermission = hasNotifications,
        )
    }

    private fun isShalatBlockAccessibilityEnabled(): Boolean {
        val expectedComponent = ComponentName(
            appContext,
            ShalatBlockAccessibilityService::class.java,
        )
        val fullName = expectedComponent.flattenToString()
        val shortName = expectedComponent.flattenToShortString()

        val enabledServices = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()

        val enabledTokens = enabledServices.split(':').map { it.trim() }
        if (enabledTokens.any { it.equals(fullName, ignoreCase = true) || it.equals(shortName, ignoreCase = true) }) {
            return true
        }

        val accessibilityManager =
            appContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
        val runningServices = accessibilityManager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        return runningServices.any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo
            serviceInfo != null &&
                serviceInfo.packageName == appContext.packageName &&
                serviceInfo.name == ShalatBlockAccessibilityService::class.java.name
        }
    }

    private fun queryLaunchableInstalledApps(): List<InstalledAppUi> {
        val packageManager = appContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = packageManager.queryIntentActivities(
            launcherIntent,
            PackageManager.MATCH_ALL,
        )

        val uniqueByPackage = LinkedHashMap<String, InstalledAppUi>()
        for (resolveInfo in resolveInfos) {
            val activityInfo = resolveInfo.activityInfo ?: continue
            val pkg = activityInfo.packageName ?: continue
            if (pkg == appContext.packageName || uniqueByPackage.containsKey(pkg)) {
                continue
            }

            val label = resolveInfo.loadLabel(packageManager)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: pkg
            val isSystem = (activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val iconBitmap = try {
                resolveInfo.loadIcon(packageManager)
                    ?.toBitmap(width = APP_ICON_SIZE_PX, height = APP_ICON_SIZE_PX)
                    ?.asImageBitmap()
            } catch (_: Exception) {
                null
            }

            uniqueByPackage[pkg] = InstalledAppUi(
                packageName = pkg,
                appName = label,
                icon = iconBitmap,
                isSystemApp = isSystem,
            )
        }

        return uniqueByPackage.values.sortedBy { it.appName.lowercase(Locale.getDefault()) }
    }

    companion object {
        const val MIN_UI_IHTIYAT_MINUTES = -15
        const val MAX_UI_IHTIYAT_MINUTES = 60
        private const val APP_ICON_SIZE_PX = 96
        private const val TEST_OVERLAY_DURATION_MILLIS = 5 * 60 * 1000L
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun formatCountdown(millis: Long): String {
            val totalSeconds = ((millis + 999L) / 1_000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }
    }
}
