package com.example.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.MainActivity
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerName
import com.example.domain.calculator.PrayerBlockWindow
import com.example.domain.calculator.PrayerTimeCalculator
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

sealed interface AlarmScheduleResult {
    data class Scheduled(
        val scheduledDate: LocalDate,
        val scheduledAlarmCount: Int,
        val activeWindow: PrayerBlockWindow?,
        val usedExactAlarms: Boolean,
    ) : AlarmScheduleResult

    data object NoLocationSaved : AlarmScheduleResult
}

class PrayerAlarmScheduler(
    context: Context,
    private val settingsRepository: AppSettingsRepository = AppSettingsRepository(context),
    private val calculator: PrayerTimeCalculator = PrayerTimeCalculator(),
) {
    private val appContext: Context = context.applicationContext
    private val alarmManager: AlarmManager =
        appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun canScheduleExactAlarms(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

    /**
     * Menjadwalkan 2 alarm presisi (MULAI BLOKIR & SELESAI BLOKIR) HANYA untuk waktu shalat
     * yang berstatus `isEnabled == true` di [AppSettingsRepository].
     *
     * Sekaligus menyinkronkan status blokir aktif saat ini dan memasang alarm pergantian hari
     * (00:01) agar jadwal hari berikutnya otomatis diperbarui setiap hari.
     */
    suspend fun scheduleForSavedSettings(
        now: ZonedDateTime = ZonedDateTime.now(),
    ): AlarmScheduleResult {
        val settings = settingsRepository.getSettingsSnapshot()
        val location = settings.savedLocation
        if (location == null) {
            cancelAllAlarms()
            settingsRepository.endActiveBlock()
            return AlarmScheduleResult.NoLocationSaved
        }

        val enabledPrayers = settings.enabledPrayers
        val nowMillis = now.toInstant().toEpochMilli()
        val activeWindow = calculator.findActiveBlockWindow(
            now = now,
            latitude = location.latitude,
            longitude = location.longitude,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
            enabledPrayers = enabledPrayers,
        )

        if (activeWindow != null) {
            settingsRepository.startActiveBlock(
                prayer = activeWindow.prayer,
                blockStartEpochMillis = activeWindow.blockStartEpochMillis,
                blockEndEpochMillis = activeWindow.blockEndEpochMillis,
                preserveExistingPauseIfSameWindow = true,
            )
        } else if (settings.activeBlockState.isBlockingActive) {
            settingsRepository.endActiveBlock()
        }

        cancelPrayerAlarmsOnly()

        val exactAllowed = canScheduleExactAlarms()
        if (!enabledPrayers.hasAnyEnabled()) {
            cancelEmergencyPauseEndAlarm()
            scheduleNextDayRollover(now, exactAllowed)
            return AlarmScheduleResult.Scheduled(
                scheduledDate = now.toLocalDate(),
                scheduledAlarmCount = 0,
                activeWindow = null,
                usedExactAlarms = exactAllowed,
            )
        }

        val todaySchedule = calculator.calculateDailySchedule(
            latitude = location.latitude,
            longitude = location.longitude,
            date = now.toLocalDate(),
            zoneId = now.zone,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
        )

        val enabledTodayWindows = todaySchedule.windows.filter {
            enabledPrayers.isEnabled(it.prayer)
        }
        val hasRemainingEnabledToday = enabledTodayWindows.any {
            it.blockEndEpochMillis > nowMillis
        }

        val targetSchedule = if (hasRemainingEnabledToday) {
            todaySchedule
        } else {
            calculator.calculateDailySchedule(
                latitude = location.latitude,
                longitude = location.longitude,
                date = now.toLocalDate().plusDays(1),
                zoneId = now.zone,
                ihtiyat = settings.ihtiyatOffsets,
                durations = settings.blockDurations,
            )
        }

        val targetEnabledWindows = targetSchedule.windows.filter {
            enabledPrayers.isEnabled(it.prayer)
        }

        var scheduledCount = 0
        for (window in targetEnabledWindows) {
            if (window.blockStartEpochMillis > nowMillis) {
                val startIntent = buildPrayerAlarmPendingIntent(
                    action = PrayerAlarmReceiver.ACTION_BLOCK_START,
                    requestCode = startRequestCodeFor(window.prayer),
                    window = window,
                )
                scheduleAlarmClockInternal(window.blockStartEpochMillis, startIntent, exactAllowed)
                scheduledCount++
            }

            if (window.blockEndEpochMillis > nowMillis) {
                val endIntent = buildPrayerAlarmPendingIntent(
                    action = PrayerAlarmReceiver.ACTION_BLOCK_END,
                    requestCode = endRequestCodeFor(window.prayer),
                    window = window,
                )
                scheduleAlarmClockInternal(window.blockEndEpochMillis, endIntent, exactAllowed)
                scheduledCount++
            }
        }

        // Jika masa blokir aktif berasal dari Isya kemarin yang melewati tengah malam,
        // pastikan alarm SELESAI BLOKIR tetap terpasang dan menembus Doze Mode.
        if (activeWindow != null &&
            activeWindow.blockEndEpochMillis > nowMillis &&
            targetEnabledWindows.none {
                it.prayer == activeWindow.prayer &&
                    it.blockEndEpochMillis == activeWindow.blockEndEpochMillis
            }
        ) {
            val activeEndIntent = buildPrayerAlarmPendingIntent(
                action = PrayerAlarmReceiver.ACTION_BLOCK_END,
                requestCode = endRequestCodeFor(activeWindow.prayer),
                window = activeWindow,
            )
            scheduleAlarmClockInternal(activeWindow.blockEndEpochMillis, activeEndIntent, exactAllowed)
            scheduledCount++
        }

        scheduleNextDayRollover(now, exactAllowed)

        val pauseUntil = settings.activeBlockState.emergencyPauseUntilEpochMillis
        if (activeWindow != null && pauseUntil > nowMillis) {
            scheduleEmergencyPauseEnd(pauseUntil)
        }

        return AlarmScheduleResult.Scheduled(
            scheduledDate = targetSchedule.date,
            scheduledAlarmCount = scheduledCount,
            activeWindow = activeWindow,
            usedExactAlarms = exactAllowed,
        )
    }

    fun scheduleEmergencyPauseEnd(pauseUntilEpochMillis: Long) {
        val pendingIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_EMERGENCY_PAUSE_END,
            requestCode = REQUEST_CODE_EMERGENCY_PAUSE_END,
        )
        scheduleAlarmClockInternal(
            triggerAtMillis = pauseUntilEpochMillis,
            pendingIntent = pendingIntent,
            exactAllowed = canScheduleExactAlarms(),
        )
    }

    fun cancelEmergencyPauseEndAlarm() {
        val pendingIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_EMERGENCY_PAUSE_END,
            requestCode = REQUEST_CODE_EMERGENCY_PAUSE_END,
        )
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    fun scheduleLockWatchdogRevive(delayMillis: Long = 1_000L) {
        val triggerAtMillis = System.currentTimeMillis() + delayMillis.coerceAtLeast(500L)
        val pendingIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_ENSURE_LOCK_ALIVE,
            requestCode = REQUEST_CODE_LOCK_WATCHDOG_REVIVE,
        )
        scheduleAlarmInternal(
            triggerAtMillis = triggerAtMillis,
            pendingIntent = pendingIntent,
            exactAllowed = canScheduleExactAlarms(),
        )
    }

    fun cancelLockWatchdogRevive() {
        val pendingIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_ENSURE_LOCK_ALIVE,
            requestCode = REQUEST_CODE_LOCK_WATCHDOG_REVIVE,
        )
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    fun cancelAllAlarms() {
        cancelPrayerAlarmsOnly()
        cancelEmergencyPauseEndAlarm()
        cancelLockWatchdogRevive()

        val rolloverIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_RESCHEDULE_DAILY,
            requestCode = REQUEST_CODE_MIDNIGHT_RESCHEDULE,
        )
        alarmManager.cancel(rolloverIntent)
        rolloverIntent.cancel()
    }

    private fun scheduleNextDayRollover(now: ZonedDateTime, exactAllowed: Boolean) {
        val nextMidnight = ZonedDateTime.of(
            now.toLocalDate().plusDays(1),
            LocalTime.of(0, 1, 0),
            now.zone,
        )
        val pendingIntent = buildSimpleActionPendingIntent(
            action = PrayerAlarmReceiver.ACTION_RESCHEDULE_DAILY,
            requestCode = REQUEST_CODE_MIDNIGHT_RESCHEDULE,
        )
        scheduleAlarmInternal(
            triggerAtMillis = nextMidnight.toInstant().toEpochMilli(),
            pendingIntent = pendingIntent,
            exactAllowed = exactAllowed,
        )
    }

    private fun cancelPrayerAlarmsOnly() {
        for (prayer in PrayerName.entries) {
            val startPendingIntent = buildEmptyPrayerPendingIntent(
                action = PrayerAlarmReceiver.ACTION_BLOCK_START,
                requestCode = startRequestCodeFor(prayer),
            )
            alarmManager.cancel(startPendingIntent)
            startPendingIntent.cancel()

            val endPendingIntent = buildEmptyPrayerPendingIntent(
                action = PrayerAlarmReceiver.ACTION_BLOCK_END,
                requestCode = endRequestCodeFor(prayer),
            )
            alarmManager.cancel(endPendingIntent)
            endPendingIntent.cancel()
        }
    }

    /**
     * Menggunakan [AlarmManager.setAlarmClock] untuk pemicu prioritas tertinggi yang dijamin
     * menembus Doze Mode & penghemat baterai agresif di HP maupun tablet.
     */
    private fun scheduleAlarmClockInternal(
        triggerAtMillis: Long,
        pendingIntent: PendingIntent,
        exactAllowed: Boolean,
    ) {
        if (exactAllowed) {
            try {
                val alarmClockInfo = AlarmManager.AlarmClockInfo(
                    triggerAtMillis,
                    buildShowAppPendingIntent(),
                )
                alarmManager.setAlarmClock(alarmClockInfo, pendingIntent)
                return
            } catch (_: SecurityException) {
                // Fallback jika izin exact alarm dicabut saat runtime.
            }
        }
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMillis,
            pendingIntent,
        )
    }

    private fun scheduleAlarmInternal(
        triggerAtMillis: Long,
        pendingIntent: PendingIntent,
        exactAllowed: Boolean,
    ) {
        if (exactAllowed) {
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent,
                )
                return
            } catch (_: SecurityException) {
                // Fallback ke alarm inexact bila izin exact alarm dicabut saat runtime.
            }
        }
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMillis,
            pendingIntent,
        )
    }

    private fun buildShowAppPendingIntent(): PendingIntent {
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_ALARM_CLOCK_SHOW,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildPrayerAlarmPendingIntent(
        action: String,
        requestCode: Int,
        window: PrayerBlockWindow,
    ): PendingIntent {
        val intent = Intent(appContext, PrayerAlarmReceiver::class.java).apply {
            this.action = action
            putExtra(PrayerAlarmReceiver.EXTRA_PRAYER_NAME, window.prayer.name)
            putExtra(PrayerAlarmReceiver.EXTRA_BLOCK_START_MILLIS, window.blockStartEpochMillis)
            putExtra(PrayerAlarmReceiver.EXTRA_BLOCK_END_MILLIS, window.blockEndEpochMillis)
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildEmptyPrayerPendingIntent(
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(appContext, PrayerAlarmReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildSimpleActionPendingIntent(
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(appContext, PrayerAlarmReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun startRequestCodeFor(prayer: PrayerName): Int =
        REQUEST_CODE_START_BASE + prayer.ordinal

    private fun endRequestCodeFor(prayer: PrayerName): Int =
        REQUEST_CODE_END_BASE + prayer.ordinal

    companion object {
        private const val REQUEST_CODE_START_BASE = 1000
        private const val REQUEST_CODE_END_BASE = 2000
        private const val REQUEST_CODE_MIDNIGHT_RESCHEDULE = 3001
        private const val REQUEST_CODE_EMERGENCY_PAUSE_END = 3002
        private const val REQUEST_CODE_LOCK_WATCHDOG_REVIVE = 3003
        private const val REQUEST_CODE_ALARM_CLOCK_SHOW = 3004
    }
}
