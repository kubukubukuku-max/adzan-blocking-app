package com.example.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.shalatGuardDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "shalat_guard_settings"
)

enum class PrayerName(val displayName: String) {
    SUBUH("Subuh"),
    ZUHUR("Zuhur"),
    ASAR("Asar"),
    MAGHRIB("Maghrib"),
    ISYA("Isya");

    companion object {
        fun fromNameOrNull(value: String?): PrayerName? =
            entries.firstOrNull { it.name == value }
    }
}

data class SavedLocation(
    val latitude: Double,
    val longitude: Double,
    val locationName: String,
    val updatedAtMillis: Long,
)

data class PrayerEnabledConfig(
    val subuhEnabled: Boolean = DEFAULT_PRAYER_ENABLED,
    val zuhurEnabled: Boolean = DEFAULT_PRAYER_ENABLED,
    val asarEnabled: Boolean = DEFAULT_PRAYER_ENABLED,
    val maghribEnabled: Boolean = DEFAULT_PRAYER_ENABLED,
    val isyaEnabled: Boolean = DEFAULT_PRAYER_ENABLED,
) {
    fun isEnabled(prayer: PrayerName): Boolean = when (prayer) {
        PrayerName.SUBUH -> subuhEnabled
        PrayerName.ZUHUR -> zuhurEnabled
        PrayerName.ASAR -> asarEnabled
        PrayerName.MAGHRIB -> maghribEnabled
        PrayerName.ISYA -> isyaEnabled
    }

    fun hasAnyEnabled(): Boolean =
        subuhEnabled || zuhurEnabled || asarEnabled || maghribEnabled || isyaEnabled

    fun enabledCount(): Int =
        PrayerName.entries.count { isEnabled(it) }

    companion object {
        const val DEFAULT_PRAYER_ENABLED = true
    }
}

data class PrayerDurationConfig(
    val subuhMinutes: Int = DEFAULT_BLOCK_DURATION_MINUTES,
    val zuhurMinutes: Int = DEFAULT_BLOCK_DURATION_MINUTES,
    val asarMinutes: Int = DEFAULT_BLOCK_DURATION_MINUTES,
    val maghribMinutes: Int = DEFAULT_BLOCK_DURATION_MINUTES,
    val isyaMinutes: Int = DEFAULT_BLOCK_DURATION_MINUTES,
) {
    fun durationFor(prayer: PrayerName): Int = when (prayer) {
        PrayerName.SUBUH -> subuhMinutes
        PrayerName.ZUHUR -> zuhurMinutes
        PrayerName.ASAR -> asarMinutes
        PrayerName.MAGHRIB -> maghribMinutes
        PrayerName.ISYA -> isyaMinutes
    }

    companion object {
        const val DEFAULT_BLOCK_DURATION_MINUTES = 20
        const val MIN_BLOCK_DURATION_MINUTES = 1
        const val MAX_BLOCK_DURATION_MINUTES = 180
    }
}

data class PrayerIhtiyatConfig(
    val subuhMinutes: Int = DEFAULT_IHTIYAT_MINUTES,
    val zuhurMinutes: Int = DEFAULT_IHTIYAT_MINUTES,
    val asarMinutes: Int = DEFAULT_IHTIYAT_MINUTES,
    val maghribMinutes: Int = DEFAULT_IHTIYAT_MINUTES,
    val isyaMinutes: Int = DEFAULT_IHTIYAT_MINUTES,
) {
    fun offsetFor(prayer: PrayerName): Int = when (prayer) {
        PrayerName.SUBUH -> subuhMinutes
        PrayerName.ZUHUR -> zuhurMinutes
        PrayerName.ASAR -> asarMinutes
        PrayerName.MAGHRIB -> maghribMinutes
        PrayerName.ISYA -> isyaMinutes
    }

    companion object {
        const val DEFAULT_IHTIYAT_MINUTES = 0
        const val MIN_IHTIYAT_MINUTES = -60
        const val MAX_IHTIYAT_MINUTES = 60
    }
}

data class ActiveBlockState(
    val isBlockingActive: Boolean = false,
    val activePrayer: PrayerName? = null,
    val blockStartEpochMillis: Long = 0L,
    val blockEndEpochMillis: Long = 0L,
    val emergencyPauseUntilEpochMillis: Long = 0L,
    val lastEmergencyReason: String = "",
) {
    fun isInEmergencyPauseAt(nowMillis: Long): Boolean =
        emergencyPauseUntilEpochMillis > nowMillis

    fun isWithinBlockWindowAt(nowMillis: Long): Boolean =
        isBlockingActive && activePrayer != null && blockEndEpochMillis > nowMillis

    fun isEffectivelyBlockedAt(nowMillis: Long): Boolean =
        isWithinBlockWindowAt(nowMillis) && !isInEmergencyPauseAt(nowMillis)

    fun remainingBlockMillisAt(nowMillis: Long): Long =
        if (isWithinBlockWindowAt(nowMillis)) {
            (blockEndEpochMillis - nowMillis).coerceAtLeast(0L)
        } else {
            0L
        }

    fun remainingEmergencyPauseMillisAt(nowMillis: Long): Long =
        (emergencyPauseUntilEpochMillis - nowMillis).coerceAtLeast(0L)

    companion object {
        const val EMERGENCY_PAUSE_DURATION_MILLIS = 5 * 60 * 1000L
    }
}

data class AppSettings(
    val savedLocation: SavedLocation? = null,
    val enabledPrayers: PrayerEnabledConfig = PrayerEnabledConfig(),
    val blockDurations: PrayerDurationConfig = PrayerDurationConfig(),
    val ihtiyatOffsets: PrayerIhtiyatConfig = PrayerIhtiyatConfig(),
    val whitelistedPackages: Set<String> = emptySet(),
    val activeBlockState: ActiveBlockState = ActiveBlockState(),
)

class AppSettingsRepository(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.shalatGuardDataStore)

    private object Keys {
        val LATITUDE = doublePreferencesKey("location_latitude")
        val LONGITUDE = doublePreferencesKey("location_longitude")
        val LOCATION_NAME = stringPreferencesKey("location_name")
        val LOCATION_UPDATED_AT = longPreferencesKey("location_updated_at")

        val ENABLED_SUBUH = booleanPreferencesKey("prayer_enabled_subuh")
        val ENABLED_ZUHUR = booleanPreferencesKey("prayer_enabled_zuhur")
        val ENABLED_ASAR = booleanPreferencesKey("prayer_enabled_asar")
        val ENABLED_MAGHRIB = booleanPreferencesKey("prayer_enabled_maghrib")
        val ENABLED_ISYA = booleanPreferencesKey("prayer_enabled_isya")

        val DURATION_SUBUH = intPreferencesKey("block_duration_subuh_minutes")
        val DURATION_ZUHUR = intPreferencesKey("block_duration_zuhur_minutes")
        val DURATION_ASAR = intPreferencesKey("block_duration_asar_minutes")
        val DURATION_MAGHRIB = intPreferencesKey("block_duration_maghrib_minutes")
        val DURATION_ISYA = intPreferencesKey("block_duration_isya_minutes")

        val IHTIYAT_SUBUH = intPreferencesKey("ihtiyat_subuh_minutes")
        val IHTIYAT_ZUHUR = intPreferencesKey("ihtiyat_zuhur_minutes")
        val IHTIYAT_ASAR = intPreferencesKey("ihtiyat_asar_minutes")
        val IHTIYAT_MAGHRIB = intPreferencesKey("ihtiyat_maghrib_minutes")
        val IHTIYAT_ISYA = intPreferencesKey("ihtiyat_isya_minutes")

        val WHITELISTED_PACKAGES = stringSetPreferencesKey("whitelisted_packages")

        val IS_BLOCKING_ACTIVE = booleanPreferencesKey("active_block_is_active")
        val ACTIVE_PRAYER_NAME = stringPreferencesKey("active_block_prayer_name")
        val ACTIVE_BLOCK_START_MILLIS = longPreferencesKey("active_block_start_millis")
        val ACTIVE_BLOCK_END_MILLIS = longPreferencesKey("active_block_end_millis")
        val EMERGENCY_PAUSE_UNTIL_MILLIS = longPreferencesKey("emergency_pause_until_millis")
        val LAST_EMERGENCY_REASON = stringPreferencesKey("last_emergency_reason")
    }

    val settingsFlow: Flow<AppSettings> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            mapPreferencesToSettings(preferences)
        }

    val savedLocationFlow: Flow<SavedLocation?> = settingsFlow.map { it.savedLocation }

    val enabledPrayersFlow: Flow<PrayerEnabledConfig> = settingsFlow.map { it.enabledPrayers }

    val whitelistedPackagesFlow: Flow<Set<String>> = settingsFlow.map { it.whitelistedPackages }

    val activeBlockStateFlow: Flow<ActiveBlockState> = settingsFlow.map { it.activeBlockState }

    suspend fun getSettingsSnapshot(): AppSettings = settingsFlow.first()

    suspend fun getActiveBlockStateSnapshot(): ActiveBlockState = activeBlockStateFlow.first()

    suspend fun saveLocation(
        latitude: Double,
        longitude: Double,
        locationName: String,
        updatedAtMillis: Long = System.currentTimeMillis(),
    ) {
        require(latitude in -90.0..90.0) { "Latitude harus di antara -90.0 dan 90.0" }
        require(longitude in -180.0..180.0) { "Longitude harus di antara -180.0 dan 180.0" }

        dataStore.edit { preferences ->
            preferences[Keys.LATITUDE] = latitude
            preferences[Keys.LONGITUDE] = longitude
            preferences[Keys.LOCATION_NAME] = locationName.trim()
            preferences[Keys.LOCATION_UPDATED_AT] = updatedAtMillis
        }
    }

    suspend fun clearLocation() {
        dataStore.edit { preferences ->
            preferences.remove(Keys.LATITUDE)
            preferences.remove(Keys.LONGITUDE)
            preferences.remove(Keys.LOCATION_NAME)
            preferences.remove(Keys.LOCATION_UPDATED_AT)
        }
    }

    suspend fun setPrayerEnabled(prayer: PrayerName, enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[enabledKeyFor(prayer)] = enabled
        }
    }

    suspend fun setAllPrayersEnabled(config: PrayerEnabledConfig) {
        dataStore.edit { preferences ->
            preferences[Keys.ENABLED_SUBUH] = config.subuhEnabled
            preferences[Keys.ENABLED_ZUHUR] = config.zuhurEnabled
            preferences[Keys.ENABLED_ASAR] = config.asarEnabled
            preferences[Keys.ENABLED_MAGHRIB] = config.maghribEnabled
            preferences[Keys.ENABLED_ISYA] = config.isyaEnabled
        }
    }

    suspend fun setBlockDuration(prayer: PrayerName, durationMinutes: Int) {
        val clampedDuration = clampDuration(durationMinutes)
        dataStore.edit { preferences ->
            preferences[durationKeyFor(prayer)] = clampedDuration
        }
    }

    suspend fun setAllBlockDurations(config: PrayerDurationConfig) {
        dataStore.edit { preferences ->
            preferences[Keys.DURATION_SUBUH] = clampDuration(config.subuhMinutes)
            preferences[Keys.DURATION_ZUHUR] = clampDuration(config.zuhurMinutes)
            preferences[Keys.DURATION_ASAR] = clampDuration(config.asarMinutes)
            preferences[Keys.DURATION_MAGHRIB] = clampDuration(config.maghribMinutes)
            preferences[Keys.DURATION_ISYA] = clampDuration(config.isyaMinutes)
        }
    }

    suspend fun setIhtiyat(prayer: PrayerName, offsetMinutes: Int) {
        val clampedOffset = clampIhtiyat(offsetMinutes)
        dataStore.edit { preferences ->
            preferences[ihtiyatKeyFor(prayer)] = clampedOffset
        }
    }

    suspend fun setAllIhtiyat(config: PrayerIhtiyatConfig) {
        dataStore.edit { preferences ->
            preferences[Keys.IHTIYAT_SUBUH] = clampIhtiyat(config.subuhMinutes)
            preferences[Keys.IHTIYAT_ZUHUR] = clampIhtiyat(config.zuhurMinutes)
            preferences[Keys.IHTIYAT_ASAR] = clampIhtiyat(config.asarMinutes)
            preferences[Keys.IHTIYAT_MAGHRIB] = clampIhtiyat(config.maghribMinutes)
            preferences[Keys.IHTIYAT_ISYA] = clampIhtiyat(config.isyaMinutes)
        }
    }

    suspend fun setWhitelistedPackages(packages: Set<String>) {
        val sanitized = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        dataStore.edit { preferences ->
            preferences[Keys.WHITELISTED_PACKAGES] = sanitized
        }
    }

    suspend fun addWhitelistedPackage(packageName: String) {
        val cleaned = packageName.trim()
        if (cleaned.isEmpty()) return
        dataStore.edit { preferences ->
            val current = preferences[Keys.WHITELISTED_PACKAGES].orEmpty()
            preferences[Keys.WHITELISTED_PACKAGES] = current + cleaned
        }
    }

    suspend fun removeWhitelistedPackage(packageName: String) {
        val cleaned = packageName.trim()
        if (cleaned.isEmpty()) return
        dataStore.edit { preferences ->
            val current = preferences[Keys.WHITELISTED_PACKAGES].orEmpty()
            preferences[Keys.WHITELISTED_PACKAGES] = current - cleaned
        }
    }

    suspend fun toggleWhitelistedPackage(packageName: String) {
        val cleaned = packageName.trim()
        if (cleaned.isEmpty()) return
        dataStore.edit { preferences ->
            val current = preferences[Keys.WHITELISTED_PACKAGES].orEmpty()
            preferences[Keys.WHITELISTED_PACKAGES] = if (cleaned in current) {
                current - cleaned
            } else {
                current + cleaned
            }
        }
    }

    suspend fun startActiveBlock(
        prayer: PrayerName,
        blockStartEpochMillis: Long,
        blockEndEpochMillis: Long,
        preserveExistingPauseIfSameWindow: Boolean = false,
    ) {
        require(blockEndEpochMillis > blockStartEpochMillis) {
            "Waktu selesai blokir harus lebih besar dari waktu mulai blokir"
        }

        dataStore.edit { preferences ->
            val previousPrayer = PrayerName.fromNameOrNull(preferences[Keys.ACTIVE_PRAYER_NAME])
            val previousStart = preferences[Keys.ACTIVE_BLOCK_START_MILLIS] ?: 0L
            val isSameWindow = previousPrayer == prayer && previousStart == blockStartEpochMillis

            preferences[Keys.IS_BLOCKING_ACTIVE] = true
            preferences[Keys.ACTIVE_PRAYER_NAME] = prayer.name
            preferences[Keys.ACTIVE_BLOCK_START_MILLIS] = blockStartEpochMillis
            preferences[Keys.ACTIVE_BLOCK_END_MILLIS] = blockEndEpochMillis

            if (!preserveExistingPauseIfSameWindow || !isSameWindow) {
                preferences[Keys.EMERGENCY_PAUSE_UNTIL_MILLIS] = 0L
            }
        }
    }

    suspend fun endActiveBlock(expectedPrayer: PrayerName? = null) {
        dataStore.edit { preferences ->
            val currentPrayer = PrayerName.fromNameOrNull(preferences[Keys.ACTIVE_PRAYER_NAME])
            if (expectedPrayer != null && currentPrayer != null && currentPrayer != expectedPrayer) {
                return@edit
            }
            preferences[Keys.IS_BLOCKING_ACTIVE] = false
            preferences.remove(Keys.ACTIVE_PRAYER_NAME)
            preferences[Keys.ACTIVE_BLOCK_START_MILLIS] = 0L
            preferences[Keys.ACTIVE_BLOCK_END_MILLIS] = 0L
            preferences[Keys.EMERGENCY_PAUSE_UNTIL_MILLIS] = 0L
        }
    }

    suspend fun activateEmergencyPause(
        reason: String,
        durationMillis: Long = ActiveBlockState.EMERGENCY_PAUSE_DURATION_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Long {
        val safeDuration = durationMillis.coerceAtLeast(1_000L)
        val pauseUntilMillis = nowMillis + safeDuration
        dataStore.edit { preferences ->
            preferences[Keys.EMERGENCY_PAUSE_UNTIL_MILLIS] = pauseUntilMillis
            preferences[Keys.LAST_EMERGENCY_REASON] = reason.trim()
        }
        return pauseUntilMillis
    }

    suspend fun clearEmergencyPause() {
        dataStore.edit { preferences ->
            preferences[Keys.EMERGENCY_PAUSE_UNTIL_MILLIS] = 0L
        }
    }

    suspend fun resetSchedulePreferencesToDefaults() {
        dataStore.edit { preferences ->
            preferences[Keys.ENABLED_SUBUH] = PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED
            preferences[Keys.ENABLED_ZUHUR] = PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED
            preferences[Keys.ENABLED_ASAR] = PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED
            preferences[Keys.ENABLED_MAGHRIB] = PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED
            preferences[Keys.ENABLED_ISYA] = PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED

            preferences[Keys.DURATION_SUBUH] = PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            preferences[Keys.DURATION_ZUHUR] = PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            preferences[Keys.DURATION_ASAR] = PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            preferences[Keys.DURATION_MAGHRIB] = PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            preferences[Keys.DURATION_ISYA] = PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES

            preferences[Keys.IHTIYAT_SUBUH] = PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            preferences[Keys.IHTIYAT_ZUHUR] = PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            preferences[Keys.IHTIYAT_ASAR] = PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            preferences[Keys.IHTIYAT_MAGHRIB] = PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            preferences[Keys.IHTIYAT_ISYA] = PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
        }
    }

    private fun mapPreferencesToSettings(preferences: Preferences): AppSettings {
        val latitude = preferences[Keys.LATITUDE]
        val longitude = preferences[Keys.LONGITUDE]
        val savedLocation = if (latitude != null && longitude != null) {
            SavedLocation(
                latitude = latitude,
                longitude = longitude,
                locationName = preferences[Keys.LOCATION_NAME].orEmpty(),
                updatedAtMillis = preferences[Keys.LOCATION_UPDATED_AT] ?: 0L,
            )
        } else {
            null
        }

        val enabledPrayers = PrayerEnabledConfig(
            subuhEnabled = preferences[Keys.ENABLED_SUBUH]
                ?: PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED,
            zuhurEnabled = preferences[Keys.ENABLED_ZUHUR]
                ?: PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED,
            asarEnabled = preferences[Keys.ENABLED_ASAR]
                ?: PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED,
            maghribEnabled = preferences[Keys.ENABLED_MAGHRIB]
                ?: PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED,
            isyaEnabled = preferences[Keys.ENABLED_ISYA]
                ?: PrayerEnabledConfig.DEFAULT_PRAYER_ENABLED,
        )

        val blockDurations = PrayerDurationConfig(
            subuhMinutes = clampDuration(
                preferences[Keys.DURATION_SUBUH]
                    ?: PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            ),
            zuhurMinutes = clampDuration(
                preferences[Keys.DURATION_ZUHUR]
                    ?: PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            ),
            asarMinutes = clampDuration(
                preferences[Keys.DURATION_ASAR]
                    ?: PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            ),
            maghribMinutes = clampDuration(
                preferences[Keys.DURATION_MAGHRIB]
                    ?: PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            ),
            isyaMinutes = clampDuration(
                preferences[Keys.DURATION_ISYA]
                    ?: PrayerDurationConfig.DEFAULT_BLOCK_DURATION_MINUTES
            ),
        )

        val ihtiyatOffsets = PrayerIhtiyatConfig(
            subuhMinutes = clampIhtiyat(
                preferences[Keys.IHTIYAT_SUBUH] ?: PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            ),
            zuhurMinutes = clampIhtiyat(
                preferences[Keys.IHTIYAT_ZUHUR] ?: PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            ),
            asarMinutes = clampIhtiyat(
                preferences[Keys.IHTIYAT_ASAR] ?: PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            ),
            maghribMinutes = clampIhtiyat(
                preferences[Keys.IHTIYAT_MAGHRIB] ?: PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            ),
            isyaMinutes = clampIhtiyat(
                preferences[Keys.IHTIYAT_ISYA] ?: PrayerIhtiyatConfig.DEFAULT_IHTIYAT_MINUTES
            ),
        )

        val whitelistedPackages = preferences[Keys.WHITELISTED_PACKAGES]
            ?.toSet()
            ?: emptySet()

        val activeBlockState = ActiveBlockState(
            isBlockingActive = preferences[Keys.IS_BLOCKING_ACTIVE] ?: false,
            activePrayer = PrayerName.fromNameOrNull(preferences[Keys.ACTIVE_PRAYER_NAME]),
            blockStartEpochMillis = preferences[Keys.ACTIVE_BLOCK_START_MILLIS] ?: 0L,
            blockEndEpochMillis = preferences[Keys.ACTIVE_BLOCK_END_MILLIS] ?: 0L,
            emergencyPauseUntilEpochMillis = preferences[Keys.EMERGENCY_PAUSE_UNTIL_MILLIS] ?: 0L,
            lastEmergencyReason = preferences[Keys.LAST_EMERGENCY_REASON].orEmpty(),
        )

        return AppSettings(
            savedLocation = savedLocation,
            enabledPrayers = enabledPrayers,
            blockDurations = blockDurations,
            ihtiyatOffsets = ihtiyatOffsets,
            whitelistedPackages = whitelistedPackages,
            activeBlockState = activeBlockState,
        )
    }

    private fun enabledKeyFor(prayer: PrayerName): Preferences.Key<Boolean> = when (prayer) {
        PrayerName.SUBUH -> Keys.ENABLED_SUBUH
        PrayerName.ZUHUR -> Keys.ENABLED_ZUHUR
        PrayerName.ASAR -> Keys.ENABLED_ASAR
        PrayerName.MAGHRIB -> Keys.ENABLED_MAGHRIB
        PrayerName.ISYA -> Keys.ENABLED_ISYA
    }

    private fun durationKeyFor(prayer: PrayerName): Preferences.Key<Int> = when (prayer) {
        PrayerName.SUBUH -> Keys.DURATION_SUBUH
        PrayerName.ZUHUR -> Keys.DURATION_ZUHUR
        PrayerName.ASAR -> Keys.DURATION_ASAR
        PrayerName.MAGHRIB -> Keys.DURATION_MAGHRIB
        PrayerName.ISYA -> Keys.DURATION_ISYA
    }

    private fun ihtiyatKeyFor(prayer: PrayerName): Preferences.Key<Int> = when (prayer) {
        PrayerName.SUBUH -> Keys.IHTIYAT_SUBUH
        PrayerName.ZUHUR -> Keys.IHTIYAT_ZUHUR
        PrayerName.ASAR -> Keys.IHTIYAT_ASAR
        PrayerName.MAGHRIB -> Keys.IHTIYAT_MAGHRIB
        PrayerName.ISYA -> Keys.IHTIYAT_ISYA
    }

    private fun clampDuration(minutes: Int): Int = minutes.coerceIn(
        PrayerDurationConfig.MIN_BLOCK_DURATION_MINUTES,
        PrayerDurationConfig.MAX_BLOCK_DURATION_MINUTES,
    )

    private fun clampIhtiyat(minutes: Int): Int = minutes.coerceIn(
        PrayerIhtiyatConfig.MIN_IHTIYAT_MINUTES,
        PrayerIhtiyatConfig.MAX_IHTIYAT_MINUTES,
    )
}
