package com.example.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerName
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.service.ShalatLockForegroundService
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PrayerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val wakeLock = acquireBriefPartialWakeLock(appContext)
        val pendingResult = goAsync()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val repository = AppSettingsRepository(appContext)
                val scheduler = PrayerAlarmScheduler(appContext, repository)

                when (action) {
                    ACTION_BLOCK_START -> {
                        val prayer = PrayerName.fromNameOrNull(
                            intent.getStringExtra(EXTRA_PRAYER_NAME)
                        )
                        val startMillis = intent.getLongExtra(EXTRA_BLOCK_START_MILLIS, 0L)
                        val endMillis = intent.getLongExtra(EXTRA_BLOCK_END_MILLIS, 0L)

                        val settings = repository.getSettingsSnapshot()
                        if (prayer != null &&
                            settings.enabledPrayers.isEnabled(prayer) &&
                            endMillis > startMillis &&
                            endMillis > System.currentTimeMillis()
                        ) {
                            repository.startActiveBlock(
                                prayer = prayer,
                                blockStartEpochMillis = startMillis,
                                blockEndEpochMillis = endMillis,
                                preserveExistingPauseIfSameWindow = false,
                            )
                            ShalatLockForegroundService.startOrSyncLock(
                                context = appContext,
                                prayer = prayer,
                                blockEndEpochMillis = endMillis,
                            )
                        } else {
                            scheduler.scheduleForSavedSettings()
                            syncLockServiceWithCurrentState(appContext, repository)
                        }
                    }

                    ACTION_BLOCK_END -> {
                        val prayer = PrayerName.fromNameOrNull(
                            intent.getStringExtra(EXTRA_PRAYER_NAME)
                        )
                        repository.endActiveBlock(expectedPrayer = prayer)
                        scheduler.cancelEmergencyPauseEndAlarm()
                        syncLockServiceWithCurrentState(appContext, repository)

                        // Setelah Isya selesai, langsung jadwalkan seluruh waktu shalat esok hari.
                        if (prayer == PrayerName.ISYA) {
                            scheduler.scheduleForSavedSettings(
                                now = ZonedDateTime.now().plusSeconds(2)
                            )
                        }
                    }

                    ACTION_EMERGENCY_PAUSE_END -> {
                        repository.clearEmergencyPause()
                        val state = repository.getActiveBlockStateSnapshot()
                        if (state.isBlockingActive &&
                            state.blockEndEpochMillis <= System.currentTimeMillis()
                        ) {
                            repository.endActiveBlock(expectedPrayer = state.activePrayer)
                        }
                        syncLockServiceWithCurrentState(appContext, repository)
                    }

                    ACTION_RESCHEDULE_DAILY -> {
                        scheduler.scheduleForSavedSettings()
                        syncLockServiceWithCurrentState(appContext, repository)
                    }

                    ACTION_ENSURE_LOCK_ALIVE -> {
                        syncLockServiceWithCurrentState(appContext, repository)
                    }
                }
            } finally {
                releaseWakeLockSafely(wakeLock)
                pendingResult.finish()
            }
        }
    }

    private fun acquireBriefPartialWakeLock(appContext: Context): PowerManager.WakeLock? {
        return try {
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return null
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG,
            ).apply {
                setReferenceCounted(false)
                acquire(ALARM_WAKE_LOCK_TIMEOUT_MILLIS)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (_: RuntimeException) {
            // WakeLock sudah otomatis dilepas oleh timeout.
        }
    }

    companion object {
        private const val WAKE_LOCK_TAG = "ShalatGuard:PrayerAlarmWakeLock"
        private const val ALARM_WAKE_LOCK_TIMEOUT_MILLIS = 10_000L

        const val ACTION_BLOCK_START = "com.example.action.PRAYER_BLOCK_START"
        const val ACTION_BLOCK_END = "com.example.action.PRAYER_BLOCK_END"
        const val ACTION_EMERGENCY_PAUSE_END = "com.example.action.EMERGENCY_PAUSE_END"
        const val ACTION_RESCHEDULE_DAILY = "com.example.action.RESCHEDULE_DAILY_PRAYERS"
        const val ACTION_ENSURE_LOCK_ALIVE = "com.example.action.ENSURE_LOCK_ALIVE"
        const val ACTION_BLOCK_STATE_CHANGED = "com.example.action.BLOCK_STATE_CHANGED"

        const val EXTRA_PRAYER_NAME = "extra_prayer_name"
        const val EXTRA_BLOCK_START_MILLIS = "extra_block_start_millis"
        const val EXTRA_BLOCK_END_MILLIS = "extra_block_end_millis"

        /**
         * Menyinkronkan [ShalatLockForegroundService] secara langsung dengan status blokir saat ini:
         * - Jika sedang dalam jendela blokir waktu shalat yang aktif & tidak dalam jeda darurat:
         *   langsung aktifkan ForegroundService + layar kunci penuh.
         * - Jika tidak: hentikan ForegroundService & pastikan layar kunci tertutup.
         */
        suspend fun syncLockServiceWithCurrentState(
            context: Context,
            repository: AppSettingsRepository = AppSettingsRepository(context),
            calculator: PrayerTimeCalculator = PrayerTimeCalculator(),
        ) {
            val appContext = context.applicationContext
            val settings = repository.getSettingsSnapshot()
            val nowMillis = System.currentTimeMillis()
            val stored = settings.activeBlockState

            val storedValid = stored.isWithinBlockWindowAt(nowMillis) &&
                stored.activePrayer != null &&
                settings.enabledPrayers.isEnabled(stored.activePrayer)

            if (storedValid) {
                if (stored.isInEmergencyPauseAt(nowMillis)) {
                    ShalatLockForegroundService.stopLockService(appContext)
                } else {
                    ShalatLockForegroundService.startOrSyncLock(
                        context = appContext,
                        prayer = stored.activePrayer,
                        blockEndEpochMillis = stored.blockEndEpochMillis,
                    )
                }
                return
            }

            val location = settings.savedLocation
            if (location != null) {
                val liveWindow = calculator.findActiveBlockWindow(
                    now = ZonedDateTime.now(),
                    latitude = location.latitude,
                    longitude = location.longitude,
                    ihtiyat = settings.ihtiyatOffsets,
                    durations = settings.blockDurations,
                    enabledPrayers = settings.enabledPrayers,
                )
                if (liveWindow != null) {
                    repository.startActiveBlock(
                        prayer = liveWindow.prayer,
                        blockStartEpochMillis = liveWindow.blockStartEpochMillis,
                        blockEndEpochMillis = liveWindow.blockEndEpochMillis,
                        preserveExistingPauseIfSameWindow = true,
                    )
                    val refreshed = repository.getActiveBlockStateSnapshot()
                    if (!refreshed.isInEmergencyPauseAt(nowMillis)) {
                        ShalatLockForegroundService.startOrSyncLock(
                            context = appContext,
                            prayer = liveWindow.prayer,
                            blockEndEpochMillis = liveWindow.blockEndEpochMillis,
                        )
                    } else {
                        ShalatLockForegroundService.stopLockService(appContext)
                    }
                    return
                }
            }

            if (stored.isBlockingActive) {
                repository.endActiveBlock()
            }
            if (!ShalatLockForegroundService.isTestLockRunning) {
                ShalatLockForegroundService.stopLockService(appContext)
            }
        }
    }
}
