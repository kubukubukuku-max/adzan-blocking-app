package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import com.example.alarm.PrayerAlarmReceiver
import com.example.alarm.PrayerAlarmScheduler
import com.example.data.repository.ActiveBlockState
import com.example.data.repository.AppSettings
import com.example.data.repository.AppSettingsRepository
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.overlay.BlockOverlayManager
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class ShalatBlockAccessibilityService : AccessibilityService() {

    private lateinit var settingsRepository: AppSettingsRepository
    private lateinit var alarmScheduler: PrayerAlarmScheduler
    private lateinit var overlayManager: BlockOverlayManager
    private val prayerCalculator: PrayerTimeCalculator = PrayerTimeCalculator()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var latestSettings: AppSettings = AppSettings()
    private var currentForegroundPackage: String? = null
    private var essentialExemptPackages: Set<String> = emptySet()
    private var imePackages: Set<String> = emptySet()

    private var blockEndWatcherJob: Job? = null
    private var emergencyPauseWatcherJob: Job? = null
    private var isReceiverRegistered: Boolean = false

    private val blockStateBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PrayerAlarmReceiver.ACTION_BLOCK_STATE_CHANGED) {
                serviceScope.launch {
                    latestSettings = settingsRepository.getSettingsSnapshot()
                    refreshSystemExemptions()
                    scheduleStateWatchers(latestSettings.activeBlockState)
                    evaluateAndEnforceBlocking()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        settingsRepository = AppSettingsRepository(applicationContext)
        alarmScheduler = PrayerAlarmScheduler(applicationContext, settingsRepository, prayerCalculator)
        overlayManager = BlockOverlayManager(applicationContext)

        refreshSystemExemptions()
        registerBlockStateReceiver()

        serviceScope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                latestSettings = settings
                scheduleStateWatchers(settings.activeBlockState)
                evaluateAndEnforceBlocking()
            }
        }

        // Pastikan alarm dan status blokir aktif langsung tersinkron saat service aktif.
        serviceScope.launch(Dispatchers.IO) {
            alarmScheduler.scheduleForSavedSettings()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }

        val eventPackage = event.packageName?.toString()?.trim()
        if (eventPackage.isNullOrEmpty()) return

        // Abaikan transisi jendela keyboard (IME) agar tidak menimpa package aplikasi aktif
        // atau memicu blokir palsu saat mengetik di kolom alasan darurat.
        if (eventPackage in imePackages) {
            return
        }

        currentForegroundPackage = eventPackage
        evaluateAndEnforceBlocking()
    }

    override fun onInterrupt() {
        overlayManager.hide()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownServiceResources()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownServiceResources()
        super.onDestroy()
    }

    private fun evaluateAndEnforceBlocking() {
        val nowMillis = System.currentTimeMillis()
        val effectiveState = resolveEffectiveBlockState(nowMillis)

        // Jika masa blokir telah selesai, bersihkan status dan tutup overlay.
        if (effectiveState == null) {
            if (latestSettings.activeBlockState.isBlockingActive &&
                latestSettings.activeBlockState.blockEndEpochMillis <= nowMillis
            ) {
                serviceScope.launch(Dispatchers.IO) {
                    settingsRepository.endActiveBlock(latestSettings.activeBlockState.activePrayer)
                }
            }
            if (overlayManager.isShowing) {
                overlayManager.hide()
            }
            return
        }

        // Jika pengguna sedang berada dalam jeda darurat 5 menit, jangan tampilkan overlay.
        if (effectiveState.isInEmergencyPauseAt(nowMillis)) {
            if (overlayManager.isShowing) {
                overlayManager.hide()
            }
            return
        }

        val foregroundPkg = currentForegroundPackage
        if (foregroundPkg == null) {
            if (overlayManager.isShowing) {
                overlayManager.hide()
            }
            return
        }

        val isAllowed = isPackageExemptFromBlocking(
            packageName = foregroundPkg,
            ownPackageName = applicationContext.packageName,
            userWhitelist = latestSettings.whitelistedPackages,
            essentialSystemPackages = essentialExemptPackages,
        )

        if (isAllowed) {
            if (overlayManager.isShowing) {
                overlayManager.hide()
            }
            return
        }

        val activePrayer = effectiveState.activePrayer ?: return
        overlayManager.show(
            prayer = activePrayer,
            blockEndEpochMillis = effectiveState.blockEndEpochMillis,
            onCloseApp = {
                overlayManager.hide()
                performGlobalAction(GLOBAL_ACTION_HOME)
            },
            onEmergencyGranted = { reason ->
                handleEmergencyAccessGranted(reason)
            },
            onBlockExpired = {
                serviceScope.launch(Dispatchers.IO) {
                    settingsRepository.endActiveBlock(activePrayer)
                }
                overlayManager.hide()
            },
        )
    }

    private fun resolveEffectiveBlockState(nowMillis: Long): ActiveBlockState? {
        val storedState = latestSettings.activeBlockState
        if (storedState.isWithinBlockWindowAt(nowMillis)) {
            return storedState
        }

        // Fallback offline real-time: bila alarm sempat tertunda oleh sistem OEM,
        // tetap cek jadwal shalat aktif berdasarkan koordinat DataStore.
        val location = latestSettings.savedLocation ?: return null
        val liveWindow = prayerCalculator.findActiveBlockWindow(
            now = ZonedDateTime.now(),
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = latestSettings.ihtiyatOffsets,
            durations = latestSettings.blockDurations,
        ) ?: return null

        val syncedState = ActiveBlockState(
            isBlockingActive = true,
            activePrayer = liveWindow.prayer,
            blockStartEpochMillis = liveWindow.blockStartEpochMillis,
            blockEndEpochMillis = liveWindow.blockEndEpochMillis,
            emergencyPauseUntilEpochMillis = storedState.emergencyPauseUntilEpochMillis,
            lastEmergencyReason = storedState.lastEmergencyReason,
        )

        serviceScope.launch(Dispatchers.IO) {
            settingsRepository.startActiveBlock(
                prayer = liveWindow.prayer,
                blockStartEpochMillis = liveWindow.blockStartEpochMillis,
                blockEndEpochMillis = liveWindow.blockEndEpochMillis,
                preserveExistingPauseIfSameWindow = true,
            )
        }
        return syncedState
    }

    private fun handleEmergencyAccessGranted(reason: String) {
        overlayManager.hide()
        serviceScope.launch(Dispatchers.IO) {
            val pauseUntilMillis = settingsRepository.activateEmergencyPause(
                reason = reason,
                durationMillis = ActiveBlockState.EMERGENCY_PAUSE_DURATION_MILLIS,
            )
            alarmScheduler.scheduleEmergencyPauseEnd(pauseUntilMillis)
        }
    }

    private fun scheduleStateWatchers(blockState: ActiveBlockState) {
        blockEndWatcherJob?.cancel()
        emergencyPauseWatcherJob?.cancel()

        val nowMillis = System.currentTimeMillis()

        val remainingBlockMillis = blockState.remainingBlockMillisAt(nowMillis)
        if (remainingBlockMillis > 0L) {
            blockEndWatcherJob = serviceScope.launch {
                delay(remainingBlockMillis + WATCHER_BUFFER_MILLIS)
                val latest = settingsRepository.getActiveBlockStateSnapshot()
                if (latest.isBlockingActive && latest.blockEndEpochMillis <= System.currentTimeMillis()) {
                    settingsRepository.endActiveBlock(latest.activePrayer)
                }
                evaluateAndEnforceBlocking()
            }
        }

        val remainingPauseMillis = blockState.remainingEmergencyPauseMillisAt(nowMillis)
        if (remainingPauseMillis > 0L) {
            emergencyPauseWatcherJob = serviceScope.launch {
                delay(remainingPauseMillis + WATCHER_BUFFER_MILLIS)
                settingsRepository.clearEmergencyPause()
                latestSettings = settingsRepository.getSettingsSnapshot()
                evaluateAndEnforceBlocking()
            }
        }
    }

    private fun refreshSystemExemptions() {
        val exempt = mutableSetOf<String>()
        exempt.add(SYSTEM_UI_PACKAGE)
        exempt.addAll(detectHomeLauncherPackages())
        exempt.addAll(detectDialerAndCallPackages())
        essentialExemptPackages = exempt.toSet()
        imePackages = detectInputMethodPackages()
    }

    private fun detectHomeLauncherPackages(): Set<String> {
        val result = mutableSetOf<String>()
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }

        val defaultHome = packageManager.resolveActivity(
            homeIntent,
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        if (!defaultHome.isNullOrBlank()) {
            result.add(defaultHome)
        }

        val allHomes = packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
        for (resolveInfo in allHomes) {
            val pkg = resolveInfo.activityInfo?.packageName
            if (!pkg.isNullOrBlank() && pkg != "android") {
                result.add(pkg)
            }
        }
        return result
    }

    private fun detectDialerAndCallPackages(): Set<String> {
        val result = mutableSetOf(
            "com.android.server.telecom",
            "com.android.incallui",
            "com.samsung.android.incallui",
        )

        val telecomManager = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        telecomManager?.defaultDialerPackage?.takeIf { it.isNotBlank() }?.let { result.add(it) }
        telecomManager?.systemDialerPackage?.takeIf { it.isNotBlank() }?.let { result.add(it) }

        val dialIntent = Intent(Intent.ACTION_DIAL)
        val dialResolveInfos = packageManager.queryIntentActivities(
            dialIntent,
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        for (info in dialResolveInfos) {
            val pkg = info.activityInfo?.packageName
            if (!pkg.isNullOrBlank()) {
                result.add(pkg)
            }
        }
        return result
    }

    private fun detectInputMethodPackages(): Set<String> {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return emptySet()
        return imm.enabledInputMethodList
            .mapNotNull { it.packageName }
            .filter { it.isNotBlank() }
            .toSet()
    }

    private fun registerBlockStateReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter(PrayerAlarmReceiver.ACTION_BLOCK_STATE_CHANGED)
        ContextCompat.registerReceiver(
            this,
            blockStateBroadcastReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        isReceiverRegistered = true
    }

    private fun teardownServiceResources() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(blockStateBroadcastReceiver)
            } catch (_: IllegalArgumentException) {
                // Receiver sudah dilepas sebelumnya.
            }
            isReceiverRegistered = false
        }
        blockEndWatcherJob?.cancel()
        emergencyPauseWatcherJob?.cancel()
        if (::overlayManager.isInitialized) {
            overlayManager.hide()
        }
        serviceScope.cancel()
    }

    companion object {
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val WATCHER_BUFFER_MILLIS = 150L

        /**
         * Aturan Whitelist (Default-Block):
         * Semua aplikasi (termasuk Browser & Settings/Pengaturan HP) diblokir KECUALI:
         * 1. Aplikasi ShalatGuard sendiri.
         * 2. Aplikasi yang berada pada daftar whitelist pilihan pengguna.
         * 3. Package sistem esensial (SystemUI, Home Launcher, Telepon/Dialer bawaan).
         */
        fun isPackageExemptFromBlocking(
            packageName: String,
            ownPackageName: String,
            userWhitelist: Set<String>,
            essentialSystemPackages: Set<String>,
        ): Boolean {
            if (packageName.isBlank()) return true
            if (packageName == ownPackageName) return true
            if (packageName in userWhitelist) return true
            if (packageName in essentialSystemPackages) return true
            return false
        }
    }
}
