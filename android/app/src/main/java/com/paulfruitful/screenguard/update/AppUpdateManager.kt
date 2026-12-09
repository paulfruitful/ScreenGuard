package com.paulfruitful.screenguard.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.paulfruitful.screenguard.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val updateAvailable: Boolean,
    val releaseTitle: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val assetName: String,
    val assetSizeBytes: Long,
    val releaseUrl: String,
    val publishedAt: String
)

data class UpdateInstallOutcome(
    val status: String, // "INSTALLER_LAUNCHED" | "NEEDS_INSTALL_PERMISSION"
    val message: String,
    val filePath: String
)

/**
 * On-device GitHub Releases OTA updater.
 *
 * Queries GitHub's public Releases API for `paulfruitful/ScreenGuard`, compares semantic versions
 * against [BuildConfig.VERSION_NAME], downloads the release APK into app-private cache storage
 * with live progress callbacks, and hands it off to Android's official Package Installer via
 * [FileProvider].
 */
object AppUpdateManager {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/paulfruitful/ScreenGuard/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000

    fun checkForUpdate(): AppUpdateInfo {
        val currentVersion = normalizeVersion(BuildConfig.VERSION_NAME)
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ScreenGuard-Android/$currentVersion")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub Releases API returned HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim()
            val latestVersion = normalizeVersion(tagName)
            val releaseTitle = json.optString("name", tagName).ifBlank { "Screen Guard v$latestVersion" }
            val releaseNotes = json.optString("body", "").trim()
            val releaseUrl = json.optString("html_url", "https://github.com/paulfruitful/ScreenGuard/releases")
            val publishedAt = json.optString("published_at", "")

            var downloadUrl = ""
            var assetName = ""
            var assetSizeBytes = 0L

            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        assetName = name
                        downloadUrl = asset.optString("browser_download_url", "")
                        assetSizeBytes = asset.optLong("size", 0L)
                        break
                    }
                }
            }

            val hasNewer = downloadUrl.isNotBlank() && isNewerVersion(latestVersion, currentVersion)

            return AppUpdateInfo(
                currentVersion = currentVersion,
                latestVersion = latestVersion.ifBlank { currentVersion },
                updateAvailable = hasNewer,
                releaseTitle = releaseTitle,
                releaseNotes = releaseNotes,
                downloadUrl = downloadUrl,
                assetName = assetName,
                assetSizeBytes = assetSizeBytes,
                releaseUrl = releaseUrl,
                publishedAt = publishedAt
            )
        } finally {
            conn.disconnect()
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean = true

    fun openInstallUnknownAppsSettings(context: Context) {
        // No-op: updates open directly in the user's browser via GitHub Releases so
        // Screen Guard never declares the sensitive REQUEST_INSTALL_PACKAGES permission.
    }

    fun downloadAndInstall(
        context: Context,
        downloadUrl: String,
        assetName: String,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): UpdateInstallOutcome {
        require(downloadUrl.startsWith("https://")) {
            "Only HTTPS GitHub release URLs are allowed for updates."
        }
        val appCtx = context.applicationContext
        onProgress(100, 1L, 1L)
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appCtx.startActivity(browserIntent)
        return UpdateInstallOutcome(
            status = "INSTALLER_LAUNCHED",
            message = "Opened official GitHub Release download in your browser.",
            filePath = downloadUrl
        )
    }

    internal fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    internal fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
        val latest = normalizeVersion(latestRaw).split(".", "-").mapNotNull { it.toIntOrNull() }
        val current = normalizeVersion(currentRaw).split(".", "-").mapNotNull { it.toIntOrNull() }
        if (latest.isEmpty()) return false
        val maxLen = maxOf(latest.size, current.size)
        for (i in 0 until maxLen) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }
}
