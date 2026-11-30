package com.example.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerName
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PrayerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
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
                            notifyBlockStateChanged(appContext)
                        } else {
                            scheduler.scheduleForSavedSettings()
                            notifyBlockStateChanged(appContext)
                        }
                    }

                    ACTION_BLOCK_END -> {
                        val prayer = PrayerName.fromNameOrNull(
                            intent.getStringExtra(EXTRA_PRAYER_NAME)
                        )
                        repository.endActiveBlock(expectedPrayer = prayer)
                        scheduler.cancelEmergencyPauseEndAlarm()
                        notifyBlockStateChanged(appContext)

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
                        notifyBlockStateChanged(appContext)
                    }

                    ACTION_RESCHEDULE_DAILY -> {
                        scheduler.scheduleForSavedSettings()
                        notifyBlockStateChanged(appContext)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_BLOCK_START = "com.example.action.PRAYER_BLOCK_START"
        const val ACTION_BLOCK_END = "com.example.action.PRAYER_BLOCK_END"
        const val ACTION_EMERGENCY_PAUSE_END = "com.example.action.EMERGENCY_PAUSE_END"
        const val ACTION_RESCHEDULE_DAILY = "com.example.action.RESCHEDULE_DAILY_PRAYERS"
        const val ACTION_BLOCK_STATE_CHANGED = "com.example.action.BLOCK_STATE_CHANGED"

        const val EXTRA_PRAYER_NAME = "extra_prayer_name"
        const val EXTRA_BLOCK_START_MILLIS = "extra_block_start_millis"
        const val EXTRA_BLOCK_END_MILLIS = "extra_block_end_millis"

        fun notifyBlockStateChanged(context: Context) {
            val appContext = context.applicationContext
            val updateIntent = Intent(ACTION_BLOCK_STATE_CHANGED).apply {
                setPackage(appContext.packageName)
            }
            appContext.sendBroadcast(updateIntent)
        }
    }
}
