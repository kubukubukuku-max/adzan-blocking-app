package com.example.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.example.alarm.PrayerAlarmReceiver
import com.example.alarm.PrayerAlarmScheduler
import com.example.data.repository.ActiveBlockState
import com.example.data.repository.AppSettings
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerName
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Mesin Kunci Layar Total (Full-Screen Lock) ShalatGuard.
 *
 * Prinsip anti-kedap-kedip:
 * - Begitu masa blokir shalat aktif (1 menit sebelum waktu shalat yang diaktifkan),
 *   layar overlay penuh langsung ditampilkan di atas SEMUA aplikasi dan Home Screen.
 * - Event perpindahan aplikasi / Home Screen dari AccessibilityService TIDAK PERNAH
 *   memanggil `hideOverlay()`.
 * - Overlay HANYA ditutup apabila salah satu dari 3 kondisi berikut terjadi:
 *   1. Masa blokir telah selesai (atau waktu shalat dinonaktifkan pengguna).
 *   2. Pengguna menyelesaikan alur Akses Darurat (jeda 5 menit).
 *   3. Ada panggilan telepon masuk/aktif (ditutup sementara, lalu otomatis terkunci kembali
 *      begitu panggilan berakhir jika masa blokir masih berlangsung).
 */
class ShalatBlockAccessibilityService : AccessibilityService() {

    private lateinit var settingsRepository: AppSettingsRepository
    private lateinit var alarmScheduler: PrayerAlarmScheduler
    private lateinit var overlayManager: BlockOverlayManager
    private val prayerCalculator: PrayerTimeCalculator = PrayerTimeCalculator()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var latestSettings: AppSettings = AppSettings()

    private var blockEndWatcherJob: Job? = null
    private var emergencyPauseWatcherJob: Job? = null
    private var legacyCallPollJob: Job? = null

    private var isReceiverRegistered: Boolean = false
    private var isTelephonyRegistered: Boolean = false
    private var isAudioModeListenerRegistered: Boolean = false

    private var isTelephonyCallActive: Boolean = false
    private var isAudioCallActive: Boolean = false

    private val isPhoneCallActive: Boolean
        get() = isTelephonyCallActive || isAudioCallActive

    private var telephonyCallbackApi31: TelephonyCallback? = null

    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private var audioModeChangedListenerApi31: AudioManager.OnModeChangedListener? = null

    private val blockStateBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PrayerAlarmReceiver.ACTION_BLOCK_STATE_CHANGED) {
                serviceScope.launch {
                    latestSettings = settingsRepository.getSettingsSnapshot()
                    ensurePhoneCallMonitorsRegistered()
                    scheduleStateWatchers(latestSettings.activeBlockState)
                    evaluateFullScreenLock()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        settingsRepository = AppSettingsRepository(applicationContext)
        alarmScheduler = PrayerAlarmScheduler(applicationContext, settingsRepository, prayerCalculator)
        overlayManager = BlockOverlayManager(applicationContext)

        registerBlockStateReceiver()
        ensurePhoneCallMonitorsRegistered()

        serviceScope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                latestSettings = settings
                ensurePhoneCallMonitorsRegistered()
                scheduleStateWatchers(settings.activeBlockState)
                evaluateFullScreenLock()
            }
        }

        serviceScope.launch(Dispatchers.IO) {
            alarmScheduler.scheduleForSavedSettings()
        }
    }

    /**
     * Mode Kunci Total:
     * Event aksesibilitas dari perpindahan aplikasi/Home Screen TIDAK PERNAH menutup overlay.
     * Hanya memastikan layar kunci tetap aktif apabila masa blokir sedang berlangsung dan
     * tidak ada panggilan telepon atau jeda darurat.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }
        if (!::overlayManager.isInitialized) return

        // Jika overlay sudah tampil, jangan sentuh WindowManager sama sekali (100% bebas kedap-kedip).
        if (overlayManager.isShowing) {
            return
        }

        // Jika overlay belum tampil (misalnya baru kembali dari panggilan telepon atau layar baru nyala),
        // cek apakah masa blokir shalat sedang aktif dan kunci layar segera.
        evaluateFullScreenLock()
    }

    override fun onInterrupt() {
        forceDismissOverlay()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownServiceResources()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownServiceResources()
        super.onDestroy()
    }

    /**
     * Mengevaluasi 3 kondisi tunggal Mode Kunci Total:
     * - Kunci tampil jika: dalam jendela blokir waktu shalat yang aktif
     *   DAN bukan dalam jeda darurat DAN tidak sedang ada panggilan telepon masuk/aktif.
     * - Tutup overlay hanya jika salah satu dari 3 kondisi penghentian terpenuhi.
     */
    private fun evaluateFullScreenLock() {
        if (!::overlayManager.isInitialized) return

        refreshInstantAudioCallState()

        val nowMillis = System.currentTimeMillis()
        val effectiveState = resolveEffectiveBlockState(nowMillis)
        val isWithinEnabledWindow = effectiveState != null
        val isInEmergencyPause = effectiveState?.isInEmergencyPauseAt(nowMillis) == true

        if (!isWithinEnabledWindow &&
            latestSettings.activeBlockState.isBlockingActive
        ) {
            val storedPrayer = latestSettings.activeBlockState.activePrayer
            val expired = latestSettings.activeBlockState.blockEndEpochMillis <= nowMillis
            val disabledByUser = storedPrayer != null && !latestSettings.enabledPrayers.isEnabled(storedPrayer)
            if (expired || disabledByUser) {
                serviceScope.launch(Dispatchers.IO) {
                    settingsRepository.endActiveBlock(storedPrayer)
                }
            }
        }

        // Aktifkan pemantau audio fallback (API 29-30) hanya selama masa blokir berlangsung.
        updateLegacyCallWatcher(shouldWatch = isWithinEnabledWindow && !isInEmergencyPause)

        val shouldShow = shouldLockOverlayBeVisible(
            isWithinEnabledBlockWindow = isWithinEnabledWindow,
            isInEmergencyPause = isInEmergencyPause,
            isPhoneCallActive = isPhoneCallActive,
        )

        if (!shouldShow) {
            forceDismissOverlay()
            return
        }

        val activePrayer = effectiveState?.activePrayer ?: return
        showFullScreenLockIdempotent(
            activePrayer = activePrayer,
            blockEndEpochMillis = effectiveState.blockEndEpochMillis,
        )
    }

    private fun showFullScreenLockIdempotent(
        activePrayer: PrayerName,
        blockEndEpochMillis: Long,
    ) {
        overlayManager.showOverlay(
            prayer = activePrayer,
            blockEndEpochMillis = blockEndEpochMillis,
            onEmergencyGranted = { reason ->
                handleEmergencyAccessGranted(reason)
            },
            onBlockExpired = {
                serviceScope.launch(Dispatchers.IO) {
                    settingsRepository.endActiveBlock(activePrayer)
                }
                forceDismissOverlay()
            },
            isTestPreview = false,
            onTestDismissed = null,
        )
    }

    private fun forceDismissOverlay() {
        if (::overlayManager.isInitialized && overlayManager.isShowing) {
            overlayManager.hideOverlay(force = true)
        }
    }

    private fun resolveEffectiveBlockState(nowMillis: Long): ActiveBlockState? {
        val enabledPrayers = latestSettings.enabledPrayers
        val storedState = latestSettings.activeBlockState

        if (storedState.isWithinBlockWindowAt(nowMillis)) {
            val storedPrayer = storedState.activePrayer
            if (storedPrayer != null && enabledPrayers.isEnabled(storedPrayer)) {
                return storedState
            }
        }

        val location = latestSettings.savedLocation ?: return null
        val liveWindow = prayerCalculator.findActiveBlockWindow(
            now = ZonedDateTime.now(),
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = latestSettings.ihtiyatOffsets,
            durations = latestSettings.blockDurations,
            enabledPrayers = enabledPrayers,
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
        forceDismissOverlay()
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
                evaluateFullScreenLock()
            }
        }

        val remainingPauseMillis = blockState.remainingEmergencyPauseMillisAt(nowMillis)
        if (remainingPauseMillis > 0L) {
            emergencyPauseWatcherJob = serviceScope.launch {
                delay(remainingPauseMillis + WATCHER_BUFFER_MILLIS)
                settingsRepository.clearEmergencyPause()
                latestSettings = settingsRepository.getSettingsSnapshot()
                evaluateFullScreenLock()
            }
        }
    }

    private fun ensurePhoneCallMonitorsRegistered() {
        registerAudioModeMonitorIfNeeded()
        registerTelephonyCallMonitorIfPermitted()
    }

    private fun registerAudioModeMonitorIfNeeded() {
        refreshInstantAudioCallState()
        if (isAudioModeListenerRegistered) return

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                val callActiveNow = isCallAudioMode(mode)
                if (callActiveNow != isAudioCallActive) {
                    isAudioCallActive = callActiveNow
                    evaluateFullScreenLock()
                }
            }
            try {
                audioManager.addOnModeChangedListener(mainExecutor, listener)
                audioModeChangedListenerApi31 = listener
                isAudioModeListenerRegistered = true
            } catch (_: Exception) {
                isAudioModeListenerRegistered = false
            }
        }
    }

    private fun refreshInstantAudioCallState() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        isAudioCallActive = isCallAudioMode(audioManager.mode)
    }

    private fun updateLegacyCallWatcher(shouldWatch: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return
        }
        if (!shouldWatch) {
            legacyCallPollJob?.cancel()
            legacyCallPollJob = null
            return
        }
        if (legacyCallPollJob?.isActive == true) {
            return
        }
        legacyCallPollJob = serviceScope.launch {
            while (isActive) {
                delay(LEGACY_CALL_POLL_INTERVAL_MILLIS)
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val audioCallNow = audioManager != null && isCallAudioMode(audioManager.mode)
                if (audioCallNow != isAudioCallActive) {
                    isAudioCallActive = audioCallNow
                    evaluateFullScreenLock()
                }
            }
        }
    }

    private fun registerTelephonyCallMonitorIfPermitted() {
        if (isTelephonyRegistered) return

        val hasPhoneStatePermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneStatePermission) return

        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                registerTelephonyCallbackApi31(telephonyManager)
            } else {
                registerLegacyPhoneStateListener(telephonyManager)
            }
            isTelephonyRegistered = true
        } catch (_: SecurityException) {
            isTelephonyRegistered = false
        } catch (_: IllegalStateException) {
            isTelephonyRegistered = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbackApi31(telephonyManager: TelephonyManager) {
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                handleTelephonyCallStateChanged(state)
            }
        }
        telephonyManager.registerTelephonyCallback(mainExecutor, callback)
        telephonyCallbackApi31 = callback
    }

    @Suppress("DEPRECATION")
    private fun registerLegacyPhoneStateListener(telephonyManager: TelephonyManager) {
        val listener = object : PhoneStateListener() {
            @Deprecated("Deprecated in API 31")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                handleTelephonyCallStateChanged(state)
            }
        }
        telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        legacyPhoneStateListener = listener
        handleTelephonyCallStateChanged(telephonyManager.callState)
    }

    private fun handleTelephonyCallStateChanged(callState: Int) {
        val callActiveNow = isCallTelephonyState(callState)
        if (callActiveNow != isTelephonyCallActive) {
            isTelephonyCallActive = callActiveNow
            evaluateFullScreenLock()
        }
    }

    private fun unregisterPhoneCallMonitors() {
        legacyCallPollJob?.cancel()
        legacyCallPollJob = null

        if (isAudioModeListenerRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioModeChangedListenerApi31?.let { listener ->
                try {
                    audioManager?.removeOnModeChangedListener(listener)
                } catch (_: Exception) {
                    // Abaikan jika sudah dilepas.
                }
            }
            audioModeChangedListenerApi31 = null
            isAudioModeListenerRegistered = false
        }

        if (isTelephonyRegistered) {
            val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    telephonyCallbackApi31?.let { callback ->
                        telephonyManager?.unregisterTelephonyCallback(callback)
                    }
                    telephonyCallbackApi31 = null
                } else {
                    @Suppress("DEPRECATION")
                    legacyPhoneStateListener?.let { listener ->
                        telephonyManager?.listen(listener, PhoneStateListener.LISTEN_NONE)
                    }
                    legacyPhoneStateListener = null
                }
            } catch (_: Exception) {
                // Abaikan jika sudah dilepas.
            }
            isTelephonyRegistered = false
        }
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
        unregisterPhoneCallMonitors()
        blockEndWatcherJob?.cancel()
        emergencyPauseWatcherJob?.cancel()
        forceDismissOverlay()
        serviceScope.cancel()
    }

    companion object {
        private const val WATCHER_BUFFER_MILLIS = 150L
        private const val LEGACY_CALL_POLL_INTERVAL_MILLIS = 1_000L

        /**
         * Aturan tunggal Mode Kunci Total:
         * Overlay penuh tampil HANYA saat berada dalam masa blokir waktu shalat yang aktif,
         * tidak sedang dalam jeda Akses Darurat, dan tidak sedang ada panggilan telepon masuk/aktif.
         */
        fun shouldLockOverlayBeVisible(
            isWithinEnabledBlockWindow: Boolean,
            isInEmergencyPause: Boolean,
            isPhoneCallActive: Boolean,
        ): Boolean = isWithinEnabledBlockWindow && !isInEmergencyPause && !isPhoneCallActive

        fun isCallAudioMode(mode: Int): Boolean =
            mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL

        fun isCallTelephonyState(callState: Int): Boolean =
            callState == TelephonyManager.CALL_STATE_RINGING ||
                callState == TelephonyManager.CALL_STATE_OFFHOOK
    }
}
