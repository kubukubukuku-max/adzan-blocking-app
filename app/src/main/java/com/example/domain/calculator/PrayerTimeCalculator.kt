package com.example.domain.calculator

import com.batoulapps.adhan.CalculationMethod
import com.batoulapps.adhan.CalculationParameters
import com.batoulapps.adhan.Coordinates
import com.batoulapps.adhan.Madhab
import com.batoulapps.adhan.PrayerTimes
import com.batoulapps.adhan.data.DateComponents
import com.example.data.repository.AppSettings
import com.example.data.repository.PrayerDurationConfig
import com.example.data.repository.PrayerEnabledConfig
import com.example.data.repository.PrayerIhtiyatConfig
import com.example.data.repository.PrayerName
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Date

data class PrayerBlockWindow(
    val prayer: PrayerName,
    val rawPrayerTime: ZonedDateTime,
    val correctedPrayerTime: ZonedDateTime,
    val ihtiyatMinutes: Int,
    val blockStartTime: ZonedDateTime,
    val blockEndTime: ZonedDateTime,
    val blockDurationMinutes: Int,
) {
    val correctedPrayerEpochMillis: Long
        get() = correctedPrayerTime.toInstant().toEpochMilli()

    val blockStartEpochMillis: Long
        get() = blockStartTime.toInstant().toEpochMilli()

    val blockEndEpochMillis: Long
        get() = blockEndTime.toInstant().toEpochMilli()

    fun isBlockingAt(instant: Instant): Boolean {
        val start = blockStartTime.toInstant()
        val end = blockEndTime.toInstant()
        return !instant.isBefore(start) && instant.isBefore(end)
    }

    fun isBlockingAt(dateTime: ZonedDateTime): Boolean = isBlockingAt(dateTime.toInstant())
}

data class DailyPrayerSchedule(
    val date: LocalDate,
    val zoneId: ZoneId,
    val latitude: Double,
    val longitude: Double,
    val windows: List<PrayerBlockWindow>,
) {
    fun windowFor(prayer: PrayerName): PrayerBlockWindow =
        windows.first { it.prayer == prayer }
}

class PrayerTimeCalculator {

    fun createKemenagParameters(
        ihtiyat: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
    ): CalculationParameters = CalculationMethod.OTHER.getParameters().apply {
        fajrAngle = KEMENAG_FAJR_ANGLE
        ishaAngle = KEMENAG_ISHA_ANGLE
        madhab = Madhab.SHAFI
        adjustments.fajr = ihtiyat.subuhMinutes
        adjustments.dhuhr = ihtiyat.zuhurMinutes
        adjustments.asr = ihtiyat.asarMinutes
        adjustments.maghrib = ihtiyat.maghribMinutes
        adjustments.isha = ihtiyat.isyaMinutes
    }

    fun calculateDailySchedule(
        latitude: Double,
        longitude: Double,
        date: LocalDate = LocalDate.now(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        ihtiyat: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
        durations: PrayerDurationConfig = PrayerDurationConfig(),
    ): DailyPrayerSchedule {
        require(latitude in -90.0..90.0) { "Latitude harus di antara -90.0 dan 90.0" }
        require(longitude in -180.0..180.0) { "Longitude harus di antara -180.0 dan 180.0" }

        val coordinates = Coordinates(latitude, longitude)
        val dateComponents = DateComponents(date.year, date.monthValue, date.dayOfMonth)

        val rawParameters = createKemenagParameters(PrayerIhtiyatConfig())
        val correctedParameters = createKemenagParameters(ihtiyat)

        val rawPrayerTimes = PrayerTimes(coordinates, dateComponents, rawParameters)
        val correctedPrayerTimes = PrayerTimes(coordinates, dateComponents, correctedParameters)

        val windows = listOf(
            buildBlockWindow(
                prayer = PrayerName.SUBUH,
                rawDate = rawPrayerTimes.fajr,
                correctedDate = correctedPrayerTimes.fajr,
                ihtiyatMinutes = ihtiyat.subuhMinutes,
                durationMinutes = durations.subuhMinutes,
                zoneId = zoneId,
            ),
            buildBlockWindow(
                prayer = PrayerName.ZUHUR,
                rawDate = rawPrayerTimes.dhuhr,
                correctedDate = correctedPrayerTimes.dhuhr,
                ihtiyatMinutes = ihtiyat.zuhurMinutes,
                durationMinutes = durations.zuhurMinutes,
                zoneId = zoneId,
            ),
            buildBlockWindow(
                prayer = PrayerName.ASAR,
                rawDate = rawPrayerTimes.asr,
                correctedDate = correctedPrayerTimes.asr,
                ihtiyatMinutes = ihtiyat.asarMinutes,
                durationMinutes = durations.asarMinutes,
                zoneId = zoneId,
            ),
            buildBlockWindow(
                prayer = PrayerName.MAGHRIB,
                rawDate = rawPrayerTimes.maghrib,
                correctedDate = correctedPrayerTimes.maghrib,
                ihtiyatMinutes = ihtiyat.maghribMinutes,
                durationMinutes = durations.maghribMinutes,
                zoneId = zoneId,
            ),
            buildBlockWindow(
                prayer = PrayerName.ISYA,
                rawDate = rawPrayerTimes.isha,
                correctedDate = correctedPrayerTimes.isha,
                ihtiyatMinutes = ihtiyat.isyaMinutes,
                durationMinutes = durations.isyaMinutes,
                zoneId = zoneId,
            ),
        )

        return DailyPrayerSchedule(
            date = date,
            zoneId = zoneId,
            latitude = latitude,
            longitude = longitude,
            windows = windows,
        )
    }

    fun calculateDailySchedule(
        settings: AppSettings,
        date: LocalDate = LocalDate.now(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): DailyPrayerSchedule? {
        val location = settings.savedLocation ?: return null
        return calculateDailySchedule(
            latitude = location.latitude,
            longitude = location.longitude,
            date = date,
            zoneId = zoneId,
            ihtiyat = settings.ihtiyatOffsets,
            durations = settings.blockDurations,
        )
    }

    /**
     * Memeriksa apakah waktu [now] berada dalam rentang blokir aktif untuk waktu shalat
     * yang diaktifkan ([enabledPrayers]).
     */
    fun findActiveBlockWindow(
        now: ZonedDateTime,
        latitude: Double,
        longitude: Double,
        ihtiyat: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
        durations: PrayerDurationConfig = PrayerDurationConfig(),
        enabledPrayers: PrayerEnabledConfig = PrayerEnabledConfig(),
    ): PrayerBlockWindow? {
        if (!enabledPrayers.hasAnyEnabled()) return null

        val zoneId = now.zone
        val today = now.toLocalDate()
        val candidateDates = listOf(today.minusDays(1), today, today.plusDays(1))

        return candidateDates
            .asSequence()
            .flatMap { date ->
                calculateDailySchedule(
                    latitude = latitude,
                    longitude = longitude,
                    date = date,
                    zoneId = zoneId,
                    ihtiyat = ihtiyat,
                    durations = durations,
                ).windows.asSequence()
            }
            .filter { window -> enabledPrayers.isEnabled(window.prayer) }
            .firstOrNull { window -> window.isBlockingAt(now) }
    }

    /**
     * Menentukan jadwal blokir berikutnya yang AKTIF ([enabledPrayers]) setelah [now].
     * Mengembalikan null apabila kelima waktu shalat dinonaktifkan.
     */
    fun findNextEnabledBlockWindow(
        now: ZonedDateTime,
        latitude: Double,
        longitude: Double,
        ihtiyat: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
        durations: PrayerDurationConfig = PrayerDurationConfig(),
        enabledPrayers: PrayerEnabledConfig = PrayerEnabledConfig(),
    ): PrayerBlockWindow? {
        if (!enabledPrayers.hasAnyEnabled()) return null

        val zoneId = now.zone
        val today = now.toLocalDate()
        val nowInstant = now.toInstant()

        val todaySchedule = calculateDailySchedule(
            latitude = latitude,
            longitude = longitude,
            date = today,
            zoneId = zoneId,
            ihtiyat = ihtiyat,
            durations = durations,
        )

        val upcomingToday = todaySchedule.windows.firstOrNull { window ->
            enabledPrayers.isEnabled(window.prayer) &&
                window.blockStartTime.toInstant().isAfter(nowInstant)
        }
        if (upcomingToday != null) {
            return upcomingToday
        }

        val tomorrowSchedule = calculateDailySchedule(
            latitude = latitude,
            longitude = longitude,
            date = today.plusDays(1),
            zoneId = zoneId,
            ihtiyat = ihtiyat,
            durations = durations,
        )
        return tomorrowSchedule.windows.firstOrNull { window ->
            enabledPrayers.isEnabled(window.prayer)
        }
    }

    fun findNextBlockWindow(
        now: ZonedDateTime,
        latitude: Double,
        longitude: Double,
        ihtiyat: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
        durations: PrayerDurationConfig = PrayerDurationConfig(),
    ): PrayerBlockWindow = requireNotNull(
        findNextEnabledBlockWindow(
            now = now,
            latitude = latitude,
            longitude = longitude,
            ihtiyat = ihtiyat,
            durations = durations,
            enabledPrayers = PrayerEnabledConfig(),
        )
    )

    private fun buildBlockWindow(
        prayer: PrayerName,
        rawDate: Date,
        correctedDate: Date,
        ihtiyatMinutes: Int,
        durationMinutes: Int,
        zoneId: ZoneId,
    ): PrayerBlockWindow {
        val clampedDuration = durationMinutes.coerceIn(
            PrayerDurationConfig.MIN_BLOCK_DURATION_MINUTES,
            PrayerDurationConfig.MAX_BLOCK_DURATION_MINUTES,
        )
        val rawTime = rawDate.toInstant()
            .truncatedTo(ChronoUnit.SECONDS)
            .atZone(zoneId)
        val correctedTime = correctedDate.toInstant()
            .truncatedTo(ChronoUnit.SECONDS)
            .atZone(zoneId)
        val blockStart = correctedTime.minusMinutes(PRE_ADZAN_BLOCK_LEAD_MINUTES)
        val blockEnd = correctedTime.plusMinutes(clampedDuration.toLong())

        return PrayerBlockWindow(
            prayer = prayer,
            rawPrayerTime = rawTime,
            correctedPrayerTime = correctedTime,
            ihtiyatMinutes = ihtiyatMinutes,
            blockStartTime = blockStart,
            blockEndTime = blockEnd,
            blockDurationMinutes = clampedDuration,
        )
    }

    companion object {
        const val KEMENAG_FAJR_ANGLE = 20.0
        const val KEMENAG_ISHA_ANGLE = 18.0
        const val PRE_ADZAN_BLOCK_LEAD_MINUTES = 1L
    }
}
