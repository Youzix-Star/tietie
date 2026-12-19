package io.github.youzixstar.tietie

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class UpdateInfo(
    val version: String,
    val notes: String,
    val releaseUrl: String,
)

/**
 * Checks the latest GitHub Release of this repository and compares its tag
 * with the installed version. Only reads public release metadata; the actual
 * download always happens on GitHub via the release link.
 */
object UpdateChecker {
    private const val LATEST_RELEASE =
        "https://api.github.com/repos/Youzix-Star/tietie/releases/latest"
    private const val RELEASES_FALLBACK =
        "https://github.com/Youzix-Star/tietie/releases/latest"
    private const val TIMEOUT_MS = 8_000

    /** Returns the newer release, or null when already up to date / check failed. */
    suspend fun check(): UpdateInfo? = checkResult().getOrNull()

    suspend fun checkResult(): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching { fetchLatest() }
    }

    private fun fetchLatest(): UpdateInfo? {
        val connection = (URL(LATEST_RELEASE).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TieTie/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = connection.responseCode
            if (code == 404) return null
            if (code !in 200..299) throw IOException("GitHub 返回 $code")
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").removePrefix("v").trim()
            if (tag.isBlank() || !isNewer(tag, BuildConfig.VERSION_NAME)) return null
            return UpdateInfo(
                version = tag,
                notes = json.optString("body").trim(),
                releaseUrl = json.optString("html_url").ifBlank { RELEASES_FALLBACK },
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(Regex("[^0-9]+")).filter { it.isNotBlank() }.mapNotNull { it.toIntOrNull() }
        val b = current.split(Regex("[^0-9]+")).filter { it.isNotBlank() }.mapNotNull { it.toIntOrNull() }
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
