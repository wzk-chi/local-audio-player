package com.localaudio.player.data.update

import com.localaudio.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class GitHubRelease(
    val version: String,
    val releaseUrl: String,
)

class GitHubReleaseRepository {
    suspend fun latestRelease(): Result<GitHubRelease> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL(LATEST_RELEASE_API_URL).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = NETWORK_TIMEOUT_MS
                connection.readTimeout = NETWORK_TIMEOUT_MS
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "LocalAudio/${BuildConfig.VERSION_NAME}")
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("GitHub 返回 HTTP $responseCode")
                }
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                GitHubRelease(
                    version = json.optString("tag_name").trim().takeIf { it.isNotEmpty() }
                        ?: throw IOException("GitHub 返回的版本号为空"),
                    releaseUrl = json.optString("html_url").trim().takeIf { it.isNotEmpty() }
                        ?: throw IOException("GitHub 返回的发布页地址为空"),
                )
            } finally {
                connection.disconnect()
            }
        }
    }

    companion object {
        const val REPOSITORY_URL = "https://github.com/wzk-chi/local-audio-player"
        private const val LATEST_RELEASE_API_URL =
            "https://api.github.com/repos/wzk-chi/local-audio-player/releases/latest"
        private const val NETWORK_TIMEOUT_MS = 10_000

        fun isNewerVersion(latestVersion: String, currentVersion: String): Boolean {
            val latest = parseVersion(latestVersion) ?: return false
            val current = parseVersion(currentVersion) ?: return false
            val size = maxOf(latest.size, current.size)
            repeat(size) { index ->
                val latestPart = latest.getOrElse(index) { 0 }
                val currentPart = current.getOrElse(index) { 0 }
                if (latestPart != currentPart) return latestPart > currentPart
            }
            return false
        }

        private fun parseVersion(value: String): List<Int>? = value
            .trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .split('.')
            .takeIf { it.isNotEmpty() && it.all(String::isNotEmpty) }
            ?.map { it.toIntOrNull() ?: return null }
    }
}
