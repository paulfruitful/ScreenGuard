package com.paulfruitful.screenguard.protection

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock

/**
 * Enforces that high-risk social/messaging apps (Reddit, X, Telegram) and all web browsers
 * (Chrome, Firefox, Edge, Brave, Opera, Samsung Internet, DuckDuckGo, and any dynamically
 * installed browser handling HTTPS intents) can NEVER be added to `excludedPackages`.
 */
object ProtectedAppPolicy {

    private const val BROWSER_CACHE_TTL_MS = 60_000L

    private val NON_EXCLUDABLE_PACKAGES = setOf(
        // Reddit (official + popular third-party clients)
        "com.reddit.frontpage",
        "com.andrewshu.android.reddit",
        "ml.docilealligator.infinityforreddit",
        "com.rubenmayayo.reddit",
        "free.reddit.news",
        "reddit.news",
        "com.laurencedawson.reddit_sync",
        "com.laurencedawson.reddit_sync.pro",
        "com.onelouder.baconreader",
        // X (Twitter)
        "com.twitter.android",
        "com.twitter.android.lite",
        // Telegram (official + popular clients)
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "org.telegram.plus",
        "tw.nekomimi.nekogram",
        "nekox.messenger",
        // Chrome & major browsers
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.opera.gx",
        "com.opera.touch",
        "com.brave.browser",
        "com.duckduckgo.mobile.android",
        "com.sec.android.app.sbrowser",
        "com.UCMobile.intl",
        "com.kiwibrowser.browser",
        "com.vivaldi.browser",
        "com.yandex.browser",
        "org.torproject.torbrowser",
        "com.mi.globalbrowser",
        "com.android.browser",
        "com.heytap.browser",
        "com.vivo.browser",
        "com.huawei.browser",
        "mark.via.gp",
        "acr.browser.barebones",
        "com.cloudmosa.puffinFree",
        "com.ecosia.android",
        "com.qwant.liberty",
        "com.naver.whale",
        "com.soulbrowser.app",
        "com.alohamobile.browser"
    )

    private val lock = Any()

    @Volatile
    private var cachedInstalledBrowsers: Set<String> = emptySet()

    @Volatile
    private var browserCacheUpdatedAtMs: Long = 0L

    fun isNonExcludable(context: Context?, packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg in NON_EXCLUDABLE_PACKAGES) return true
        if (pkg.contains("browser") || pkg.contains(".chrome")) return true
        if (context != null && pkg in getInstalledBrowserPackages(context)) return true
        return false
    }

    fun filterAllowedExclusions(context: Context?, packages: Set<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        return packages.filterNot { isNonExcludable(context, it) }.toSet()
    }

    fun getInstalledBrowserPackages(context: Context): Set<String> {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedInstalledBrowsers
        if (cached.isNotEmpty() && (now - browserCacheUpdatedAtMs) < BROWSER_CACHE_TTL_MS) {
            return cached
        }
        return synchronized(lock) {
            val nowInner = SystemClock.elapsedRealtime()
            if (cachedInstalledBrowsers.isNotEmpty() && (nowInner - browserCacheUpdatedAtMs) < BROWSER_CACHE_TTL_MS) {
                return@synchronized cachedInstalledBrowsers
            }
            val resolved = queryBrowserPackagesInternal(context)
            cachedInstalledBrowsers = resolved
            browserCacheUpdatedAtMs = nowInner
            resolved
        }
    }

    private fun queryBrowserPackagesInternal(context: Context): Set<String> {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            resolveInfos.mapNotNull { it.activityInfo?.packageName?.trim()?.lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
