package com.phonemic.handy.update

import com.phonemic.handy.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val latestVersion: String,
    val downloadUrl: String,
    val releaseNotes: String,
    val isUpdateAvailable: Boolean
)

object UpdateChecker {

    suspend fun checkForUpdates(
        repo: String = BuildConfig.GITHUB_REPO,
        currentVersion: String = BuildConfig.VERSION_NAME
    ): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PhoneMicHandy/$currentVersion")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub API returned HTTP $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name").removePrefix("v").trim()
                val htmlUrl = json.optString("html_url")
                val notes = json.optString("body", "").trim()

                var apkUrl = htmlUrl
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            val candidate = asset.optString("browser_download_url")
                            if (candidate.isNotBlank()) {
                                apkUrl = candidate
                                break
                            }
                        }
                    }
                }

                ReleaseInfo(
                    latestVersion = tag.ifBlank { currentVersion },
                    downloadUrl = apkUrl,
                    releaseNotes = notes,
                    isUpdateAvailable = isNewerVersion(tag, currentVersion)
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
        val latest = parseSemver(latestRaw)
        val current = parseSemver(currentRaw)
        val maxLen = maxOf(latest.size, current.size)
        for (i in 0 until maxLen) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").substringBefore('-')
        if (clean.isEmpty()) return emptyList()
        return clean.split('.').map { it.toIntOrNull() ?: 0 }
    }
}
