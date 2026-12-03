package com.example.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.alarm.PrayerAlarmScheduler
import com.example.data.repository.ActiveBlockState
import com.example.data.repository.AppSettings
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerName
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.overlay.BlockOverlayManager
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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
 * Foreground Service untuk Mode Kunci Total (Full-Screen Lock) ShalatGuard.
 *
 * Berjalan murni dengan AlarmManager + ForegroundService + SYSTEM_ALERT_WINDOW Overlay
 * tanpa AccessibilityService sama sekali sehingga 100% aman untuk aplikasi m-banking.
 *
 * Overlay HANYA ditutup apabila salah satu dari 3 kondisi terpenuhi:
 * 1. Durasi blokir waktu shalat berakhir (atau waktu shalat dinonaktifkan pengguna).
 * 2. Pengguna menyelesaikan alur Akses Darurat (jeda 5 menit, lalu alarm otomatis mengunci lagi).
 * 3. Ada panggilan telepon masuk/aktif (ditutup sementara lalu terkunci kembali setelah telepon selesai).
 */
class ShalatLockForegroundService : Service() {

    private lateinit var settingsRepository: AppSettingsRepository
    private lateinit var alarmScheduler: PrayerAlarmScheduler
    private lateinit var overlayManager: BlockOverlayManager
    private val prayerCalculator: PrayerTimeCalculator = PrayerTimeCalculator()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var latestSettings: AppSettings = AppSettings()
    private var settingsObserverJob: Job? = null
    private var blockEndWatcherJob: Job? = null
    private var emergencyPauseWatcherJob: Job? = null
    private var overlayWatchdogJob: Job? = null
    private var legacyCallPollJob: Job? = null

    private var testLockPrayer: PrayerName? = null
    private var testLockEndEpochMillis: Long = 0L

    private var startupWakeLock: PowerManager.WakeLock? = null

    private var isScreenInteractive: Boolean = true
    private var isScreenReceiverRegistered: Boolean = false
    private var isTelephonyRegistered: Boolean = false
    private var isAudioModeListenerRegistered: Boolean = false
    private var isTelephonyCallActive: Boolean = false
    private var isAudioCallActive: Boolean = false

    private val isPhoneCallActive: Boolean
        get() = isTelephonyCallActive || isAudioCallActive

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Biarkan ForegroundService aktif & overlay tetap terpasang saat layar mati,
                    // cukup hentikan sementara tick UI & watchdog demi hemat baterai.
                    isScreenInteractive = false
                    updateOverlayPersistenceWatchdog(shouldWatch = false)
                    if (::overlayManager.isInitialized) {
                        overlayManager.pauseCountdownUiForScreenOff()
                    }
                }

                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                -> {
                    isScreenInteractive = true
                    evaluateFullScreenLock(allowStopSelf = true)
                    if (::overlayManager.isInitialized && overlayManager.hasActiveOverlayView()) {
                        overlayManager.resumeCountdownUiForScreenOn()
                    }
                }
            }
        }
    }

    private var telephonyCallbackApi31: TelephonyCallback? = null

    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private var audioModeChangedListenerApi31: AudioManager.OnModeChangedListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settingsRepository = AppSettingsRepository(applicationContext)
        alarmScheduler = PrayerAlarmScheduler(applicationContext, settingsRepository, prayerCalculator)
        // WindowManager selalu diambil dari applicationContext di dalam ForegroundService,
        // bukan dari Activity, agar overlay tetap menempel saat Home/Recent Apps digeser.
        overlayManager = BlockOverlayManager(applicationContext)
        isScreenInteractive = readCurrentScreenInteractiveState()

        ensureNotificationChannel()
        promoteToForeground(prayer = null, blockEndEpochMillis = 0L)
        registerScreenStateReceiver()
        ensurePhoneCallMonitorsRegistered()
        observeSettingsChanges()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_LOCK -> {
                clearTestLockState()
                stopLockAndSelf()
                return START_NOT_STICKY
            }

            ACTION_START_TEST_LOCK -> {
                val prayer = PrayerName.fromNameOrNull(
                    intent.getStringExtra(EXTRA_PRAYER_NAME)
                ) ?: PrayerName.ZUHUR
                val requestedEndMillis = intent.getLongExtra(EXTRA_BLOCK_END_MILLIS, 0L)
                val endMillis = if (requestedEndMillis > System.currentTimeMillis()) {
                    requestedEndMillis
                } else {
                    System.currentTimeMillis() + DEFAULT_TEST_LOCK_DURATION_MILLIS
                }
                testLockPrayer = prayer
                testLockEndEpochMillis = endMillis
                isTestLockRunning = true
                promoteToForeground(prayer, endMillis)
                evaluateFullScreenLock(allowStopSelf = false)
                return START_STICKY
            }

            else -> {
                // Pegang partial WakeLock singkat agar CPU tidak tidur sebelum overlay sempat dipasang.
                acquireStartupPartialWakeLock()
                val extraPrayer = PrayerName.fromNameOrNull(
                    intent?.getStringExtra(EXTRA_PRAYER_NAME)
                )
                val extraEndMillis = intent?.getLongExtra(EXTRA_BLOCK_END_MILLIS, 0L) ?: 0L
                promoteToForeground(extraPrayer, extraEndMillis)

                serviceScope.launch {
                    try {
                        latestSettings = settingsRepository.getSettingsSnapshot()
                        ensurePhoneCallMonitorsRegistered()
                        scheduleStateWatchers(latestSettings.activeBlockState)
                        evaluateFullScreenLock(allowStopSelf = true)
                    } finally {
                        releaseStartupPartialWakeLock()
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Jangan pernah menutup overlay saat Activity utama di-minimize atau di-swipe dari Recent Apps.
        val nowMillis = System.currentTimeMillis()
        val effectiveRealBlock = resolveEffectiveBlockState(nowMillis)
        val isRealLockActive = effectiveRealBlock != null &&
            !effectiveRealBlock.isInEmergencyPauseAt(nowMillis)
        val isTestLockActive = testLockPrayer != null && testLockEndEpochMillis > nowMillis

        if (isRealLockActive || isTestLockActive) {
            evaluateFullScreenLock(allowStopSelf = false)
            if (isRealLockActive) {
                // Pengaman tambahan apabila ROM OEM mencoba mematikan proses setelah swipe Recent Apps.
                alarmScheduler.scheduleLockWatchdogRevive(delayMillis = 1_000L)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayManager.isInitialized && !overlayManager.hasActiveOverlayView()) {
            evaluateFullScreenLock(allowStopSelf = false)
        }
    }

    override fun onDestroy() {
        teardownServiceResources()
        super.onDestroy()
    }

    private fun observeSettingsChanges() {
        settingsObserverJob?.cancel()
        settingsObserverJob = serviceScope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                latestSettings = settings
                ensurePhoneCallMonitorsRegistered()
                scheduleStateWatchers(settings.activeBlockState)
                evaluateFullScreenLock(allowStopSelf = true)
            }
        }
    }

    private fun evaluateFullScreenLock(allowStopSelf: Boolean) {
        if (!::overlayManager.isInitialized) return

        refreshInstantAudioCallState()

        val nowMillis = System.currentTimeMillis()
        val effectiveState = resolveEffectiveBlockState(nowMillis)
        val isWithinEnabledWindow = effectiveState != null
        val isInEmergencyPause = effectiveState?.isInEmergencyPauseAt(nowMillis) == true

        if (!isWithinEnabledWindow && latestSettings.activeBlockState.isBlockingActive) {
            val storedPrayer = latestSettings.activeBlockState.activePrayer
            val expired = latestSettings.activeBlockState.blockEndEpochMillis <= nowMillis
            val disabledByUser = storedPrayer != null &&
                !latestSettings.enabledPrayers.isEnabled(storedPrayer)
            if (expired || disabledByUser) {
                serviceScope.launch(Dispatchers.IO) {
                    settingsRepository.endActiveBlock(storedPrayer)
                }
            }
        }

        // Jika masa blokir asli tidak aktif (atau sedang jeda darurat 5 menit),
        // cek apakah pengguna sedang menjalankan Mode Tes Layar Kunci.
        if (!isWithinEnabledWindow || isInEmergencyPause) {
            val activeTestPrayer = testLockPrayer
            if (activeTestPrayer != null && testLockEndEpochMillis > nowMillis) {
                promoteToForeground(activeTestPrayer, testLockEndEpochMillis)
                updateLegacyCallWatcher(shouldWatch = true)
                val shouldShowTest = shouldLockOverlayBeVisible(
                    isWithinEnabledBlockWindow = true,
                    isInEmergencyPause = false,
                    isPhoneCallActive = isPhoneCallActive,
                )
                if (!shouldShowTest) {
                    updateOverlayPersistenceWatchdog(shouldWatch = false)
                    forceDismissOverlay()
                    return
                }
                updateOverlayPersistenceWatchdog(shouldWatch = isScreenInteractive)
                showTestLockIdempotent(
                    prayer = activeTestPrayer,
                    endEpochMillis = testLockEndEpochMillis,
                )
                if (!isScreenInteractive) {
                    overlayManager.pauseCountdownUiForScreenOff()
                }
                return
            }

            clearTestLockState()
            updateOverlayPersistenceWatchdog(shouldWatch = false)
            updateLegacyCallWatcher(shouldWatch = false)
            forceDismissOverlay()
            if (allowStopSelf) {
                stopLockAndSelf()
            }
            return
        }

        val activePrayer = effectiveState.activePrayer ?: return
        clearTestLockState()
        promoteToForeground(activePrayer, effectiveState.blockEndEpochMillis)
        updateLegacyCallWatcher(shouldWatch = true)

        val shouldShow = shouldLockOverlayBeVisible(
            isWithinEnabledBlockWindow = true,
            isInEmergencyPause = false,
            isPhoneCallActive = isPhoneCallActive,
        )

        if (!shouldShow) {
            // Sedang ada panggilan telepon masuk/aktif -> sembunyikan sementara, service tetap hidup
            // agar otomatis mengunci layar kembali begitu panggilan selesai.
            updateOverlayPersistenceWatchdog(shouldWatch = false)
            forceDismissOverlay()
            return
        }

        updateOverlayPersistenceWatchdog(shouldWatch = isScreenInteractive)
        showFullScreenLockIdempotent(
            activePrayer = activePrayer,
            blockEndEpochMillis = effectiveState.blockEndEpochMillis,
        )
        if (!isScreenInteractive) {
            overlayManager.pauseCountdownUiForScreenOff()
        }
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
                stopLockAndSelf()
            },
            isTestPreview = false,
            onTestDismissed = null,
            onUnexpectedDetach = {
                scheduleImmediateOverlayReattach()
            },
        )
    }

    private fun showTestLockIdempotent(
        prayer: PrayerName,
        endEpochMillis: Long,
    ) {
        overlayManager.showOverlay(
            prayer = prayer,
            blockEndEpochMillis = endEpochMillis,
            onEmergencyGranted = {
                clearTestLockState()
                evaluateFullScreenLock(allowStopSelf = true)
            },
            onBlockExpired = {
                clearTestLockState()
                evaluateFullScreenLock(allowStopSelf = true)
            },
            isTestPreview = true,
            onTestDismissed = {
                clearTestLockState()
                evaluateFullScreenLock(allowStopSelf = true)
            },
            onUnexpectedDetach = {
                scheduleImmediateOverlayReattach()
            },
        )
    }

    private fun scheduleImmediateOverlayReattach() {
        serviceScope.launch {
            delay(UNEXPECTED_DETACH_REATTACH_DELAY_MILLIS)
            evaluateFullScreenLock(allowStopSelf = false)
        }
    }

    private fun updateOverlayPersistenceWatchdog(shouldWatch: Boolean) {
        if (!shouldWatch) {
            overlayWatchdogJob?.cancel()
            overlayWatchdogJob = null
            return
        }
        if (overlayWatchdogJob?.isActive == true) {
            return
        }
        overlayWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(OVERLAY_WATCHDOG_INTERVAL_MILLIS)
                val detachedAfterGrace = !overlayManager.hasActiveOverlayView() ||
                    (!overlayManager.isRecentlyAdded() && !overlayManager.isAttachedAndShowing())
                if (detachedAfterGrace) {
                    // Overlay terlepas oleh sistem/OEM (mis. setelah geser Home/Recent Apps) -> pasang kembali.
                    evaluateFullScreenLock(allowStopSelf = false)
                }
            }
        }
    }

    private fun clearTestLockState() {
        testLockPrayer = null
        testLockEndEpochMillis = 0L
        isTestLockRunning = false
    }

    private fun forceDismissOverlay() {
        if (::overlayManager.isInitialized && (overlayManager.isShowing || overlayManager.isAttachedAndShowing())) {
            overlayManager.hideOverlay(force = true)
        }
    }

    private fun stopLockAndSelf() {
        clearTestLockState()
        updateOverlayPersistenceWatchdog(shouldWatch = false)
        updateLegacyCallWatcher(shouldWatch = false)
        if (::alarmScheduler.isInitialized) {
            alarmScheduler.cancelLockWatchdogRevive()
        }
        forceDismissOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        stopLockAndSelf()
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
                evaluateFullScreenLock(allowStopSelf = true)
            }
        }

        val remainingPauseMillis = blockState.remainingEmergencyPauseMillisAt(nowMillis)
        if (remainingPauseMillis > 0L) {
            emergencyPauseWatcherJob = serviceScope.launch {
                delay(remainingPauseMillis + WATCHER_BUFFER_MILLIS)
                settingsRepository.clearEmergencyPause()
                latestSettings = settingsRepository.getSettingsSnapshot()
                evaluateFullScreenLock(allowStopSelf = true)
            }
        }
    }

    private fun promoteToForeground(
        prayer: PrayerName?,
        blockEndEpochMillis: Long,
    ) {
        val notification = buildLockNotification(prayer, blockEndEpochMillis)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_lock_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_lock_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildLockNotification(
        prayer: PrayerName?,
        blockEndEpochMillis: Long,
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (prayer != null) {
            "ShalatGuard • Waktu ${prayer.displayName}"
        } else {
            "ShalatGuard • Mode Kunci Total"
        }

        val contentText = if (blockEndEpochMillis > System.currentTimeMillis()) {
            val endTime = Instant.ofEpochMilli(blockEndEpochMillis)
                .atZone(ZoneId.systemDefault())
                .format(TIME_FORMATTER)
            "Layar terkunci otomatis hingga pukul $endTime"
        } else {
            "Menjaga fokus ibadah selama waktu shalat berlangsung"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPendingIntent)
            .build()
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
                    evaluateFullScreenLock(allowStopSelf = true)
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
                    evaluateFullScreenLock(allowStopSelf = true)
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
            evaluateFullScreenLock(allowStopSelf = true)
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

    private fun registerScreenStateReceiver() {
        if (isScreenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            isScreenReceiverRegistered = true
        } catch (_: Exception) {
            isScreenReceiverRegistered = false
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!isScreenReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver sudah dilepas.
        } finally {
            isScreenReceiverRegistered = false
        }
    }

    private fun readCurrentScreenInteractiveState(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return powerManager.isInteractive
    }

    private fun acquireStartupPartialWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val existing = startupWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                STARTUP_WAKE_LOCK_TAG,
            ).apply {
                setReferenceCounted(false)
                startupWakeLock = this
            }
            existing.acquire(STARTUP_WAKE_LOCK_TIMEOUT_MILLIS)
        } catch (_: RuntimeException) {
            // Abaikan jika izin tidak tersedia.
        }
    }

    private fun releaseStartupPartialWakeLock() {
        try {
            if (startupWakeLock?.isHeld == true) {
                startupWakeLock?.release()
            }
        } catch (_: RuntimeException) {
            // WakeLock sudah otomatis dilepas oleh timeout.
        }
    }

    private fun teardownServiceResources() {
        clearTestLockState()
        releaseStartupPartialWakeLock()
        unregisterScreenStateReceiver()
        unregisterPhoneCallMonitors()
        overlayWatchdogJob?.cancel()
        overlayWatchdogJob = null
        settingsObserverJob?.cancel()
        blockEndWatcherJob?.cancel()
        emergencyPauseWatcherJob?.cancel()
        forceDismissOverlay()
        serviceScope.cancel()
    }

    companion object {
        @Volatile
        var isTestLockRunning: Boolean = false
            private set

        const val ACTION_START_OR_SYNC_LOCK = "com.example.action.START_OR_SYNC_LOCK"
        const val ACTION_START_TEST_LOCK = "com.example.action.START_TEST_LOCK"
        const val ACTION_STOP_LOCK = "com.example.action.STOP_LOCK"
        const val EXTRA_PRAYER_NAME = "extra_lock_prayer_name"
        const val EXTRA_BLOCK_END_MILLIS = "extra_lock_block_end_millis"

        private const val STARTUP_WAKE_LOCK_TAG = "ShalatGuard:ServiceStartupWakeLock"
        private const val STARTUP_WAKE_LOCK_TIMEOUT_MILLIS = 5_000L
        private const val NOTIFICATION_CHANNEL_ID = "shalatguard_lock_status"
        private const val NOTIFICATION_ID = 4101
        private const val WATCHER_BUFFER_MILLIS = 150L
        private const val OVERLAY_WATCHDOG_INTERVAL_MILLIS = 2_000L
        private const val UNEXPECTED_DETACH_REATTACH_DELAY_MILLIS = 150L
        private const val DEFAULT_TEST_LOCK_DURATION_MILLIS = 5 * 60 * 1000L
        private const val LEGACY_CALL_POLL_INTERVAL_MILLIS = 1_000L
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun startTestLock(
            context: Context,
            prayer: PrayerName,
            durationMillis: Long = DEFAULT_TEST_LOCK_DURATION_MILLIS,
        ) {
            val appContext = context.applicationContext
            val endMillis = System.currentTimeMillis() + durationMillis.coerceAtLeast(10_000L)
            val intent = Intent(appContext, ShalatLockForegroundService::class.java).apply {
                action = ACTION_START_TEST_LOCK
                putExtra(EXTRA_PRAYER_NAME, prayer.name)
                putExtra(EXTRA_BLOCK_END_MILLIS, endMillis)
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    // Sistem menolak startForegroundService.
                }
            }
        }

        fun startOrSyncLock(
            context: Context,
            prayer: PrayerName? = null,
            blockEndEpochMillis: Long = 0L,
        ) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, ShalatLockForegroundService::class.java).apply {
                action = ACTION_START_OR_SYNC_LOCK
                if (prayer != null) {
                    putExtra(EXTRA_PRAYER_NAME, prayer.name)
                }
                if (blockEndEpochMillis > 0L) {
                    putExtra(EXTRA_BLOCK_END_MILLIS, blockEndEpochMillis)
                }
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    // Sistem menolak startForegroundService di background; alarm berikutnya akan memicu ulang.
                }
            }
        }

        fun stopLockService(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, ShalatLockForegroundService::class.java)
            try {
                appContext.stopService(intent)
            } catch (_: Exception) {
                // Service belum berjalan atau sudah berhenti.
            }
        }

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
