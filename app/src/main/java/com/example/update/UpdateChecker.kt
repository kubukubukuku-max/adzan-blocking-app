package com.example.update

import com.example.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ReleaseUpdateInfo(
    val tagName: String,
    val normalizedVersion: String,
    val releaseName: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long,
    val htmlUrl: String,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val releaseInfo: ReleaseUpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

class UpdateChecker(
    private val latestReleaseUrl: String = GITHUB_LATEST_RELEASE_URL,
) {

    /**
     * Memeriksa rilis terbaru di GitHub secara lengkap untuk tombol "Cek Pembaruan" manual.
     * Membedakan hasil: ada pembaruan, sudah versi terbaru, atau gagal terhubung (offline/error).
     */
    suspend fun checkForUpdate(
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(latestReleaseUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                return@withContext UpdateCheckResult.Error(
                    "Alamat server pembaruan tidak valid."
                )
            }

            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MILLIS
                readTimeout = READ_TIMEOUT_MILLIS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "ShalatGuard-Android/$currentVersionName")
            }

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                return@withContext UpdateCheckResult.UpToDate
            }
            if (responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext UpdateCheckResult.Error(
                    "Gagal memeriksa pembaruan (kode server $responseCode)."
                )
            }

            val body = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val parsedRoot = MinimalJsonParser.parseObjectOrNull(body)
                ?: return@withContext UpdateCheckResult.Error(
                    "Respons server pembaruan tidak dapat dibaca."
                )

            val releaseInfo = parseLatestReleaseJson(
                jsonBody = body,
                currentVersionName = currentVersionName,
            )
            if (releaseInfo != null) {
                UpdateCheckResult.UpdateAvailable(releaseInfo)
            } else if (parsedRoot.containsKey("tag_name")) {
                UpdateCheckResult.UpToDate
            } else {
                UpdateCheckResult.Error("Data rilis terbaru belum tersedia.")
            }
        } catch (_: Exception) {
            UpdateCheckResult.Error(
                "Gagal terhubung ke server pembaruan. Periksa koneksi internet Anda."
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Memeriksa rilis terbaru secara diam-diam di background saat aplikasi dibuka.
     * Mengembalikan [ReleaseUpdateInfo] jika ada versi lebih baru, atau `null` tanpa pesan error.
     */
    suspend fun checkForUpdateSilently(
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): ReleaseUpdateInfo? = when (val result = checkForUpdate(currentVersionName)) {
        is UpdateCheckResult.UpdateAvailable -> result.releaseInfo
        UpdateCheckResult.UpToDate,
        is UpdateCheckResult.Error,
        -> null
    }

    companion object {
        const val GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/kubukubukuku-max/adzan-blocking-app/releases/latest"

        private const val CONNECT_TIMEOUT_MILLIS = 10_000
        private const val READ_TIMEOUT_MILLIS = 10_000

        /**
         * Mem-parsing JSON respons GitHub `/releases/latest` dan membandingkannya dengan versi saat ini.
         */
        fun parseLatestReleaseJson(
            jsonBody: String,
            currentVersionName: String,
        ): ReleaseUpdateInfo? {
            if (jsonBody.isBlank()) return null

            val root = MinimalJsonParser.parseObjectOrNull(jsonBody) ?: return null

            if (root.booleanOrFalse("draft")) {
                return null
            }

            val tagName = root.stringOrEmpty("tag_name").trim()
            if (tagName.isBlank()) return null

            if (!isNewerVersion(remoteTag = tagName, currentVersion = currentVersionName)) {
                return null
            }

            val assets = root.objectListOrEmpty("assets")
            val selectedAsset = selectBestApkAsset(assets) ?: return null

            val downloadUrl = selectedAsset.stringOrEmpty("browser_download_url").trim()
            if (!isValidHttpsUrl(downloadUrl)) return null

            val apkFileName = selectedAsset.stringOrEmpty("name")
                .trim()
                .ifBlank { "shalatguard-update.apk" }
            val apkSizeBytes = selectedAsset.longOrDefault("size", -1L)
            val releaseName = root.stringOrEmpty("name").trim().ifBlank { "ShalatGuard $tagName" }
            val releaseNotes = root.stringOrEmpty("body").trim()
            val htmlUrl = root.stringOrEmpty("html_url").trim()

            return ReleaseUpdateInfo(
                tagName = tagName,
                normalizedVersion = normalizeVersionString(tagName),
                releaseName = releaseName,
                releaseNotes = releaseNotes,
                apkDownloadUrl = downloadUrl,
                apkFileName = apkFileName,
                apkSizeBytes = apkSizeBytes,
                htmlUrl = htmlUrl,
            )
        }

        /**
         * Membandingkan versi semantik (misalnya `v1.2.1` vs `1.2.0` atau `v1.10.0` vs `1.2.0`).
         * Mengembalikan `true` hanya jika [remoteTag] benar-benar lebih baru daripada [currentVersion].
         */
        fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
            val remoteParts = parseNumericVersionParts(remoteTag)
            val currentParts = parseNumericVersionParts(currentVersion)
            if (remoteParts.isEmpty() || currentParts.isEmpty()) return false

            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (index in 0 until maxLen) {
                val remoteVal = remoteParts.getOrElse(index) { 0 }
                val currentVal = currentParts.getOrElse(index) { 0 }
                if (remoteVal != currentVal) {
                    return remoteVal > currentVal
                }
            }
            return false
        }

        fun normalizeVersionString(rawVersion: String): String {
            return rawVersion.trim().removePrefix("v").removePrefix("V")
        }

        private fun parseNumericVersionParts(rawVersion: String): List<Int> {
            val cleaned = normalizeVersionString(rawVersion)
                .substringBefore('-')
                .substringBefore('+')
                .trim()
            if (cleaned.isBlank()) return emptyList()

            val tokens = cleaned.split('.')
            val parsed = mutableListOf<Int>()
            for (token in tokens) {
                val digitsOnly = token.takeWhile { it.isDigit() }
                val value = digitsOnly.toIntOrNull() ?: return emptyList()
                parsed.add(value)
            }
            return parsed
        }

        private fun selectBestApkAsset(assets: List<Map<String, Any?>>): Map<String, Any?>? {
            val apkAssets = assets.filter { asset ->
                val name = asset.stringOrEmpty("name").trim()
                val downloadUrl = asset.stringOrEmpty("browser_download_url").trim()
                name.endsWith(".apk", ignoreCase = true) && isValidHttpsUrl(downloadUrl)
            }
            if (apkAssets.isEmpty()) return null

            // Prioritaskan file release APK jika tersedia lebih dari satu aset APK.
            return apkAssets.firstOrNull {
                it.stringOrEmpty("name").contains("release", ignoreCase = true)
            } ?: apkAssets.first()
        }

        private fun isValidHttpsUrl(rawUrl: String): Boolean {
            if (rawUrl.isBlank()) return false
            return try {
                val parsed = URL(rawUrl)
                parsed.protocol.equals("https", ignoreCase = true) && parsed.host.isNotBlank()
            } catch (_: Exception) {
                false
            }
        }

        private fun Map<String, Any?>.stringOrEmpty(key: String): String =
            (this[key] as? String).orEmpty()

        private fun Map<String, Any?>.booleanOrFalse(key: String): Boolean =
            (this[key] as? Boolean) ?: false

        private fun Map<String, Any?>.longOrDefault(key: String, defaultValue: Long): Long =
            (this[key] as? Number)?.toLong() ?: defaultValue

        @Suppress("UNCHECKED_CAST")
        private fun Map<String, Any?>.objectListOrEmpty(key: String): List<Map<String, Any?>> {
            val rawList = this[key] as? List<*> ?: return emptyList()
            return rawList.mapNotNull { it as? Map<String, Any?> }
        }
    }
}

/**
 * Parser JSON ringan murni Kotlin (RFC 8259) agar parsing respons GitHub Releases
 * berjalan konsisten tanpa ketergantungan library tambahan maupun stub Android pada JVM test.
 */
private class MinimalJsonParser(private val source: String) {
    private var index: Int = 0

    private fun parseValue(): Any? {
        skipWhitespace()
        if (index >= source.length) error("Unexpected end of JSON")
        return when (val ch = source[index]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> parseLiteral("true", true)
            'f' -> parseLiteral("false", false)
            'n' -> parseLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> error("Unexpected character '$ch' at position $index")
        }
    }

    private fun parseObject(): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val map = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            index++
            return map
        }
        while (true) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue()
            map[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                '}' -> {
                    index++
                    return map
                }
                else -> error("Expected ',' or '}' at position $index")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        expect('[')
        skipWhitespace()
        val list = ArrayList<Any?>()
        if (peek() == ']') {
            index++
            return list
        }
        while (true) {
            list.add(parseValue())
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                ']' -> {
                    index++
                    return list
                }
                else -> error("Expected ',' or ']' at position $index")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val sb = StringBuilder()
        while (index < source.length) {
            val ch = source[index++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (index >= source.length) error("Unterminated escape sequence")
                    when (val esc = source[index++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (index + 4 > source.length) error("Invalid unicode escape")
                            val hex = source.substring(index, index + 4)
                            sb.append(hex.toInt(16).toChar())
                            index += 4
                        }
                        else -> error("Invalid escape '\\$esc'")
                    }
                }
                else -> sb.append(ch)
            }
        }
        error("Unterminated JSON string")
    }

    private fun parseNumber(): Number {
        val start = index
        if (peek() == '-') index++
        while (index < source.length && source[index].isDigit()) index++
        var isFloat = false
        if (peek() == '.') {
            isFloat = true
            index++
            while (index < source.length && source[index].isDigit()) index++
        }
        if (peek() == 'e' || peek() == 'E') {
            isFloat = true
            index++
            if (peek() == '+' || peek() == '-') index++
            while (index < source.length && source[index].isDigit()) index++
        }
        val token = source.substring(start, index)
        return if (isFloat) token.toDouble() else token.toLong()
    }

    private fun <T> parseLiteral(expected: String, result: T): T {
        if (!source.regionMatches(index, expected, 0, expected.length)) {
            error("Expected '$expected' at position $index")
        }
        index += expected.length
        return result
    }

    private fun expect(expected: Char) {
        if (index >= source.length || source[index] != expected) {
            error("Expected '$expected' at position $index")
        }
        index++
    }

    private fun peek(): Char? = if (index < source.length) source[index] else null

    private fun skipWhitespace() {
        while (index < source.length && source[index].isWhitespace()) {
            index++
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun parseObjectOrNull(json: String): Map<String, Any?>? = try {
            val parser = MinimalJsonParser(json)
            val result = parser.parseValue() as? Map<String, Any?>
            parser.skipWhitespace()
            if (parser.index == json.length) result else null
        } catch (_: Exception) {
            null
        }
    }
}
