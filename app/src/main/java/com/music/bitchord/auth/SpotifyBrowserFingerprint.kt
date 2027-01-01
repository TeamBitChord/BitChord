/*
 * Adapted from Myspoti (https://github.com/kota-zo/myspoti) and
 * Revera (https://github.com/caruno-git/Revera), GPL-3.0.
 */
package com.music.bitchord.auth

import android.content.Context
import android.os.Build
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * Per-install browser identity derived from the device's real Android WebView
 * Chromium version, matching Revera / Myspoti's `Fingerprint`.
 *
 * Keeping the desktop WebView, the offscreen token harvester, and all direct
 * `SpotifyApi` / `clienttoken.spotify.com` HTTP calls on the exact same
 * reduced desktop Chrome user agent and client hints prevents fingerprint
 * mismatches between the page and native HTTP requests.
 */
internal data class SpotifyBrowserFingerprint(
    val major: Int,
    val build: Int,
    val patch: Int,
    val kernel: String,
) {
    val userAgent: String
        get() = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 Safari/537.36"

    val fullVersion: String
        get() = "$major.0.$build.$patch"

    val brands: List<Brand>
        get() = brandsOf(major, fullVersion)

    val secChUa: String
        get() = brands.joinToString(", ") { "\"${it.name}\";v=\"${it.major}\"" }

    data class Brand(val name: String, val major: String, val fullVersion: String)
    data class Draw(val lag: Int, val patch: Int, val kernel: String)

    /** Configures [webView] as the desktop Linux Chrome browser expected by `open.spotify.com`. */
    fun applyDesktopPlayerBrowser(webView: WebView) {
        val settings = webView.settings
        settings.userAgentString = userAgent
        suppressRequestedWithHeader(settings)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            val brandVersions = brands.map {
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(it.name)
                    .setMajorVersion(it.major)
                    .setFullVersion(it.fullVersion)
                    .build()
            }
            runCatching {
                WebSettingsCompat.setUserAgentMetadata(
                    settings,
                    UserAgentMetadata.Builder()
                        .setBrandVersionList(brandVersions)
                        .setFullVersion(fullVersion)
                        .setPlatform("Linux")
                        .setPlatformVersion(kernel)
                        .setArchitecture("x86")
                        .setBitness(64)
                        .setMobile(false)
                        .setModel("")
                        .setWow64(false)
                        .build(),
                )
            }
        }
    }

    companion object {
        const val BACK_RELEASES = 2
        const val BUILDS_PER_MAJOR = 55
        private const val FALLBACK_ENGINE = "143.0.7499.0"
        private val CHROME_VERSION_RE = Regex("Chrome/([0-9.]+)")

        val KERNELS = listOf("6.8.0", "6.7.2", "6.6.9", "6.5.7", "6.9.1", "6.4.12")

        // Chromium's GREASE brand table (components/embedder_support/user_agent_utils.cc).
        private val GREASE_CHARS = listOf(" ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_")
        private val GREASE_VERSIONS = listOf("8", "99", "24")
        private val ORDERS = listOf(
            intArrayOf(0, 1, 2), intArrayOf(0, 2, 1), intArrayOf(1, 0, 2),
            intArrayOf(1, 2, 0), intArrayOf(2, 0, 1), intArrayOf(2, 1, 0),
        )

        @Volatile
        private var cachedFingerprint: SpotifyBrowserFingerprint? = null

        @Volatile
        private var cachedDeviceId: String? = null

        fun brandsOf(major: Int, fullVersion: String): List<Brand> {
            val greaseVersion = GREASE_VERSIONS[major % GREASE_VERSIONS.size]
            val grease = Brand(
                "Not${GREASE_CHARS[major % GREASE_CHARS.size]}A${GREASE_CHARS[(major + 1) % GREASE_CHARS.size]}Brand",
                greaseVersion,
                "$greaseVersion.0.0.0",
            )
            val order = ORDERS[major % ORDERS.size]
            val out = arrayOfNulls<Brand>(3)
            out[order[0]] = grease
            out[order[1]] = Brand("Chromium", "$major", fullVersion)
            out[order[2]] = Brand("Google Chrome", "$major", fullVersion)
            return out.map { it!! }
        }

        fun parseEngine(version: String?): Triple<Int, Int, Int>? {
            val parts = version?.trim()?.split('.')?.map { it.toIntOrNull() } ?: return null
            if (parts.size != 4 || parts.any { it == null }) return null
            val (major, _, build, patch) = parts.map { it!! }
            return if (major in 100..300 && build > 0) Triple(major, build, patch) else null
        }

        fun draw(random: Random = Random.Default) = Draw(
            lag = random.nextInt(0, BACK_RELEASES + 1),
            patch = random.nextInt(1, 200),
            kernel = KERNELS[random.nextInt(KERNELS.size)],
        )

        fun resolve(engineVersion: String?, draw: Draw): SpotifyBrowserFingerprint {
            val (engineMajor, engineBuild, enginePatch) =
                parseEngine(engineVersion) ?: parseEngine(FALLBACK_ENGINE)!!
            val lag = draw.lag.coerceIn(0, BACK_RELEASES)
            return if (lag == 0) {
                SpotifyBrowserFingerprint(engineMajor, engineBuild, enginePatch, draw.kernel)
            } else {
                SpotifyBrowserFingerprint(
                    engineMajor - lag,
                    engineBuild - lag * BUILDS_PER_MAJOR,
                    draw.patch,
                    draw.kernel,
                )
            }
        }

        fun drawFrom(json: JSONObject, engineVersion: String?): Draw? {
            val kernel = json.optString("kernel").takeIf { it in KERNELS } ?: return null
            val patch = json.optInt("patch", 0).takeIf { it > 0 } ?: return null
            if (json.has("lag")) {
                return Draw(json.optInt("lag", 0).coerceIn(0, BACK_RELEASES), patch, kernel)
            }
            val major = json.optInt("major", 0).takeIf { it > 0 } ?: return null
            val engineMajor = (parseEngine(engineVersion) ?: parseEngine(FALLBACK_ENGINE)!!).first
            return Draw((engineMajor - major).coerceIn(0, BACK_RELEASES), patch, kernel)
        }

        fun of(context: Context): SpotifyBrowserFingerprint {
            cachedFingerprint?.let { return it }
            val app = context.applicationContext
            val engine = runCatching {
                WebViewCompat.getCurrentWebViewPackage(app)?.versionName
            }.getOrNull()
            val file = File(app.filesDir, "spotify/browser.json")
            val json = runCatching { JSONObject(file.readText()) }.getOrNull()
            val saved = json?.let { runCatching { drawFrom(it, engine) }.getOrNull() }
            val draw = saved ?: draw()
            if (saved == null || json?.has("lag") != true) {
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeText(
                        JSONObject()
                            .put("lag", draw.lag)
                            .put("patch", draw.patch)
                            .put("kernel", draw.kernel)
                            .toString(),
                    )
                }
            }
            // Match the WebView's real major version so UA and underlying TLS/HTTP2 stack agree.
            return resolve(engine, draw.copy(lag = 0)).also { cachedFingerprint = it }
        }

        /**
         * Stable per-install `device_id` for `clienttoken.spotify.com`, kept on disk so
         * Spotify does not see a brand-new device on every launch.
         */
        fun deviceId(context: Context): String {
            cachedDeviceId?.let { return it }
            val file = File(context.applicationContext.filesDir, "spotify/device-id")
            val existing = runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (existing != null) {
                cachedDeviceId = existing
                return existing
            }
            val fresh = UUID.randomUUID().toString()
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(fresh)
            }
            cachedDeviceId = fresh
            return fresh
        }

        /** Suppresses WebView's `X-Requested-With: <packageName>` header for every origin. */
        fun suppressRequestedWithHeader(settings: WebSettings): Boolean {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                return false
            }
            return runCatching {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
                true
            }.getOrDefault(false)
        }

        /**
         * Configures [webView] as mobile Android Chrome for `accounts.spotify.com` sign-in pages,
         * matching Revera's `configureLoginBrowser()`.
         */
        fun applyMobileLoginBrowser(context: Context, webView: WebView) {
            val settings = webView.settings
            val mobileUa = runCatching {
                WebSettings.getDefaultUserAgent(context)
                    .replace("; wv", "")
                    .replace(" Version/4.0", "")
            }.getOrElse { browserUserAgent(settings.userAgentString) }
            settings.userAgentString = mobileUa
            suppressRequestedWithHeader(settings)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                val full = CHROME_VERSION_RE.find(mobileUa)?.groupValues?.get(1) ?: "143.0.0.0"
                val major = full.substringBefore('.')
                val brands = listOf("Chromium", "Google Chrome").map { brandName ->
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(brandName)
                        .setMajorVersion(major)
                        .setFullVersion(full)
                        .build()
                }
                runCatching {
                    WebSettingsCompat.setUserAgentMetadata(
                        settings,
                        UserAgentMetadata.Builder()
                            .setBrandVersionList(brands)
                            .setFullVersion(full)
                            .setPlatform("Android")
                            .setPlatformVersion(Build.VERSION.RELEASE ?: "")
                            .setArchitecture("arm")
                            .setBitness(64)
                            .setMobile(true)
                            .setModel(Build.MODEL ?: "")
                            .setWow64(false)
                            .build(),
                    )
                }
            }
        }
    }
}
