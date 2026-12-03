package com.example

import android.media.AudioManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.view.WindowManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.batoulapps.adhan.Madhab
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerEnabledConfig
import com.example.data.repository.PrayerIhtiyatConfig
import com.example.data.repository.PrayerName
import com.example.domain.calculator.PrayerTimeCalculator
import com.example.overlay.BlockOverlayManager
import com.example.service.ShalatLockForegroundService
import com.example.ui.viewmodel.SystemPermissionStatus
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShalatGuardCoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val calculator = PrayerTimeCalculator()

    @Test
    fun kemenagParametersUseExactStandardAnglesAndShafiMadhab() {
        val params = calculator.createKemenagParameters(
            PrayerIhtiyatConfig(
                subuhMinutes = 2,
                zuhurMinutes = -1,
                asarMinutes = 3,
                maghribMinutes = 2,
                isyaMinutes = -2,
            )
        )

        assertEquals(20.0, params.fajrAngle, 0.0001)
        assertEquals(18.0, params.ishaAngle, 0.0001)
        assertEquals(Madhab.SHAFI, params.madhab)
        assertEquals(2, params.adjustments.fajr)
        assertEquals(-1, params.adjustments.dhuhr)
        assertEquals(3, params.adjustments.asr)
        assertEquals(2, params.adjustments.maghrib)
        assertEquals(-2, params.adjustments.isha)
    }

    @Test
    fun calculateDailyScheduleAppliesIhtiyatAndBlockWindowsAccurately() {
        val jakartaLat = -6.2088
        val jakartaLon = 106.8456
        val date = LocalDate.of(2026, 6, 15)
        val wib = ZoneId.of("Asia/Jakarta")

        val ihtiyat = PrayerIhtiyatConfig(
            subuhMinutes = 2,
            zuhurMinutes = -3,
            asarMinutes = 0,
            maghribMinutes = 4,
            isyaMinutes = -1,
        )
        val durations = PrayerDurationConfig(
            subuhMinutes = 25,
            zuhurMinutes = 20,
            asarMinutes = 15,
            maghribMinutes = 30,
            isyaMinutes = 18,
        )

        val schedule = calculator.calculateDailySchedule(
            latitude = jakartaLat,
            longitude = jakartaLon,
            date = date,
            zoneId = wib,
            ihtiyat = ihtiyat,
            durations = durations,
        )

        assertEquals(5, schedule.windows.size)
        assertEquals(
            listOf(
                PrayerName.SUBUH,
                PrayerName.ZUHUR,
                PrayerName.ASAR,
                PrayerName.MAGHRIB,
                PrayerName.ISYA,
            ),
            schedule.windows.map { it.prayer },
        )

        for (window in schedule.windows) {
            val expectedIhtiyat = ihtiyat.offsetFor(window.prayer).toLong()
            val expectedDuration = durations.durationFor(window.prayer).toLong()

            assertEquals(
                expectedIhtiyat,
                Duration.between(window.rawPrayerTime, window.correctedPrayerTime).toMinutes(),
            )
            assertEquals(
                1L,
                Duration.between(window.blockStartTime, window.correctedPrayerTime).toMinutes(),
            )
            assertEquals(
                expectedDuration,
                Duration.between(window.correctedPrayerTime, window.blockEndTime).toMinutes(),
            )
        }
    }

    @Test
    fun findActiveAndNextEnabledBlockWindowRespectsPerPrayerSwitches() {
        val jakartaLat = -6.2088
        val jakartaLon = 106.8456
        val date = LocalDate.of(2026, 6, 15)
        val wib = ZoneId.of("Asia/Jakarta")

        val schedule = calculator.calculateDailySchedule(
            latitude = jakartaLat,
            longitude = jakartaLon,
            date = date,
            zoneId = wib,
        )
        val zuhur = schedule.windowFor(PrayerName.ZUHUR)

        // Saat Zuhur aktif -> terdeteksi sebagai jendela aktif
        val activeWhenEnabled = calculator.findActiveBlockWindow(
            now = zuhur.blockStartTime.plusMinutes(2),
            latitude = jakartaLat,
            longitude = jakartaLon,
            enabledPrayers = PrayerEnabledConfig(zuhurEnabled = true),
        )
        assertNotNull(activeWhenEnabled)
        assertEquals(PrayerName.ZUHUR, activeWhenEnabled?.prayer)

        // Saat Zuhur dimatikan -> TIDAK mengembalikan blokir aktif dan langsung melompat ke Asar
        val onlyZuhurDisabled = PrayerEnabledConfig(zuhurEnabled = false)
        assertNull(
            calculator.findActiveBlockWindow(
                now = zuhur.blockStartTime.plusMinutes(2),
                latitude = jakartaLat,
                longitude = jakartaLon,
                enabledPrayers = onlyZuhurDisabled,
            )
        )
        val nextSkippingZuhur = calculator.findNextEnabledBlockWindow(
            now = zuhur.blockStartTime.minusMinutes(10),
            latitude = jakartaLat,
            longitude = jakartaLon,
            enabledPrayers = onlyZuhurDisabled,
        )
        assertNotNull(nextSkippingZuhur)
        assertEquals(PrayerName.ASAR, nextSkippingZuhur?.prayer)

        // Saat semua 5 waktu shalat dimatikan -> mengembalikan null
        val allDisabled = PrayerEnabledConfig(
            subuhEnabled = false,
            zuhurEnabled = false,
            asarEnabled = false,
            maghribEnabled = false,
            isyaEnabled = false,
        )
        assertFalse(allDisabled.hasAnyEnabled())
        assertNull(
            calculator.findNextEnabledBlockWindow(
                now = ZonedDateTime.of(2026, 6, 15, 8, 0, 0, 0, wib),
                latitude = jakartaLat,
                longitude = jakartaLon,
                enabledPrayers = allDisabled,
            )
        )

        // Rollover tengah malam menuju Subuh esok hari
        val lateNight = ZonedDateTime.of(2026, 6, 15, 23, 30, 0, 0, wib)
        val nextAfterIsya = calculator.findNextEnabledBlockWindow(
            now = lateNight,
            latitude = jakartaLat,
            longitude = jakartaLon,
            enabledPrayers = PrayerEnabledConfig(),
        )
        assertNotNull(nextAfterIsya)
        assertEquals(PrayerName.SUBUH, nextAfterIsya?.prayer)
        assertEquals(LocalDate.of(2026, 6, 16), nextAfterIsya?.correctedPrayerTime?.toLocalDate())
    }

    @Test
    fun appSettingsRepositoryPersistsLocationDurationsIhtiyatAndPrayerEnabledToggles() = runTest {
        val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val testFile = File(tempFolder.newFolder(), "test_shalat_guard.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { testFile },
            )
            val repository = AppSettingsRepository(dataStore)

            val initial = repository.getSettingsSnapshot()
            assertNull(initial.savedLocation)
            // Default semua 5 waktu shalat wajib true
            for (prayer in PrayerName.entries) {
                assertTrue(initial.enabledPrayers.isEnabled(prayer))
            }
            assertEquals(20, initial.blockDurations.subuhMinutes)
            assertEquals(0, initial.ihtiyatOffsets.subuhMinutes)

            repository.saveLocation(
                latitude = -6.9175,
                longitude = 107.6191,
                locationName = "Kota Bandung, Jawa Barat",
                updatedAtMillis = 1_750_000_000_000L,
            )
            repository.setPrayerEnabled(PrayerName.SUBUH, false)
            repository.setPrayerEnabled(PrayerName.ASAR, false)
            repository.setBlockDuration(PrayerName.MAGHRIB, 25)
            repository.setIhtiyat(PrayerName.SUBUH, 2)
            repository.setIhtiyat(PrayerName.ISYA, -2)

            val updated = repository.getSettingsSnapshot()
            val savedLocation = requireNotNull(updated.savedLocation)
            assertEquals(-6.9175, savedLocation.latitude, 0.0001)
            assertEquals(107.6191, savedLocation.longitude, 0.0001)
            assertEquals("Kota Bandung, Jawa Barat", savedLocation.locationName)
            assertFalse(updated.enabledPrayers.subuhEnabled)
            assertTrue(updated.enabledPrayers.zuhurEnabled)
            assertFalse(updated.enabledPrayers.asarEnabled)
            assertTrue(updated.enabledPrayers.maghribEnabled)
            assertTrue(updated.enabledPrayers.isyaEnabled)
            assertEquals(25, updated.blockDurations.maghribMinutes)
            assertEquals(2, updated.ihtiyatOffsets.subuhMinutes)
            assertEquals(-2, updated.ihtiyatOffsets.isyaMinutes)

            // Reset default mengaktifkan kembali semua 5 waktu shalat
            repository.resetSchedulePreferencesToDefaults()
            val reset = repository.getSettingsSnapshot()
            for (prayer in PrayerName.entries) {
                assertTrue(reset.enabledPrayers.isEnabled(prayer))
                assertEquals(20, reset.blockDurations.durationFor(prayer))
                assertEquals(0, reset.ihtiyatOffsets.offsetFor(prayer))
            }
        } finally {
            dataStoreScope.cancel()
        }
    }

    @Test
    fun activeBlockStateAndEmergencyPauseLifecycleWorksAccurately() = runTest {
        val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val testFile = File(tempFolder.newFolder(), "test_block_state.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { testFile },
            )
            val repository = AppSettingsRepository(dataStore)

            val startMillis = 1_750_000_000_000L
            val endMillis = startMillis + 21 * 60 * 1000L

            repository.startActiveBlock(
                prayer = PrayerName.ZUHUR,
                blockStartEpochMillis = startMillis,
                blockEndEpochMillis = endMillis,
            )

            val active = repository.getActiveBlockStateSnapshot()
            assertTrue(active.isBlockingActive)
            assertEquals(PrayerName.ZUHUR, active.activePrayer)
            assertTrue(active.isEffectivelyBlockedAt(startMillis + 1_000L))
            assertFalse(active.isEffectivelyBlockedAt(endMillis))

            val pauseNow = startMillis + 60_000L
            val pauseUntil = repository.activateEmergencyPause(
                reason = "Perlu menghubungi keluarga karena kondisi darurat rumah sakit sekarang",
                nowMillis = pauseNow,
            )

            val paused = repository.getActiveBlockStateSnapshot()
            assertEquals(pauseNow + 5 * 60 * 1000L, pauseUntil)
            assertTrue(paused.isInEmergencyPauseAt(pauseNow + 120_000L))
            assertFalse(paused.isEffectivelyBlockedAt(pauseNow + 120_000L))
            // Otomatis terkunci kembali setelah 5 menit jika durasi blokir belum habis
            assertTrue(paused.isEffectivelyBlockedAt(pauseUntil + 1_000L))

            // Menutup dengan expectedPrayer berbeda tidak boleh menimpa ZUHUR
            repository.endActiveBlock(expectedPrayer = PrayerName.SUBUH)
            assertTrue(repository.getActiveBlockStateSnapshot().isBlockingActive)

            repository.endActiveBlock(expectedPrayer = PrayerName.ZUHUR)
            val ended = repository.getActiveBlockStateSnapshot()
            assertFalse(ended.isBlockingActive)
            assertNull(ended.activePrayer)
        } finally {
            dataStoreScope.cancel()
        }
    }

    @Test
    fun fullScreenTotalLockOnlyUnlocksOnBlockEndEmergencyPauseOrPhoneCall() {
        // Kunci tampil selama masa blokir aktif, tidak dalam jeda darurat, dan tidak ada panggilan
        assertTrue(
            ShalatLockForegroundService.shouldLockOverlayBeVisible(
                isWithinEnabledBlockWindow = true,
                isInEmergencyPause = false,
                isPhoneCallActive = false,
            )
        )

        // Kondisi tutup 1: Masa blokir habis atau waktu shalat dinonaktifkan
        assertFalse(
            ShalatLockForegroundService.shouldLockOverlayBeVisible(
                isWithinEnabledBlockWindow = false,
                isInEmergencyPause = false,
                isPhoneCallActive = false,
            )
        )

        // Kondisi tutup 2: Jeda Akses Darurat 5 menit aktif
        assertFalse(
            ShalatLockForegroundService.shouldLockOverlayBeVisible(
                isWithinEnabledBlockWindow = true,
                isInEmergencyPause = true,
                isPhoneCallActive = false,
            )
        )

        // Kondisi tutup 3: Ada panggilan telepon masuk / aktif
        assertFalse(
            ShalatLockForegroundService.shouldLockOverlayBeVisible(
                isWithinEnabledBlockWindow = true,
                isInEmergencyPause = false,
                isPhoneCallActive = true,
            )
        )

        // Deteksi status panggilan telepon via TelephonyManager & AudioManager
        assertTrue(ShalatLockForegroundService.isCallTelephonyState(TelephonyManager.CALL_STATE_RINGING))
        assertTrue(ShalatLockForegroundService.isCallTelephonyState(TelephonyManager.CALL_STATE_OFFHOOK))
        assertFalse(ShalatLockForegroundService.isCallTelephonyState(TelephonyManager.CALL_STATE_IDLE))

        assertTrue(ShalatLockForegroundService.isCallAudioMode(AudioManager.MODE_RINGTONE))
        assertTrue(ShalatLockForegroundService.isCallAudioMode(AudioManager.MODE_IN_CALL))
        assertFalse(ShalatLockForegroundService.isCallAudioMode(AudioManager.MODE_NORMAL))

        // Indikator "Siap Memblokir" hanya bergantung pada Overlay, Exact Alarm, dan Notifikasi
        assertTrue(
            SystemPermissionStatus(
                hasOverlayPermission = true,
                canScheduleExactAlarms = true,
                hasNotificationPermission = true,
                hasLocationPermission = false,
                hasPhoneStatePermission = false,
            ).isReadyToBlock
        )
        assertFalse(
            SystemPermissionStatus(
                hasOverlayPermission = false,
                canScheduleExactAlarms = true,
                hasNotificationPermission = true,
            ).isReadyToBlock
        )
        assertFalse(
            SystemPermissionStatus(
                hasOverlayPermission = true,
                canScheduleExactAlarms = false,
                hasNotificationPermission = true,
            ).isReadyToBlock
        )
        assertFalse(
            SystemPermissionStatus(
                hasOverlayPermission = true,
                canScheduleExactAlarms = true,
                hasNotificationPermission = false,
            ).isReadyToBlock
        )
    }

    @Test
    fun overlayFormattingHelpersFormatCountdownAndCharCounter() {
        assertEquals("05:00", BlockOverlayManager.formatRemainingDuration(300_000L))
        assertEquals("01:05:00", BlockOverlayManager.formatRemainingDuration(3_900_000L))
        assertEquals("00:00", BlockOverlayManager.formatRemainingDuration(0L))
        assertEquals(
            "15 / 40 karakter (kurang 25 karakter lagi)",
            BlockOverlayManager.formatCharCounter(15),
        )
        assertEquals(
            "40 / 40 karakter terpenuhi",
            BlockOverlayManager.formatCharCounter(40),
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun fullScreenOverlayFlagsAndKeyInterceptionEnforcePersistentLock() {
        val flags = BlockOverlayManager.buildFullScreenLockFlags()

        assertTrue(flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN != 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS != 0)

        // Hemat baterai: dilarang menahan layar tetap menyala atau menyalakan layar berulang
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)

        // Dilarang keras memakai FLAG_NOT_TOUCHABLE, FLAG_NOT_FOCUSABLE, atau FLAG_NOT_TOUCH_MODAL
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)

        // Hanya KeyEvent.KEYCODE_BACK yang ditahan; tombol lain & sentuhan tetap bekerja normal
        assertTrue(BlockOverlayManager.shouldInterceptKeyCode(KeyEvent.KEYCODE_BACK))
        assertFalse(BlockOverlayManager.shouldInterceptKeyCode(KeyEvent.KEYCODE_A))
        assertFalse(BlockOverlayManager.shouldInterceptKeyCode(KeyEvent.KEYCODE_ENTER))
        assertFalse(BlockOverlayManager.shouldInterceptKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test
    fun updateCheckerComparesSemanticVersionsAndParsesGitHubReleaseAccurately() {
        assertTrue(com.example.update.UpdateChecker.isNewerVersion("v1.2.1", "1.2.0"))
        assertTrue(com.example.update.UpdateChecker.isNewerVersion("v1.10.0", "1.2.0"))
        assertTrue(com.example.update.UpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(com.example.update.UpdateChecker.isNewerVersion("v1.2.0", "1.2.0"))
        assertFalse(com.example.update.UpdateChecker.isNewerVersion("v1.1.9", "1.2.0"))

        val releaseJson = """
            {
              "tag_name": "v1.3.0",
              "name": "ShalatGuard v1.3.0",
              "body": "Peningkatan stabilitas penguncian layar.",
              "draft": false,
              "html_url": "https://github.com/kubukubukuku-max/adzan-blocking-app/releases/tag/v1.3.0",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "size": 8500000,
                  "browser_download_url": "https://github.com/kubukubukuku-max/adzan-blocking-app/releases/download/v1.3.0/app-debug.apk"
                },
                {
                  "name": "ShalatGuard-v1.3.0-release.apk",
                  "size": 7200000,
                  "browser_download_url": "https://github.com/kubukubukuku-max/adzan-blocking-app/releases/download/v1.3.0/ShalatGuard-v1.3.0-release.apk"
                }
              ]
            }
        """.trimIndent()

        val parsed = com.example.update.UpdateChecker.parseLatestReleaseJson(
            jsonBody = releaseJson,
            currentVersionName = "1.2.0",
        )
        assertNotNull(parsed)
        assertEquals("v1.3.0", parsed?.tagName)
        assertEquals("1.3.0", parsed?.normalizedVersion)
        assertEquals("ShalatGuard-v1.3.0-release.apk", parsed?.apkFileName)
        assertEquals(7200000L, parsed?.apkSizeBytes)

        // Jika sudah pada versi yang sama atau lebih baru -> mengembalikan null diam-diam
        assertNull(
            com.example.update.UpdateChecker.parseLatestReleaseJson(
                jsonBody = releaseJson,
                currentVersionName = "1.3.0",
            )
        )
        assertNull(
            com.example.update.UpdateChecker.parseLatestReleaseJson(
                jsonBody = "invalid json",
                currentVersionName = "1.2.0",
            )
        )

        assertEquals(0, com.example.update.ApkDownloader.computeProgressPercent(0L, 1000L))
        assertEquals(50, com.example.update.ApkDownloader.computeProgressPercent(500L, 1000L))
        assertEquals(100, com.example.update.ApkDownloader.computeProgressPercent(1200L, 1000L))
        assertEquals(0, com.example.update.ApkDownloader.computeProgressPercent(500L, -1L))
        assertEquals("1.0 MB", com.example.update.ApkDownloader.formatByteSize(1024L * 1024L))
    }
}
