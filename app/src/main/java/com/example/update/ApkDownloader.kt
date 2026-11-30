package com.example.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.example.ui.util.PermissionNavigationHelper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface ApkDownloadResult {
    data class Success(val apkFile: File) : ApkDownloadResult
    data class Error(val message: String) : ApkDownloadResult
}

class ApkDownloader(
    context: Context,
) {
    private val appContext: Context = context.applicationContext

    fun getTargetApkFile(): File {
        val updatesDir = File(appContext.cacheDir, UPDATES_DIR_NAME)
        return File(updatesDir, APK_FILE_NAME)
    }

    fun canRequestPackageInstalls(): Boolean =
        appContext.packageManager.canRequestPackageInstalls()

    /**
     * Mengunduh APK dari [downloadUrl] langsung ke `cacheDir/updates/shalatguard-update.apk`
     * dengan pelaporan progres 0% - 100% dan penanganan redirect HTTPS secara aman.
     */
    suspend fun downloadApk(
        downloadUrl: String,
        expectedSizeBytes: Long = -1L,
        onProgress: (progressPercent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        val updatesDir = File(appContext.cacheDir, UPDATES_DIR_NAME)
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return@withContext ApkDownloadResult.Error(
                "Gagal menyiapkan folder penyimpanan sementara untuk pembaruan."
            )
        }

        val finalApkFile = File(updatesDir, APK_FILE_NAME)
        val tempApkFile = File(updatesDir, "$APK_FILE_NAME.tmp")
        if (tempApkFile.exists()) {
            tempApkFile.delete()
        }

        var connection: HttpURLConnection? = null
        try {
            connection = openHttpsConnectionFollowingRedirects(downloadUrl)
            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext ApkDownloadResult.Error(
                    "Gagal mengunduh pembaruan (kode server $responseCode)."
                )
            }

            val contentLength = connection.contentLengthLong.takeIf { it > 0L }
                ?: expectedSizeBytes.takeIf { it > 0L }
                ?: -1L

            var downloadedBytes = 0L
            var lastReportedPercent = -1

            onProgress(0, 0L, contentLength)

            connection.inputStream.use { input ->
                FileOutputStream(tempApkFile).use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    while (true) {
                        ensureActive()
                        val bytesRead = input.read(buffer)
                        if (bytesRead == -1) break

                        output.write(buffer, 0, bytesRead)
                        downloadedBytes += bytesRead

                        val percent = computeProgressPercent(downloadedBytes, contentLength)
                        if (percent != lastReportedPercent || downloadedBytes == contentLength) {
                            lastReportedPercent = percent
                            onProgress(percent, downloadedBytes, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (downloadedBytes <= 0L || !tempApkFile.exists() || tempApkFile.length() <= 0L) {
                tempApkFile.delete()
                return@withContext ApkDownloadResult.Error(
                    "File APK yang diunduh kosong atau rusak."
                )
            }

            if (finalApkFile.exists()) {
                finalApkFile.delete()
            }
            if (!tempApkFile.renameTo(finalApkFile)) {
                tempApkFile.copyTo(finalApkFile, overwrite = true)
                tempApkFile.delete()
            }

            onProgress(100, downloadedBytes, contentLength.coerceAtLeast(downloadedBytes))
            ApkDownloadResult.Success(finalApkFile)
        } catch (cancel: CancellationException) {
            tempApkFile.delete()
            throw cancel
        } catch (_: IOException) {
            tempApkFile.delete()
            ApkDownloadResult.Error(
                "Koneksi terputus saat mengunduh pembaruan. Periksa internet Anda lalu coba lagi."
            )
        } catch (_: Exception) {
            tempApkFile.delete()
            ApkDownloadResult.Error(
                "Terjadi kendala saat mengunduh pembaruan APK."
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Membuka halaman izin "Install Unknown Apps" khusus untuk ShalatGuard.
     */
    fun openUnknownAppSourcesSettings() {
        PermissionNavigationHelper.openUnknownAppSourcesSettings(appContext)
    }

    /**
     * Membuat [Intent] installer Android menggunakan [FileProvider] (`${applicationId}.fileprovider`).
     */
    fun createInstallIntent(apkFile: File): Intent {
        val authority = "${appContext.packageName}.fileprovider"
        val apkUri = FileProvider.getUriForFile(appContext, authority, apkFile)

        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Langsung memicu installer APK sistem Android.
     * @return true jika installer berhasil dibuka, false jika terjadi kegagalan.
     */
    fun launchApkInstaller(apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() <= 0L) return false
        return try {
            appContext.startActivity(createInstallIntent(apkFile))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun openHttpsConnectionFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            val url = URL(currentUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Hanya tautan HTTPS yang diizinkan untuk unduhan APK.")
            }

            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MILLIS
                readTimeout = READ_TIMEOUT_MILLIS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", "ShalatGuard-Android")
            }

            val code = conn.responseCode
            val isRedirect = code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308

            if (!isRedirect) {
                return conn
            }

            val locationHeader = conn.getHeaderField("Location")
            conn.disconnect()
            if (locationHeader.isNullOrBlank()) {
                throw IOException("Redirect unduhan tidak memiliki lokasi tujuan.")
            }
            currentUrl = URL(url, locationHeader).toString()
        }
        throw IOException("Terlalu banyak pengalihan (redirect) saat mengunduh APK.")
    }

    companion object {
        const val UPDATES_DIR_NAME = "updates"
        const val APK_FILE_NAME = "shalatguard-update.apk"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        private const val DOWNLOAD_BUFFER_SIZE = 16 * 1024
        private const val CONNECT_TIMEOUT_MILLIS = 15_000
        private const val READ_TIMEOUT_MILLIS = 30_000
        private const val MAX_REDIRECTS = 5

        fun computeProgressPercent(downloadedBytes: Long, totalBytes: Long): Int {
            if (totalBytes <= 0L) return 0
            return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }

        fun formatByteSize(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val megabytes = bytes.toDouble() / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.1f MB", megabytes)
        }
    }
}
