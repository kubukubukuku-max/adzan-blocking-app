package com.example.ui.viewmodel

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.alarm.PrayerAlarmReceiver
import com.example.alarm.PrayerAlarmScheduler
import com.example.data.repository.ActiveBlockState
import com.example.data.repository.AppSettings
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerEnabledConfig
import com.example.data.repository.PrayerIhtiyatConfig
import com.example.data.repository.PrayerName
import com.example.domain.calculator.DailyPrayerSchedule
import com.example.domain.calculator.PrayerBlockWindow
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.location.LocationHelper
import com.example.location.LocationResult
import com.example.overlay.BlockOverlayManager
import com.example.service.ShalatBlockAccessibilityService
import com.example.update.ApkDownloadResult
import com.example.update.ApkDownloader
import com.example.update.ReleaseUpdateInfo
import com.example.update.UpdateChecker
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val hasPhoneStatePermission: Boolean = false,
) {
    val allCriticalGranted: Boolean
        get() = hasLocationPermission &&
            hasOverlayPermission &&
            isAccessibilityEnabled &&
            canScheduleExactAlarms

    val allGranted: Boolean
        get() = allCriticalGranted && hasNotificationPermission && hasPhoneStatePermission

    val missingCount: Int
        get() = listOf(
            hasLocationPermission,
            hasOverlayPermission,
            isAccessibilityEnabled,
            canScheduleExactAlarms,
            hasNotificationPermission,
            hasPhoneStatePermission,
        ).count { !it }
}

data class PrayerScheduleRowUi(
    val prayer: PrayerName,
    val correctedTimeText: String,
    val blockRangeText: String,
    val ihtiyatMinutes: Int,
    val blockDurationMinutes: Int,
    val isEnabled: Boolean,
    val isCurrentlyBlocking: Boolean,
    val isNextUpcoming: Boolean,
)

data class HeroCountdownUi(
    val hasLocation: Boolean = false,
    val isBlockingActive: Boolean = false,
    val isInEmergencyPause: Boolean = false,
    val hasAnyEnabledPrayer: Boolean = true,
    val focusPrayer: PrayerName? = null,
    val statusBadge: String = "Menunggu Lokasi",
    val countdownText: String = "--:--",
    val headlineText: String = "Atur lokasi untuk mulai menghitung jadwal shalat",
    val detailText: String = "Tekan Perbarui GPS di atas agar jadwal offline Kemenag RI otomatis terhitung.",
)

sealed interface UpdateDialogState {
    val releaseInfo: ReleaseUpdateInfo

    data class Available(
        override val releaseInfo: ReleaseUpdateInfo,
    ) : UpdateDialogState

    data class Downloading(
        override val releaseInfo: ReleaseUpdateInfo,
        val progressPercent: Int = 0,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = -1L,
    ) : UpdateDialogState

    data class NeedsInstallPermission(
        override val releaseInfo: ReleaseUpdateInfo,
        val apkFile: File,
    ) : UpdateDialogState

    data class ReadyToInstall(
        override val releaseInfo: ReleaseUpdateInfo,
        val apkFile: File,
    ) : UpdateDialogState

    data class Error(
        override val releaseInfo: ReleaseUpdateInfo,
        val errorMessage: String,
    ) : UpdateDialogState
}

data class ShalatGuardUiState(
    val locationName: String? = null,
    val coordinatesText: String? = null,
    val isUpdatingLocation: Boolean = false,
    val permissions: SystemPermissionStatus = SystemPermissionStatus(),
    val heroState: HeroCountdownUi = HeroCountdownUi(),
    val prayerRows: List<PrayerScheduleRowUi> = emptyList(),
    val enabledPrayers: PrayerEnabledConfig = PrayerEnabledConfig(),
    val blockDurations: PrayerDurationConfig = PrayerDurationConfig(),
    val ihtiyatOffsets: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
    val updateDialogState: UpdateDialogState? = null,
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
    private val updateChecker = UpdateChecker()
    private val apkDownloader = ApkDownloader(appContext)

    private val nowTickerFlow = MutableStateFlow(System.currentTimeMillis())
    private val permissionStatusFlow = MutableStateFlow(readCurrentPermissionStatus())
    private val isUpdatingLocationFlow = MutableStateFlow(false)
    private val updateDialogStateFlow = MutableStateFlow<UpdateDialogState?>(null)
    private val snackbarMessageFlow = MutableStateFlow<String?>(null)

    private var downloadUpdateJob: Job? = null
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
        val updateDialogState: UpdateDialogState?,
        val snackbarMessage: String?,
    )

    private val auxiliaryFlow = combine(
        isUpdatingLocationFlow,
        updateDialogStateFlow,
        snackbarMessageFlow,
    ) { isUpdatingLocation, updateState, snackbar ->
        AuxiliaryUiState(
            isUpdatingLocation = isUpdatingLocation,
            updateDialogState = updateState,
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
        checkForAppUpdateSilently()
    }

    override fun onCleared() {
        downloadUpdateJob?.cancel()
        testOverlayManager.hide()
        super.onCleared()
    }

    fun refreshPermissions() {
        permissionStatusFlow.value = readCurrentPermissionStatus()
    }

    fun resyncScheduleOnResume() {
        refreshPermissions()
        resumePendingApkInstallIfPermitted()
        viewModelScope.launch(Dispatchers.IO) {
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
        }
    }

    private fun checkForAppUpdateSilently() {
        viewModelScope.launch {
            val latestRelease = updateChecker.checkForUpdateSilently()
            if (latestRelease != null && updateDialogStateFlow.value == null) {
                updateDialogStateFlow.value = UpdateDialogState.Available(latestRelease)
            }
        }
    }

    fun startInAppUpdateDownload() {
        val currentState = updateDialogStateFlow.value ?: return
        if (currentState is UpdateDialogState.Downloading) return
        val release = currentState.releaseInfo

        downloadUpdateJob?.cancel()
        updateDialogStateFlow.value = UpdateDialogState.Downloading(
            releaseInfo = release,
            progressPercent = 0,
            downloadedBytes = 0L,
            totalBytes = release.apkSizeBytes,
        )

        downloadUpdateJob = viewModelScope.launch {
            try {
                val result = apkDownloader.downloadApk(
                    downloadUrl = release.apkDownloadUrl,
                    expectedSizeBytes = release.apkSizeBytes,
                ) { percent, downloadedBytes, totalBytes ->
                    updateDialogStateFlow.value = UpdateDialogState.Downloading(
                        releaseInfo = release,
                        progressPercent = percent,
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                    )
                }

                when (result) {
                    is ApkDownloadResult.Success -> {
                        handleApkDownloadCompleted(release, result.apkFile)
                    }

                    is ApkDownloadResult.Error -> {
                        updateDialogStateFlow.value = UpdateDialogState.Error(
                            releaseInfo = release,
                            errorMessage = result.message,
                        )
                    }
                }
            } catch (_: CancellationException) {
                // Dibatalkan pengguna — state sudah diperbarui di cancelInAppUpdateDownload().
            }
        }
    }

    fun cancelInAppUpdateDownload() {
        downloadUpdateJob?.cancel()
        downloadUpdateJob = null
        val release = updateDialogStateFlow.value?.releaseInfo
        updateDialogStateFlow.value = release?.let { UpdateDialogState.Available(it) }
    }

    fun openUnknownAppSourcesForUpdate() {
        apkDownloader.openUnknownAppSourcesSettings()
    }

    fun triggerDownloadedApkInstall() {
        val state = updateDialogStateFlow.value ?: return
        val apkFile = when (state) {
            is UpdateDialogState.ReadyToInstall -> state.apkFile
            is UpdateDialogState.NeedsInstallPermission -> state.apkFile
            else -> return
        }
        handleApkDownloadCompleted(state.releaseInfo, apkFile)
    }

    fun dismissUpdateDialog() {
        if (updateDialogStateFlow.value is UpdateDialogState.Downloading) return
        updateDialogStateFlow.value = null
    }

    private fun handleApkDownloadCompleted(
        release: ReleaseUpdateInfo,
        apkFile: File,
    ) {
        if (!apkDownloader.canRequestPackageInstalls()) {
            updateDialogStateFlow.value = UpdateDialogState.NeedsInstallPermission(
                releaseInfo = release,
                apkFile = apkFile,
            )
            apkDownloader.openUnknownAppSourcesSettings()
            return
        }

        updateDialogStateFlow.value = UpdateDialogState.ReadyToInstall(
            releaseInfo = release,
            apkFile = apkFile,
        )
        val launched = apkDownloader.launchApkInstaller(apkFile)
        if (!launched) {
            updateDialogStateFlow.value = UpdateDialogState.Error(
                releaseInfo = release,
                errorMessage = "Gagal membuka installer Android. Coba tekan Instal Sekarang kembali.",
            )
        }
    }

    private fun resumePendingApkInstallIfPermitted() {
        val pendingState = updateDialogStateFlow.value as? UpdateDialogState.NeedsInstallPermission
            ?: return
        if (apkDownloader.canRequestPackageInstalls()) {
            handleApkDownloadCompleted(pendingState.releaseInfo, pendingState.apkFile)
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

    fun setPrayerEnabled(prayer: PrayerName, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepository.setPrayerEnabled(prayer, enabled)
            if (!enabled) {
                settingsRepository.endActiveBlock(expectedPrayer = prayer)
            }
            alarmScheduler.scheduleForSavedSettings()
            PrayerAlarmReceiver.notifyBlockStateChanged(appContext)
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
            snackbarMessageFlow.value =
                "Semua waktu shalat diaktifkan, durasi blokir (20 mnt) dan ihtiyat (0 mnt) dikembalikan ke default."
        }
    }

    fun triggerTestBlockOverlay() {
        refreshPermissions()
        if (!testOverlayManager.canDrawOverlays()) {
            snackbarMessageFlow.value =
                "Aktifkan izin Display Over Other Apps terlebih dahulu untuk menguji layar kunci."
            return
        }

        val previewPrayer = uiState.value.heroState.focusPrayer ?: PrayerName.ZUHUR
        val previewEndMillis = System.currentTimeMillis() + TEST_OVERLAY_DURATION_MILLIS

        testOverlayManager.showOverlay(
            prayer = previewPrayer,
            blockEndEpochMillis = previewEndMillis,
            onEmergencyGranted = { reason ->
                testOverlayManager.hide()
                snackbarMessageFlow.value =
                    "Tes Akses Darurat berhasil (${reason.length} karakter terverifikasi)."
            },
            onBlockExpired = {
                testOverlayManager.hide()
            },
            isTestPreview = true,
            onTestDismissed = {
                snackbarMessageFlow.value = "Simulasi layar kunci total ditutup."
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
                heroState = HeroCountdownUi(
                    hasAnyEnabledPrayer = settings.enabledPrayers.hasAnyEnabled(),
                ),
                prayerRows = emptyList(),
                enabledPrayers = settings.enabledPrayers,
                blockDurations = settings.blockDurations,
                ihtiyatOffsets = settings.ihtiyatOffsets,
                updateDialogState = aux.updateDialogState,
                snackbarMessage = aux.snackbarMessage,
            )
        }

        val zoneId = ZoneId.systemDefault()
        val nowZoned = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val today = nowZoned.toLocalDate()
        val enabledPrayers = settings.enabledPrayers

        val schedule = getOrComputeDailySchedule(
            latitude = location.latitude,
            longitude = location.longitude,
            date = today,
            zoneId = zoneId,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
        )

        val liveActiveWindow = schedule.windows.firstOrNull {
            enabledPrayers.isEnabled(it.prayer) && it.isBlockingAt(nowZoned)
        } ?: prayerCalculator.findActiveBlockWindow(
            now = nowZoned,
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
            enabledPrayers = enabledPrayers,
        )

        val storedActive = settings.activeBlockState
        val storedActiveStillEnabled = storedActive.isWithinBlockWindowAt(nowMillis) &&
            storedActive.activePrayer != null &&
            enabledPrayers.isEnabled(storedActive.activePrayer)

        val isBlockingWindowNow = liveActiveWindow != null || storedActiveStillEnabled
        val isInEmergencyPause = isBlockingWindowNow && storedActive.isInEmergencyPauseAt(nowMillis)

        val nextWindow = prayerCalculator.findNextEnabledBlockWindow(
            now = nowZoned,
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
            enabledPrayers = enabledPrayers,
        )

        val activePrayer = liveActiveWindow?.prayer ?: if (storedActiveStillEnabled) {
            storedActive.activePrayer
        } else {
            null
        }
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
            val isEnabled = enabledPrayers.isEnabled(window.prayer)
            val startFormatted = window.blockStartTime.format(TIME_FORMATTER)
            val endFormatted = window.blockEndTime.format(TIME_FORMATTER)
            PrayerScheduleRowUi(
                prayer = window.prayer,
                correctedTimeText = window.correctedPrayerTime.format(TIME_FORMATTER),
                blockRangeText = if (isEnabled) {
                    "Kunci $startFormatted – $endFormatted"
                } else {
                    "Blokir nonaktif"
                },
                ihtiyatMinutes = window.ihtiyatMinutes,
                blockDurationMinutes = window.blockDurationMinutes,
                isEnabled = isEnabled,
                isCurrentlyBlocking = isEnabled && isBlockingWindowNow && activePrayer == window.prayer,
                isNextUpcoming = isEnabled &&
                    !isBlockingWindowNow &&
                    nextWindow != null &&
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
            enabledPrayers = enabledPrayers,
            blockDurations = settings.blockDurations,
            ihtiyatOffsets = settings.ihtiyatOffsets,
            updateDialogState = aux.updateDialogState,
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
        nextWindow: PrayerBlockWindow?,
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
                    hasAnyEnabledPrayer = true,
                    focusPrayer = activePrayer,
                    statusBadge = "Jeda Darurat Aktif",
                    countdownText = formatCountdown(pauseRemaining),
                    headlineText = "Waktu ${activePrayer.displayName} (Dijeda 5 Menit)",
                    detailText = "Layar otomatis terkunci kembali setelah jeda selesai • Berakhir $endTimeFormatted",
                )
            }

            val remainingBlock = (activeEndMillis - nowMillis).coerceAtLeast(0L)
            return HeroCountdownUi(
                hasLocation = true,
                isBlockingActive = true,
                isInEmergencyPause = false,
                hasAnyEnabledPrayer = true,
                focusPrayer = activePrayer,
                statusBadge = "Kunci Total Aktif",
                countdownText = formatCountdown(remainingBlock),
                headlineText = "Waktu ${activePrayer.displayName}",
                detailText = "Seluruh layar terkunci hingga pukul $endTimeFormatted",
            )
        }

        if (nextWindow == null) {
            return HeroCountdownUi(
                hasLocation = true,
                isBlockingActive = false,
                isInEmergencyPause = false,
                hasAnyEnabledPrayer = false,
                focusPrayer = null,
                statusBadge = "Semua Jadwal Nonaktif",
                countdownText = "--:--",
                headlineText = "Tidak ada waktu shalat yang dikunci",
                detailText = "Aktifkan minimal satu sakelar waktu shalat di bawah untuk menjadwalkan kunci layar otomatis.",
            )
        }

        val untilNextBlock = (nextWindow.blockStartEpochMillis - nowMillis).coerceAtLeast(0L)
        val blockStartFormatted = nextWindow.blockStartTime.format(TIME_FORMATTER)
        val prayerTimeFormatted = nextWindow.correctedPrayerTime.format(TIME_FORMATTER)

        return HeroCountdownUi(
            hasLocation = true,
            isBlockingActive = false,
            isInEmergencyPause = false,
            hasAnyEnabledPrayer = true,
            focusPrayer = nextWindow.prayer,
            statusBadge = "Menuju Kunci Berikutnya",
            countdownText = formatCountdown(untilNextBlock),
            headlineText = "Kunci ${nextWindow.prayer.displayName} pukul $blockStartFormatted",
            detailText = "Azan ${nextWindow.prayer.displayName} $prayerTimeFormatted • Durasi kunci ${nextWindow.blockDurationMinutes} menit",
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
        val hasPhoneState = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED

        return SystemPermissionStatus(
            hasLocationPermission = hasLocation,
            hasOverlayPermission = hasOverlay,
            isAccessibilityEnabled = isAccessibility,
            canScheduleExactAlarms = exactAlarms,
            hasNotificationPermission = hasNotifications,
            hasPhoneStatePermission = hasPhoneState,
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

    companion object {
        const val MIN_UI_IHTIYAT_MINUTES = -15
        const val MAX_UI_IHTIYAT_MINUTES = 60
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
