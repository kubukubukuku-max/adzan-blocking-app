package com.example.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.data.repository.AppSettingsRepository
import com.example.data.repository.SavedLocation
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class LocationSnapshot(
    val latitude: Double,
    val longitude: Double,
    val locationName: String,
    val accuracyMeters: Float? = null,
    val isFromCache: Boolean = false,
)

sealed interface LocationResult {
    data class Success(val location: LocationSnapshot) : LocationResult
    data object PermissionDenied : LocationResult
    data object LocationServicesDisabled : LocationResult
    data object Unavailable : LocationResult
    data class Error(val message: String, val cause: Throwable? = null) : LocationResult
}

class LocationHelper(
    context: Context,
    private val settingsRepository: AppSettingsRepository,
    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context.applicationContext),
) {
    private val appContext: Context = context.applicationContext

    fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    fun hasCoarseLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    fun hasLocationPermission(): Boolean =
        hasFineLocationPermission() || hasCoarseLocationPermission()

    fun isLocationEnabled(): Boolean {
        val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    /**
     * Mengambil koordinat GPS terkini menggunakan FusedLocationProviderClient
     * tanpa langsung mengubah DataStore.
     */
    @SuppressLint("MissingPermission")
    suspend fun fetchCurrentLocation(
        timeoutMillis: Long = DEFAULT_LOCATION_TIMEOUT_MILLIS,
    ): LocationResult {
        if (!hasLocationPermission()) {
            return LocationResult.PermissionDenied
        }

        if (!isLocationEnabled()) {
            return LocationResult.LocationServicesDisabled
        }

        return try {
            val priority = if (hasFineLocationPermission()) {
                Priority.PRIORITY_HIGH_ACCURACY
            } else {
                Priority.PRIORITY_BALANCED_POWER_ACCURACY
            }

            val currentLocation = requestFreshLocation(priority, timeoutMillis)
                ?: requestLastKnownLocation(timeoutMillis = 3_000L)

            if (currentLocation == null) {
                LocationResult.Unavailable
            } else {
                val resolvedName = resolveLocationName(
                    latitude = currentLocation.latitude,
                    longitude = currentLocation.longitude,
                )
                LocationResult.Success(
                    LocationSnapshot(
                        latitude = currentLocation.latitude,
                        longitude = currentLocation.longitude,
                        locationName = resolvedName,
                        accuracyMeters = if (currentLocation.hasAccuracy()) {
                            currentLocation.accuracy
                        } else {
                            null
                        },
                        isFromCache = false,
                    )
                )
            }
        } catch (securityException: SecurityException) {
            LocationResult.PermissionDenied
        } catch (exception: Exception) {
            LocationResult.Error(
                message = exception.localizedMessage ?: "Gagal mengambil lokasi GPS",
                cause = exception,
            )
        }
    }

    /**
     * Mengambil koordinat GPS terkini lalu menyimpannya ke DataStore
     * agar perhitungan jadwal shalat tetap berjalan akurat secara offline.
     */
    suspend fun fetchAndSaveCurrentLocation(
        timeoutMillis: Long = DEFAULT_LOCATION_TIMEOUT_MILLIS,
    ): LocationResult {
        val result = fetchCurrentLocation(timeoutMillis)
        if (result is LocationResult.Success) {
            settingsRepository.saveLocation(
                latitude = result.location.latitude,
                longitude = result.location.longitude,
                locationName = result.location.locationName,
            )
        }
        return result
    }

    /**
     * Mengambil lokasi efektif untuk perhitungan jadwal shalat:
     * mencoba GPS jika [forceRefresh] = true atau belum ada data tersimpan,
     * lalu fallback ke koordinat terakhir yang tersimpan di DataStore secara offline.
     */
    suspend fun getEffectiveLocation(
        forceRefresh: Boolean = false,
        timeoutMillis: Long = DEFAULT_LOCATION_TIMEOUT_MILLIS,
    ): LocationResult {
        val cachedLocation = settingsRepository.getSettingsSnapshot().savedLocation
        if (!forceRefresh && cachedLocation != null) {
            return LocationResult.Success(cachedLocation.toSnapshot())
        }

        val freshResult = fetchAndSaveCurrentLocation(timeoutMillis)
        if (freshResult is LocationResult.Success) {
            return freshResult
        }

        if (cachedLocation != null) {
            return LocationResult.Success(cachedLocation.toSnapshot())
        }

        return freshResult
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshLocation(
        priority: Int,
        timeoutMillis: Long,
    ): Location? {
        val request = CurrentLocationRequest.Builder()
            .setPriority(priority)
            .setDurationMillis(timeoutMillis)
            .setMaxUpdateAgeMillis(MAX_LOCATION_AGE_MILLIS)
            .build()

        val cancellationTokenSource = CancellationTokenSource()
        return withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    cancellationTokenSource.cancel()
                }
                fusedLocationClient
                    .getCurrentLocation(request, cancellationTokenSource.token)
                    .addOnSuccessListener { location ->
                        if (continuation.isActive) {
                            continuation.resume(location)
                        }
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestLastKnownLocation(timeoutMillis: Long): Location? =
        withTimeoutOrNull(timeoutMillis) {
            fusedLocationClient.lastLocation.awaitOrNull()
        }

    private suspend fun <T> Task<T>.awaitOrNull(): T? =
        suspendCancellableCoroutine { continuation ->
            addOnSuccessListener { value ->
                if (continuation.isActive) {
                    continuation.resume(value)
                }
            }
            addOnFailureListener {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
            addOnCanceledListener {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }

    private suspend fun resolveLocationName(
        latitude: Double,
        longitude: Double,
    ): String = withContext(Dispatchers.IO) {
        if (!Geocoder.isPresent()) {
            return@withContext formatCoordinates(latitude, longitude)
        }

        val geocoder = Geocoder(appContext, Locale("id", "ID"))
        val address = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                withTimeoutOrNull(GEOCODER_TIMEOUT_MILLIS) {
                    suspendCancellableCoroutine<Address?> { continuation ->
                        geocoder.getFromLocation(
                            latitude,
                            longitude,
                            1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (continuation.isActive) {
                                        continuation.resume(addresses.firstOrNull())
                                    }
                                }

                                override fun onError(errorMessage: String?) {
                                    if (continuation.isActive) {
                                        continuation.resume(null)
                                    }
                                }
                            },
                        )
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        formatAddressOrCoordinates(address, latitude, longitude)
    }

    private fun formatAddressOrCoordinates(
        address: Address?,
        latitude: Double,
        longitude: Double,
    ): String {
        if (address == null) {
            return formatCoordinates(latitude, longitude)
        }

        val primaryArea = address.subAdminArea
            ?: address.locality
            ?: address.subLocality
        val adminArea = address.adminArea

        val parts = listOfNotNull(
            primaryArea?.takeIf { it.isNotBlank() },
            adminArea?.takeIf { it.isNotBlank() && !it.equals(primaryArea, ignoreCase = true) },
        )

        return if (parts.isNotEmpty()) {
            parts.joinToString(", ")
        } else {
            formatCoordinates(latitude, longitude)
        }
    }

    private fun SavedLocation.toSnapshot(): LocationSnapshot = LocationSnapshot(
        latitude = latitude,
        longitude = longitude,
        locationName = locationName.ifBlank { formatCoordinates(latitude, longitude) },
        accuracyMeters = null,
        isFromCache = true,
    )

    companion object {
        const val DEFAULT_LOCATION_TIMEOUT_MILLIS = 10_000L
        private const val MAX_LOCATION_AGE_MILLIS = 60_000L
        private const val GEOCODER_TIMEOUT_MILLIS = 4_000L

        fun formatCoordinates(latitude: Double, longitude: Double): String =
            String.format(Locale.US, "%.4f, %.4f", latitude, longitude)
    }
}
