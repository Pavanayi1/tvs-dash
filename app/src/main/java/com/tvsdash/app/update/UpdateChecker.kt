package com.tvsdash.app.update

import com.tvsdash.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the app's own GitHub repo for a newer release and, if there is one,
 * hands back the changelog and the APK to install.
 *
 * Design notes:
 *  - The repo is **public**, so the GitHub Releases API is reachable with no
 *    token (60 req/hr/IP, plenty for an occasional launch check). We never
 *    embed a token — that would ship a secret in the APK.
 *  - versionCode is days-since-epoch (see app/build.gradle.kts), so it's
 *    monotonic. The CI names each release asset `tvs-dash-<versionCode>.apk`;
 *    we read that number and only offer the update when it's higher than the
 *    installed [BuildConfig.VERSION_CODE].
 *  - Everything is best-effort: no network, rate-limited, or malformed JSON all
 *    just mean "no update offered", never a crash.
 */
object UpdateChecker {
    const val OWNER = "Pavanayi1"
    const val REPO = "tvs-dash"
    private const val LATEST = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    data class Update(
        val versionCode: Int,
        /** Human tag, e.g. "v0.2.0". */
        val tag: String,
        /** Release body = the changelog shown to the rider. */
        val notes: String,
        /** Direct download URL of the APK asset. */
        val apkUrl: String,
        val sizeBytes: Long,
    )

    /** Null = already up to date, or the check couldn't run. Safe to call on any launch. */
    suspend fun fetchLatest(currentVersionCode: Int = BuildConfig.VERSION_CODE): Update? =
        withContext(Dispatchers.IO) {
            try {
                val body = httpGet(LATEST) ?: return@withContext null
                val o = JSONObject(body)
                if (o.optBoolean("draft") || o.optBoolean("prerelease")) return@withContext null
                val tag = o.optString("tag_name")
                val notes = o.optString("body").ifBlank { "Bug fixes and improvements." }
                val assets = o.optJSONArray("assets") ?: return@withContext null
                for (k in 0 until assets.length()) {
                    val a = assets.getJSONObject(k)
                    val name = a.optString("name")
                    if (!name.endsWith(".apk", ignoreCase = true)) continue
                    val vc = Regex("(\\d{4,})").find(name)?.value?.toIntOrNull() ?: 0
                    val url = a.optString("browser_download_url")
                    if (url.isBlank() || vc <= currentVersionCode) return@withContext null
                    return@withContext Update(vc, tag, notes, url, a.optLong("size"))
                }
                null
            } catch (e: Exception) {
                null
            }
        }

    private fun httpGet(url: String): String? {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            // Generic client id only — never the user's name/email.
            setRequestProperty("User-Agent", "tvs-dash-app")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        return try {
            if (c.responseCode != 200) null
            else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
