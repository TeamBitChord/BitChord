/*
 * Desktop Chrome fingerprint, persistent client/web token caching, React TokenProvider
 * extraction, and Widevine permission handling adapted from Myspoti
 * (https://github.com/kota-zo/myspoti) and Revera (https://github.com/caruno-git/Revera), GPL-3.0.
 */
package com.music.bitchord.data.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.music.bitchord.auth.SpotifyBrowserFingerprint
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.web.QuietWebChromeClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

private val SPOTIFY_ORIGINS = listOf(
    "https://open.spotify.com",
    "https://accounts.spotify.com",
)

/** The token harvest may only run on Spotify's own player hosts. */
internal fun isAllowedSpotifyWebUrl(url: String?): Boolean {
    val host = runCatching { java.net.URI(url ?: return false).host?.lowercase() }.getOrNull() ?: return false
    return host == "open.spotify.com" || host == "accounts.spotify.com" || host.endsWith(".spotify.com")
}

/**
 * The bearer token & client token behind Spotify's official web player, minted
 * from the listener's signed-in session using Revera's desktop Linux Chrome
 * fingerprint, React `TokenProvider` + `/api/token` extraction, and persistent
 * on-disk token caching.
 */
object SpotifyToken {

    private const val TAG = "SpotifyToken"
    private const val BRIDGE_NAME = "BitChordSpotifyTokenBridge"
    private const val HARVEST_TIMEOUT_MS = 22_000L
    private const val DEFAULT_TOKEN_LIFETIME_MS = 3_600_000L
    private const val WEB_TOKEN_MARGIN_MS = 60_000L
    private const val CLIENT_TOKEN_MARGIN_MS = 3_600_000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val harvestMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var appContext: Context? = null

    @Volatile private var cachedAccessToken: String? = null
    @Volatile private var accessTokenExpiresAtMs = 0L
    @Volatile private var cachedClientId: String? = null
    @Volatile private var cachedAppVersion: String? = null

    @Volatile private var cachedSession: SessionInfo? = null
    @Volatile private var cachedClientToken: String? = null
    @Volatile private var clientTokenExpiresAtMs = 0L
    @Volatile private var cachedClientTokenClientId: String? = null

    private data class SessionInfo(val clientVersion: String, val deviceId: String)
    internal data class HarvestedToken(
        val token: String,
        val expiresAt: Long,
        val clientId: String?,
        val appVersion: String?,
        val isAnonymous: Boolean = false,
    )

    @Volatile private var activeSessionSpDc: String? = null

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        // Warm per-install fingerprint & device ID once.
        SpotifyBrowserFingerprint.of(app)
        SpotifyBrowserFingerprint.deviceId(app)
        loadPersistedTokens(app)
    }

    /** The desktop Linux Chrome UA shared by the WebView and direct Spotify HTTP calls. */
    fun userAgent(): String =
        appContext?.let { SpotifyBrowserFingerprint.of(it).userAgent } ?: CANVAS_UA

    /** The latest Spotify Web Player `clientVersion` (`spotify-app-version` header). */
    fun appVersion(): String? = cachedAppVersion ?: cachedSession?.clientVersion

    /** Updates the active Spotify `sp_dc` session token and invalidates any cached tokens if it changed. */
    fun setActiveSpDc(spDc: String?) {
        val cleaned = spDc?.trim()?.takeIf { it.isNotBlank() }
        if (cleaned != activeSessionSpDc) {
            activeSessionSpDc = cleaned
            invalidate()
            appContext?.let { loadPersistedTokens(it) }
        }
    }

    fun currentSpDc(): String =
        activeSessionSpDc?.takeIf { it.isNotBlank() } ?: AppSettings.spotifySpdcToken.value.trim()

    /**
     * Seeds a freshly confirmed non-anonymous token harvested directly during the
     * in-app `SpotifyLoginScreen` desktop player handoff, avoiding a second WebView boot.
     */
    internal fun seedHarvestedToken(
        spDc: String?,
        accessToken: String,
        expiresAtMs: Long,
        clientId: String?,
        appVersion: String?,
    ) {
        val cleanedSpDc = spDc?.trim()?.takeIf { it.isNotBlank() }
        if (cleanedSpDc != null) {
            activeSessionSpDc = cleanedSpDc
        }
        val effectiveExpiry = expiresAtMs.takeIf { it > System.currentTimeMillis() }
            ?: (System.currentTimeMillis() + DEFAULT_TOKEN_LIFETIME_MS)
        cachedAccessToken = accessToken
        accessTokenExpiresAtMs = effectiveExpiry
        clientId?.takeIf { it.isNotBlank() }?.let { cachedClientId = it }
        appVersion?.takeIf { it.isNotBlank() }?.let { cachedAppVersion = it }
        persistWebToken(cleanedSpDc ?: currentSpDc(), accessToken, effectiveExpiry, cachedClientId, cachedAppVersion)
        Log.d(TAG, "seeded live web token from login handoff, good until ${java.util.Date(effectiveExpiry)}")
    }

    fun invalidate() {
        cachedAccessToken = null
        accessTokenExpiresAtMs = 0L
        cachedClientId = null
        cachedClientToken = null
        clientTokenExpiresAtMs = 0L
        cachedClientTokenClientId = null
        clearPersistedWebToken()
    }

    suspend fun accessToken(): String? {
        val cookie = currentSpDc()
        if (cookie.isBlank()) return null

        val now = System.currentTimeMillis()
        cachedAccessToken?.let { if (now < accessTokenExpiresAtMs - WEB_TOKEN_MARGIN_MS) return it }

        return harvestMutex.withLock {
            val stillNow = System.currentTimeMillis()
            cachedAccessToken?.let { if (stillNow < accessTokenExpiresAtMs - WEB_TOKEN_MARGIN_MS) return@withLock it }

            val context = appContext
            if (context == null) {
                Log.w(TAG, "SpotifyToken.init was never called; no context for the harvest")
                return@withLock null
            }

            // Try disk cache once more before booting the offscreen WebView.
            loadPersistedTokens(context)
            cachedAccessToken?.let {
                if (System.currentTimeMillis() < accessTokenExpiresAtMs - WEB_TOKEN_MARGIN_MS) {
                    return@withLock it
                }
            }

            val harvested = withContext(Dispatchers.Main) { harvestViaWebView(context, cookie) }
            if (harvested == null || harvested.isAnonymous) {
                Log.w(TAG, "token harvest failed or returned anonymous")
                return@withLock null
            }

            cachedAccessToken = harvested.token
            accessTokenExpiresAtMs = harvested.expiresAt
            harvested.clientId?.takeIf { it.isNotBlank() }?.let { cachedClientId = it }
            harvested.appVersion?.takeIf { it.isNotBlank() }?.let { cachedAppVersion = it }
            persistWebToken(cookie, harvested.token, harvested.expiresAt, cachedClientId, cachedAppVersion)
            Log.d(TAG, "harvested access token, good until ${java.util.Date(harvested.expiresAt)}")
            harvested.token
        }
    }

    /**
     * Loads `open.spotify.com` in an offscreen desktop-Chrome WebView with
     * Protected Media ID (Widevine) granted and `X-Requested-With` suppressed,
     * reading the authenticated token via both `/api/token` interception and
     * Revera's React `TokenProvider.getToken()` registry lookup.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun harvestViaWebView(context: Context, cookie: String): HarvestedToken? {
        val deferred = CompletableDeferred<HarvestedToken?>()
        val fingerprint = SpotifyBrowserFingerprint.of(context)

        val cookieManager = CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setCookie("https://open.spotify.com/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
            setCookie("https://accounts.spotify.com/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
            flush()
        }

        val pageUrl = AtomicReference<String?>("https://open.spotify.com/")
        var webView: WebView? = null
        var probeRunnable: Runnable? = null

        return try {
            webView = WebView(context).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    loadWithOverviewMode = true
                    useWideViewPort = true
                }
                // Give the offscreen WebView real viewport bounds and active timers so Chromium
                // hydrates Spotify's desktop React player reliably on aggressive OEM power profiles.
                measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, 1080, 1920)
                onResume()
                resumeTimers()
                fingerprint.applyDesktopPlayerBrowser(this)
                cookieManager.setAcceptThirdPartyCookies(this, true)
                addJavascriptInterface(TokenBridge(deferred) { pageUrl.get() }, BRIDGE_NAME)

                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            this,
                            tokenHookScript(BRIDGE_NAME),
                            setOf("https://open.spotify.com"),
                        )
                    }
                }

                // Grant Protected Media ID (Widevine) so open.spotify.com boots the real
                // Web Player instead of showing "Playback disabled".
                webChromeClient = object : QuietWebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        val allowed = request.resources.filter {
                            it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                        }
                        if (allowed.isNotEmpty()) {
                            request.grant(allowed.toTypedArray())
                        } else {
                            request.deny()
                        }
                    }
                }

                val targetView = this
                val poller = object : Runnable {
                    override fun run() {
                        if (deferred.isCompleted) return
                        runCatching {
                            targetView.evaluateJavascript(tokenProviderProbeScript(BRIDGE_NAME), null)
                        }
                        mainHandler.postDelayed(this, 1_200L)
                    }
                }
                probeRunnable = poller

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                        !isAllowedSpotifyWebUrl(url)

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        pageUrl.set(url)
                        view.evaluateJavascript(tokenHookScript(BRIDGE_NAME), null)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        super.onPageFinished(view, url)
                        pageUrl.set(url)
                        view.evaluateJavascript(tokenHookScript(BRIDGE_NAME), null)
                        if (url?.startsWith("https://open.spotify.com") == true && !deferred.isCompleted) {
                            mainHandler.removeCallbacks(poller)
                            mainHandler.postDelayed(poller, 600L)
                        }
                    }
                }
                loadUrl("https://open.spotify.com/")
            }

            withTimeoutOrNull(HARVEST_TIMEOUT_MS) { deferred.await() }
        } catch (e: Exception) {
            Log.w(TAG, "token harvest threw: ${e.message}")
            null
        } finally {
            probeRunnable?.let { mainHandler.removeCallbacks(it) }
            runCatching {
                webView?.removeJavascriptInterface(BRIDGE_NAME)
                webView?.stopLoading()
                webView?.destroy()
            }
        }
    }

    /** Receives raw `/api/token` or React `TokenProvider` payloads from `open.spotify.com`. */
    private class TokenBridge(
        private val deferred: CompletableDeferred<HarvestedToken?>,
        private val pageUrl: () -> String?,
    ) {
        @JavascriptInterface
        fun onTokenPayload(payload: String?) {
            if (payload.isNullOrBlank() || deferred.isCompleted) return
            if (!isAllowedSpotifyWebUrl(pageUrl())) return
            parseTokenPayload(payload)?.let { parsed ->
                if (!parsed.isAnonymous) {
                    deferred.complete(parsed)
                }
            }
        }
    }

    internal fun parseTokenPayload(payload: String): HarvestedToken? = runCatching {
        val root = json.parseToJsonElement(payload).jsonObject
        val token = root["accessToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val anonymous = root["isAnonymous"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false
        val expiresAt = (
            root["accessTokenExpirationTimestampMs"]?.jsonPrimitive?.longOrNull
                ?: root["expiresAtMs"]?.jsonPrimitive?.longOrNull
            )?.takeIf { it > System.currentTimeMillis() }
            ?: (System.currentTimeMillis() + DEFAULT_TOKEN_LIFETIME_MS)
        val clientId = root["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val appVersion = root["appVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        HarvestedToken(
            token = token,
            expiresAt = expiresAt,
            clientId = clientId,
            appVersion = appVersion,
            isAnonymous = anonymous,
        )
    }.getOrNull()

    /**
     * Document-start / page-start fetch & XHR hook for `/api/token`, enriched with
     * `appServerConfig.clientVersion` when available.
     */
    internal fun tokenHookScript(bridgeName: String): String = """
        (function () {
          if (window.__bitchordTokenHook) return;
          window.__bitchordTokenHook = true;
          var readAppVersion = function () {
            try {
              var el = document.getElementById('appServerConfig');
              if (el && el.textContent) {
                var cfg = JSON.parse(atob(el.textContent.trim()));
                if (cfg && cfg.clientVersion) return cfg.clientVersion;
              }
            } catch (e) {}
            return null;
          };
          var report = function (body) {
            try {
              var obj = JSON.parse(body);
              if (obj && !obj.appVersion) {
                var v = readAppVersion();
                if (v) obj.appVersion = v;
              }
              $bridgeName.onTokenPayload(JSON.stringify(obj));
            } catch (e) {
              try { $bridgeName.onTokenPayload(body); } catch (e2) {}
            }
          };
          var isToken = function (u) {
            try {
              var s = String(u);
              return s.indexOf('/api/token') !== -1 || s.indexOf('/get_access_token') !== -1;
            } catch (e) { return false; }
          };
          var origFetch = window.fetch;
          if (origFetch) {
            window.fetch = function (input, init) {
              var url = (input && input.url) ? input.url : input;
              var result = origFetch.apply(this, arguments);
              if (isToken(url)) {
                try {
                  result.then(function (res) {
                    res.clone().text().then(report).catch(function () {});
                  }).catch(function () {});
                } catch (e) {}
              }
              return result;
            };
          }
          var origOpen = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function (method, url) {
            this.__bitchordUrl = url;
            return origOpen.apply(this, arguments);
          };
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.send = function () {
            var xhr = this;
            try {
              xhr.addEventListener('load', function () {
                if (isToken(xhr.__bitchordUrl)) {
                  try { report(xhr.responseText); } catch (e) {}
                }
              });
            } catch (e) {}
            return origSend.apply(this, arguments);
          };
        })();
    """.trimIndent()

    /**
     * Revera / Myspoti's React registry `TokenProvider.getToken()` probe.
     * Works even if `/api/token` completed before our fetch hook ran.
     */
    internal fun tokenProviderProbeScript(bridgeName: String): String = """
        (function () {
          if (window.__bitchordTokenProbing) return;
          window.__bitchordTokenProbing = true;
          var done = function () { window.__bitchordTokenProbing = false; };
          try {
            var host = document.getElementById('main') || document.body;
            if (!host) { done(); return; }
            var roots = [host].concat(Array.prototype.slice.call(host.querySelectorAll('*'), 0, 120));
            var platform = null;
            for (var i = 0; i < roots.length && !platform; i++) {
              var el = roots[i];
              var keys = Object.keys(el);
              var rk = null;
              for (var j = 0; j < keys.length; j++) {
                if (keys[j].indexOf('__reactContainer$') === 0) { rk = keys[j]; break; }
              }
              if (!rk) continue;
              var stack = [el[rk]];
              var steps = 0;
              while (stack.length && steps++ < 4000) {
                var f = stack.pop();
                if (!f) continue;
                var v = f.memoizedProps && f.memoizedProps.value;
                if (v && typeof v === 'object' && typeof v.getRegistry === 'function') {
                  platform = v;
                  break;
                }
                if (f.sibling) stack.push(f.sibling);
                if (f.child) stack.push(f.child);
              }
            }
            if (!platform) { done(); return; }
            var registry = platform.getRegistry();
            if (!registry || !registry._map) { done(); return; }
            var tokenKey = null;
            registry._map.forEach(function (_, k) {
              if (k && k.description === 'TokenProvider') tokenKey = k;
            });
            if (!tokenKey) { done(); return; }
            var provider = registry.resolve(tokenKey);
            if (!provider || typeof provider.getToken !== 'function') { done(); return; }
            Promise.resolve(provider.getToken()).then(function (t) {
              if (t && t.accessToken) {
                $bridgeName.onTokenPayload(JSON.stringify({
                  accessToken: t.accessToken,
                  accessTokenExpirationTimestampMs: t.accessTokenExpirationTimestampMs,
                  clientId: t.clientId || null,
                  appVersion: platform.version || null,
                  isAnonymous: !!t.isAnonymous
                }));
              }
              done();
            }).catch(done);
          } catch (e) { done(); }
        })();
    """.trimIndent()

    /**
     * Mints and caches Spotify's `Client-Token` (~14 days lifetime) using the same
     * desktop Linux Chrome UA and persistent `device_id` as the WebView, matching
     * Revera's `SpotifyHttp.mintClientToken`.
     */
    private const val DEFAULT_WEB_CLIENT_ID = "d8a5ed958d274c2e8ee717e6a4b0971d"
    private val clientTokenLock = Any()

    fun clientToken(): String? {
        val now = System.currentTimeMillis()
        val clientId = cachedClientId ?: DEFAULT_WEB_CLIENT_ID
        cachedClientToken?.let { token ->
            val sameClient = cachedClientTokenClientId.isNullOrEmpty() || cachedClientTokenClientId == clientId
            if (sameClient && now < clientTokenExpiresAtMs - CLIENT_TOKEN_MARGIN_MS) return token
        }
        return synchronized(clientTokenLock) {
            val lockedNow = System.currentTimeMillis()
            val lockedClientId = cachedClientId ?: DEFAULT_WEB_CLIENT_ID
            cachedClientToken?.let { token ->
                val sameClient = cachedClientTokenClientId.isNullOrEmpty() || cachedClientTokenClientId == lockedClientId
                if (sameClient && lockedNow < clientTokenExpiresAtMs - CLIENT_TOKEN_MARGIN_MS) return@synchronized token
            }
            mintClientTokenLocked(lockedClientId, lockedNow)
        }
    }

    private fun mintClientTokenLocked(clientId: String, now: Long): String? {

        val context = appContext
        val deviceId = context?.let { SpotifyBrowserFingerprint.deviceId(it) }
            ?: session()?.deviceId
            ?: return null
        val clientVersion = cachedAppVersion ?: session()?.clientVersion ?: return null
        val ua = userAgent()

        val payload = buildJsonObject {
            putJsonObject("client_data") {
                put("client_version", clientVersion)
                put("client_id", clientId)
                putJsonObject("js_sdk_data") {
                    put("device_brand", "unknown")
                    put("device_model", "unknown")
                    put("os", "linux")
                    put("os_version", "unknown")
                    put("device_id", deviceId)
                    put("device_type", "computer")
                }
            }
        }

        // ByteArray overload prevents OkHttp from appending "; charset=utf-8",
        // which clienttoken.spotify.com rejects with HTTP 400.
        val request = Request.Builder()
            .url("https://clienttoken.spotify.com/v1/clienttoken")
            .post(payload.toString().toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .build()

        var lastCode = -1
        val body = runCatching {
            Http.client.newCall(request).execute().use { response ->
                lastCode = response.code
                if (response.isSuccessful) response.body?.string() else null
            }
        }.onFailure { Log.w(TAG, "client-token request threw: ${it.message}") }.getOrNull()
        if (body == null) {
            Log.w(TAG, "client-token request failed, http $lastCode")
            return null
        }

        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        if (root == null) {
            Log.w(TAG, "client-token response wasn't JSON")
            return null
        }
        val responseType = root["response_type"]?.jsonPrimitive?.contentOrNull
        if (responseType != "RESPONSE_GRANTED_TOKEN_RESPONSE") {
            Log.w(TAG, "client-token request rejected: $responseType")
            return null
        }
        val granted = root["granted_token"]?.jsonObject
        val token = granted?.get("token")?.jsonPrimitive?.contentOrNull
        if (token == null) {
            Log.w(TAG, "client-token response had no granted_token.token")
            return null
        }
        val ttlSeconds = granted["expires_after_seconds"]?.jsonPrimitive?.longOrNull ?: 86_400L
        val expiresAt = now + ttlSeconds * 1000L

        cachedClientToken = token
        clientTokenExpiresAtMs = expiresAt
        cachedClientTokenClientId = clientId
        persistClientToken(deviceId, token, expiresAt, clientId)
        Log.d(TAG, "minted client token, good for ${ttlSeconds}s")
        return token
    }

    private fun session(): SessionInfo? {
        cachedSession?.let { return it }

        val request = Request.Builder()
            .url("https://open.spotify.com")
            .header("User-Agent", userAgent())
            .build()
        val (html, deviceId) = runCatching {
            Http.client.newCall(request).execute().use { response ->
                val body = response.body?.string()
                val spT = response.headers("Set-Cookie").firstNotNullOfOrNull { header ->
                    Regex("""sp_t=([^;]+)""").find(header)?.groupValues?.get(1)
                }
                body to spT
            }
        }.getOrNull() ?: (null to null)
        if (html == null) {
            Log.w(TAG, "couldn't load the web player page for session info")
            return null
        }

        val configB64 = Regex("""<script id="appServerConfig" type="text/plain">([^<]+)</script>""")
            .find(html)?.groupValues?.get(1)
        if (configB64 == null) {
            Log.w(TAG, "web player page had no appServerConfig block")
            return null
        }
        val clientVersion = runCatching {
            val configJson = String(Base64.getDecoder().decode(configB64), Charsets.UTF_8)
            json.parseToJsonElement(configJson).jsonObject["clientVersion"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        if (clientVersion == null) {
            Log.w(TAG, "appServerConfig had no clientVersion")
            return null
        }

        cachedAppVersion = clientVersion
        val stableDeviceId = appContext?.let { SpotifyBrowserFingerprint.deviceId(it) }
            ?: deviceId
            ?: java.util.UUID.randomUUID().toString()
        val session = SessionInfo(clientVersion, stableDeviceId)
        cachedSession = session
        return session
    }

    // ---- Disk token cache (matches Revera's ClientTokenStore) ----

    private fun spDcHash(spDc: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(spDc.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun webTokenFile(context: Context): File = File(context.filesDir, "spotify/web-token.json")
    private fun clientTokenFile(context: Context): File = File(context.filesDir, "spotify/client-token.json")

    private fun loadPersistedTokens(context: Context) {
        val now = System.currentTimeMillis()
        val spDc = currentSpDc()
        if (spDc.isNotBlank() && cachedAccessToken == null) {
            runCatching {
                val raw = webTokenFile(context).takeIf { it.exists() }?.readText() ?: return@runCatching
                val o = json.parseToJsonElement(raw).jsonObject
                if (o["spDcHash"]?.jsonPrimitive?.contentOrNull != spDcHash(spDc)) return@runCatching
                val exp = o["expiresAtMs"]?.jsonPrimitive?.longOrNull ?: return@runCatching
                if (exp - now <= WEB_TOKEN_MARGIN_MS * 2) return@runCatching
                val access = o["accessToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@runCatching
                cachedAccessToken = access
                accessTokenExpiresAtMs = exp
                o["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { cachedClientId = it }
                o["appVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { cachedAppVersion = it }
            }
        }
        if (cachedClientToken == null) {
            runCatching {
                val raw = clientTokenFile(context).takeIf { it.exists() }?.readText() ?: return@runCatching
                val o = json.parseToJsonElement(raw).jsonObject
                val devId = SpotifyBrowserFingerprint.deviceId(context)
                if (o["deviceId"]?.jsonPrimitive?.contentOrNull != devId) return@runCatching
                val exp = o["expiresAtMs"]?.jsonPrimitive?.longOrNull ?: return@runCatching
                if (exp - now <= CLIENT_TOKEN_MARGIN_MS) return@runCatching
                val token = o["token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@runCatching
                cachedClientToken = token
                clientTokenExpiresAtMs = exp
                cachedClientTokenClientId = o["clientId"]?.jsonPrimitive?.contentOrNull
            }
        }
    }

    private fun persistWebToken(
        spDc: String,
        accessToken: String,
        expiresAtMs: Long,
        clientId: String?,
        appVersion: String?,
    ) {
        val context = appContext ?: return
        if (spDc.isBlank()) return
        runCatching {
            val f = webTokenFile(context)
            f.parentFile?.mkdirs()
            val payload = buildJsonObject {
                put("spDcHash", spDcHash(spDc))
                put("accessToken", accessToken)
                put("expiresAtMs", expiresAtMs)
                clientId?.let { put("clientId", it) }
                appVersion?.let { put("appVersion", it) }
            }.toString()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(f)) {
                f.writeText(payload)
                tmp.delete()
            }
        }
    }

    private fun clearPersistedWebToken() {
        val context = appContext ?: return
        runCatching { webTokenFile(context).delete() }
    }

    private fun persistClientToken(
        deviceId: String,
        token: String,
        expiresAtMs: Long,
        clientId: String,
    ) {
        val context = appContext ?: return
        runCatching {
            val f = clientTokenFile(context)
            f.parentFile?.mkdirs()
            val payload = buildJsonObject {
                put("deviceId", deviceId)
                put("token", token)
                put("expiresAtMs", expiresAtMs)
                put("clientId", clientId)
            }.toString()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(f)) {
                f.writeText(payload)
                tmp.delete()
            }
        }
    }
}
