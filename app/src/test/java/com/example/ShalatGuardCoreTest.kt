package com.example

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.batoulapps.adhan.Madhab
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerIhtiyatConfig
import com.example.data.repository.PrayerName
import com.example.domain.calculator.PrayerTimeCalculator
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
    fun findActiveAndNextBlockWindowHandlesBoundariesAndMidnightRollover() {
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

        assertNull(
            calculator.findActiveBlockWindow(
                now = zuhur.blockStartTime.minusSeconds(1),
                latitude = jakartaLat,
                longitude = jakartaLon,
            )
        )

        val activeAtStart = calculator.findActiveBlockWindow(
            now = zuhur.blockStartTime,
            latitude = jakartaLat,
            longitude = jakartaLon,
        )
        assertNotNull(activeAtStart)
        assertEquals(PrayerName.ZUHUR, activeAtStart?.prayer)

        assertNull(
            calculator.findActiveBlockWindow(
                now = zuhur.blockEndTime,
                latitude = jakartaLat,
                longitude = jakartaLon,
            )
        )

        val lateNight = ZonedDateTime.of(2026, 6, 15, 23, 30, 0, 0, wib)
        val nextAfterIsya = calculator.findNextBlockWindow(
            now = lateNight,
            latitude = jakartaLat,
            longitude = jakartaLon,
        )
        assertEquals(PrayerName.SUBUH, nextAfterIsya.prayer)
        assertEquals(LocalDate.of(2026, 6, 16), nextAfterIsya.correctedPrayerTime.toLocalDate())
    }

    @Test
    fun appSettingsRepositoryPersistsLocationDurationsIhtiyatAndWhitelist() = runTest {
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
            assertEquals(20, initial.blockDurations.subuhMinutes)
            assertEquals(20, initial.blockDurations.zuhurMinutes)
            assertEquals(20, initial.blockDurations.asarMinutes)
            assertEquals(20, initial.blockDurations.maghribMinutes)
            assertEquals(20, initial.blockDurations.isyaMinutes)
            assertEquals(0, initial.ihtiyatOffsets.subuhMinutes)
            assertEquals(0, initial.ihtiyatOffsets.zuhurMinutes)
            assertEquals(0, initial.ihtiyatOffsets.asarMinutes)
            assertEquals(0, initial.ihtiyatOffsets.maghribMinutes)
            assertEquals(0, initial.ihtiyatOffsets.isyaMinutes)
            assertTrue(initial.whitelistedPackages.isEmpty())

            repository.saveLocation(
                latitude = -6.9175,
                longitude = 107.6191,
                locationName = "Kota Bandung, Jawa Barat",
                updatedAtMillis = 1_750_000_000_000L,
            )
            repository.setBlockDuration(PrayerName.MAGHRIB, 25)
            repository.setIhtiyat(PrayerName.SUBUH, 2)
            repository.setIhtiyat(PrayerName.ISYA, -2)
            repository.addWhitelistedPackage("com.whatsapp")
            repository.addWhitelistedPackage("com.android.dialer")
            repository.toggleWhitelistedPackage("com.android.dialer")

            val updated = repository.getSettingsSnapshot()
            val savedLocation = requireNotNull(updated.savedLocation)
            assertEquals(-6.9175, savedLocation.latitude, 0.0001)
            assertEquals(107.6191, savedLocation.longitude, 0.0001)
            assertEquals("Kota Bandung, Jawa Barat", savedLocation.locationName)
            assertEquals(25, updated.blockDurations.maghribMinutes)
            assertEquals(20, updated.blockDurations.zuhurMinutes)
            assertEquals(2, updated.ihtiyatOffsets.subuhMinutes)
            assertEquals(-2, updated.ihtiyatOffsets.isyaMinutes)
            assertTrue("com.whatsapp" in updated.whitelistedPackages)
            assertFalse("com.android.dialer" in updated.whitelistedPackages)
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
    fun whitelistModeBlocksBrowserAndSettingsWhileExemptingEssentialPackages() {
        val ownPkg = "com.aistudio.shalatguard.k9m4vx"
        val userWhitelist = setOf("com.whatsapp")
        val essentialSystem = setOf(
            com.example.service.ShalatBlockAccessibilityService.SYSTEM_UI_PACKAGE,
            "com.google.android.apps.nexuslauncher",
            "com.google.android.dialer",
        )

        assertTrue(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = ownPkg,
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
        assertTrue(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.whatsapp",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
        assertTrue(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.android.systemui",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
        assertTrue(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.google.android.dialer",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )

        // Browser dan Settings WAJIB diblokir kecuali ditambahkan user ke whitelist
        assertFalse(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.android.chrome",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
        assertFalse(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.android.settings",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
        assertFalse(
            com.example.service.ShalatBlockAccessibilityService.isPackageExemptFromBlocking(
                packageName = "com.instagram.android",
                ownPackageName = ownPkg,
                userWhitelist = userWhitelist,
                essentialSystemPackages = essentialSystem,
            )
        )
    }

    @Test
    fun overlayFormattingHelpersFormatCountdownAndCharCounter() {
        assertEquals("05:00", com.example.overlay.BlockOverlayManager.formatRemainingDuration(300_000L))
        assertEquals("01:05:00", com.example.overlay.BlockOverlayManager.formatRemainingDuration(3_900_000L))
        assertEquals("00:00", com.example.overlay.BlockOverlayManager.formatRemainingDuration(0L))
        assertEquals(
            "15 / 40 karakter (kurang 25 karakter lagi)",
            com.example.overlay.BlockOverlayManager.formatCharCounter(15),
        )
        assertEquals(
            "40 / 40 karakter terpenuhi",
            com.example.overlay.BlockOverlayManager.formatCharCounter(40),
        )
    }
}
