/*
 * Two-phase mobile-login -> desktop-player browser handoff, email-code transport,
 * blank-page probing, and Widevine permission handling adapted from Myspoti
 * (https://github.com/kota-zo/myspoti) and Revera (https://github.com/caruno-git/Revera), GPL-3.0.
 */
package com.music.bitchord.auth

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.canvas.SpotifyToken
import com.music.bitchord.data.web.QuietWebChromeClient

private const val TAG = "SpotifyLoginScreen"
private const val LOGIN_URL =
    "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
private const val PLAYER_URL = "https://open.spotify.com/"
private const val PLAYER_HOST = "open.spotify.com"
private const val LOGIN_TOKEN_BRIDGE = "BitChordSpotifyLoginToken"

private val SPOTIFY_COOKIE_URLS = listOf(
    "https://open.spotify.com",
    "https://accounts.spotify.com",
    "https://www.spotify.com",
    "https://spotify.com",
)

private val LOGIN_HOST_SUFFIXES = listOf(
    "spotify.com", "spotify.net", "scdn.co", "google.com", "gstatic.com", "facebook.com", "apple.com",
)

private fun hostMatches(uri: Uri?, suffixes: List<String>): Boolean {
    if (uri?.scheme != "https") return false
    val host = uri.host?.lowercase() ?: return false
    return suffixes.any { host == it || host.endsWith(".$it") }
}

private fun isLoginHost(uri: Uri?) = hostMatches(uri, LOGIN_HOST_SUFFIXES)

private fun readSpDcCookie(): String? {
    val cookies = CookieManager.getInstance()
    val sources = listOf("https://open.spotify.com", "https://accounts.spotify.com", "https://spotify.com")
    for (url in sources) {
        val raw = cookies.getCookie(url) ?: continue
        val token = raw.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("sp_dc=") }
            ?.substringAfter("=")
            ?.takeIf { it.isNotBlank() }
        if (token != null) return token
    }
    return null
}

/**
 * Signs the login WebView out of Spotify. Only Spotify's cookies and WebStorage
 * are cleared so unrelated WebView integrations (e.g. Discord) remain intact.
 */
fun clearSpotifyWebSession() {
    val cookies = CookieManager.getInstance()
    for (url in SPOTIFY_COOKIE_URLS) {
        val names = cookies.getCookie(url)?.split(";")
            ?.map { it.substringBefore("=").trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (name in names) {
            val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
            cookies.setCookie(url, expired)
            cookies.setCookie(url, "$expired; Domain=.spotify.com")
        }
    }
    cookies.flush()
    runCatching {
        val storage = WebStorage.getInstance()
        SPOTIFY_COOKIE_URLS.forEach { storage.deleteOrigin(it) }
    }
}

/**
 * In-app Spotify sign-in powered by Revera's two-phase browser architecture:
 *
 * 1. **Mobile Login Browser (`accounts.spotify.com`):** presents mobile Android Chrome
 *    UA + Client Hints + suppressed `X-Requested-With`, and routes `/login/code/send`
 *    & `/login/code/verify` through [SpotifyLoginTransport] (Android 14+ `HttpEngine`
 *    or OkHttp) so Spotify's email-code flow never fails with HTTP 400.
 * 2. **Desktop Player Handoff (`open.spotify.com`):** the instant sign-in redirects to
 *    `open.spotify.com`, immediately veils the WebView (`alpha = 0f`), switches to
 *    desktop Linux Chrome UA + Client Hints ([SpotifyBrowserFingerprint]), grants
 *    `RESOURCE_PROTECTED_MEDIA_ID` (Widevine) so Spotify never shows "Playback disabled",
 *    reloads `https://open.spotify.com/`, confirms a real non-anonymous token directly
 *    from the page (`TokenProvider.getToken()` / `/api/token`), seeds [SpotifyToken],
 *    flushes cookies, and invokes [onConnected].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SpotifyLoginScreen(
    onConnected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var loadState by remember { mutableStateOf(SpotifyLoginLoad.LOADING) }
    var retryTrigger by remember { mutableStateOf(0) }

    DisposableEffect(Unit) {
        onDispose {
            mainHandler.removeCallbacksAndMessages(null)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF121212)),
    ) {
        androidx.compose.runtime.key(retryTrigger) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                val fingerprint = SpotifyBrowserFingerprint.of(context)

                var mobileLoginBrowser = true
                var completed = false
                var loginProbes = 0
                var loginReloaded = false
                var anonymousRecoveryCount = 0

                lateinit var hostView: WebView

                fun updateLoadState(next: SpotifyLoginLoad) {
                    loadState = next
                    hostView.alpha = if (next == SpotifyLoginLoad.SHOWN) 1f else 0f
                }

                val loginTimeout = Runnable {
                    if (loadState != SpotifyLoginLoad.LOADING) return@Runnable
                    hostView.evaluateJavascript(SpotifyLoginLoad.PAINT_JS) { answer ->
                        if (loadState != SpotifyLoginLoad.LOADING) return@evaluateJavascript
                        if (SpotifyLoginLoad.painted(answer) && SpotifyLoginLoad.isLoginUrl(hostView.url)) {
                            updateLoadState(SpotifyLoginLoad.SHOWN)
                        } else {
                            Log.w(TAG, "login page timed out with no content")
                            runCatching { hostView.stopLoading() }
                            updateLoadState(SpotifyLoginLoad.FAILED)
                        }
                    }
                }

                val loginProbe = object : Runnable {
                    override fun run() {
                        if (loadState != SpotifyLoginLoad.LOADING) return
                        hostView.evaluateJavascript(SpotifyLoginLoad.PAINT_JS) { answer ->
                            if (loadState != SpotifyLoginLoad.LOADING) return@evaluateJavascript
                            if (SpotifyLoginLoad.painted(answer)) {
                                mainHandler.removeCallbacks(loginTimeout)
                                updateLoadState(SpotifyLoginLoad.SHOWN)
                                return@evaluateJavascript
                            }
                            when (SpotifyLoginLoad.blank(++loginProbes, loginReloaded)) {
                                SpotifyLoginLoad.Blank.WAIT ->
                                    mainHandler.postDelayed(this, SpotifyLoginLoad.PROBE_EVERY_MS)
                                SpotifyLoginLoad.Blank.RELOAD -> {
                                    Log.d(TAG, "login page blank after finish; reloading once")
                                    loginReloaded = true
                                    loginProbes = 0
                                    hostView.loadUrl(LOGIN_URL)
                                }
                                SpotifyLoginLoad.Blank.FAIL -> {
                                    Log.w(TAG, "login page stayed blank after reload")
                                    mainHandler.removeCallbacks(loginTimeout)
                                    runCatching { hostView.stopLoading() }
                                    updateLoadState(SpotifyLoginLoad.FAILED)
                                }
                            }
                        }
                    }
                }

                val tokenProbe = object : Runnable {
                    override fun run() {
                        if (completed || loadState != SpotifyLoginLoad.HANDOFF) return
                        runCatching {
                            hostView.evaluateJavascript(
                                SpotifyToken.tokenProviderProbeScript(LOGIN_TOKEN_BRIDGE),
                                null,
                            )
                        }
                        mainHandler.postDelayed(this, 1_000L)
                    }
                }

                val handoffTimeout = Runnable {
                    if (completed || loadState != SpotifyLoginLoad.HANDOFF) return@Runnable
                    mainHandler.removeCallbacks(tokenProbe)
                    CookieManager.getInstance().flush()
                    val spDc = readSpDcCookie()
                    if (!spDc.isNullOrBlank()) {
                        // Cookie exists even if desktop player was slow to boot — let SpotifyToken finish.
                        completed = true
                        Log.d(TAG, "handoff timeout fallback: completing with sp_dc cookie")
                        onConnected(spDc)
                    } else {
                        Log.w(TAG, "handoff timed out with no session; restoring login page")
                        mobileLoginBrowser = true
                        SpotifyBrowserFingerprint.applyMobileLoginBrowser(context, hostView)
                        loginProbes = 0
                        loginReloaded = false
                        updateLoadState(SpotifyLoginLoad.LOADING)
                        mainHandler.removeCallbacks(loginTimeout)
                        mainHandler.postDelayed(loginTimeout, SpotifyLoginLoad.TIMEOUT_MS)
                        hostView.loadUrl(LOGIN_URL)
                    }
                }

                fun beginLoginLoad(clean: Boolean) {
                    mainHandler.removeCallbacks(loginProbe)
                    mainHandler.removeCallbacks(loginTimeout)
                    mainHandler.removeCallbacks(tokenProbe)
                    mainHandler.removeCallbacks(handoffTimeout)
                    mobileLoginBrowser = true
                    loginProbes = 0
                    loginReloaded = false
                    SpotifyBrowserFingerprint.applyMobileLoginBrowser(context, hostView)
                    updateLoadState(SpotifyLoginLoad.LOADING)
                    mainHandler.postDelayed(loginTimeout, SpotifyLoginLoad.TIMEOUT_MS)
                    if (clean) {
                        clearSpotifyWebSession()
                        hostView.clearCache(true)
                    }
                    hostView.loadUrl(LOGIN_URL)
                }

                fun startDesktopHandoff(view: WebView) {
                    mainHandler.removeCallbacks(loginProbe)
                    mainHandler.removeCallbacks(loginTimeout)
                    CookieManager.getInstance().flush()
                    mobileLoginBrowser = false
                    fingerprint.applyDesktopPlayerBrowser(view)
                    updateLoadState(SpotifyLoginLoad.HANDOFF)
                    mainHandler.removeCallbacks(handoffTimeout)
                    mainHandler.postDelayed(handoffTimeout, SpotifyLoginLoad.HANDOFF_TIMEOUT_MS)
                    view.stopLoading()
                    view.loadUrl(PLAYER_URL)
                }

                val bridge = object {
                    @JavascriptInterface
                    fun onTokenPayload(payload: String?) {
                        if (completed || payload.isNullOrBlank()) return
                        val parsed = SpotifyToken.parseTokenPayload(payload) ?: return
                        mainHandler.post {
                            if (completed) return@post
                            if (parsed.isAnonymous) {
                                // Only bounce back if we have no sp_dc cookie either (user didn't finish sign-in).
                                CookieManager.getInstance().flush()
                                if (readSpDcCookie() == null && anonymousRecoveryCount < 2) {
                                    anonymousRecoveryCount++
                                    Log.d(TAG, "open.spotify.com yielded anonymous token; restoring sign-in")
                                    beginLoginLoad(clean = false)
                                }
                                return@post
                            }
                            CookieManager.getInstance().flush()
                            val spDc = readSpDcCookie()
                            if (spDc.isNullOrBlank()) {
                                // Keep polling briefly for sp_dc cookie sync.
                                return@post
                            }
                            completed = true
                            mainHandler.removeCallbacks(tokenProbe)
                            mainHandler.removeCallbacks(handoffTimeout)
                            mainHandler.removeCallbacks(loginProbe)
                            mainHandler.removeCallbacks(loginTimeout)
                            SpotifyToken.seedHarvestedToken(
                                spDc = spDc,
                                accessToken = parsed.token,
                                expiresAtMs = parsed.expiresAt,
                                clientId = parsed.clientId,
                                appVersion = parsed.appVersion,
                            )
                            onConnected(spDc)
                        }
                    }
                }

                WebView(context).apply {
                    hostView = this
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                        loadWithOverviewMode = true
                        useWideViewPort = true
                    }
                    setBackgroundColor(0xFF121212.toInt())
                    alpha = 0f

                    // Phase 1: Mobile Android Chrome identity + Revera email-code native transport.
                    SpotifyBrowserFingerprint.applyMobileLoginBrowser(context, this)
                    SpotifyLoginTransport(this).install()
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        runCatching {
                            WebViewCompat.addDocumentStartJavaScript(
                                this,
                                SpotifyToken.tokenHookScript(LOGIN_TOKEN_BRIDGE),
                                setOf("https://open.spotify.com"),
                            )
                        }
                    }

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    addJavascriptInterface(bridge, LOGIN_TOKEN_BRIDGE)

                    // Grant Protected Media ID (Widevine) so open.spotify.com never refuses playback.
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

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean = !isLoginHost(request.url)

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            if (url == null || completed) return
                            if (mobileLoginBrowser && SpotifyLoginLoad.isPlayerUrl(url)) {
                                startDesktopHandoff(view)
                                return
                            }
                            if (SpotifyLoginLoad.isLoginUrl(url)) {
                                if (!mobileLoginBrowser) {
                                    mobileLoginBrowser = true
                                    SpotifyBrowserFingerprint.applyMobileLoginBrowser(context, view)
                                }
                                mainHandler.removeCallbacks(tokenProbe)
                                mainHandler.removeCallbacks(handoffTimeout)
                                if (loadState == SpotifyLoginLoad.HANDOFF) {
                                    updateLoadState(SpotifyLoginLoad.SHOWN)
                                }
                            } else if (SpotifyLoginLoad.isPlayerUrl(url)) {
                                view.evaluateJavascript(
                                    SpotifyToken.tokenHookScript(LOGIN_TOKEN_BRIDGE),
                                    null,
                                )
                            }
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            canGoBack = view.canGoBack()
                            if (url == null || completed) return

                            if (loadState == SpotifyLoginLoad.LOADING && SpotifyLoginLoad.isLoginUrl(url)) {
                                loginProbes = 0
                                mainHandler.removeCallbacks(loginProbe)
                                mainHandler.postDelayed(loginProbe, SpotifyLoginLoad.FIRST_PROBE_MS)
                            } else if (SpotifyLoginLoad.isPlayerUrl(url)) {
                                if (mobileLoginBrowser) {
                                    startDesktopHandoff(view)
                                    return
                                }
                                view.evaluateJavascript(
                                    SpotifyToken.tokenHookScript(LOGIN_TOKEN_BRIDGE),
                                    null,
                                )
                                mainHandler.removeCallbacks(tokenProbe)
                                mainHandler.postDelayed(tokenProbe, 500L)
                            }
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            val reqUrl = request.url.toString()
                            if (request.isForMainFrame &&
                                loadState == SpotifyLoginLoad.LOADING &&
                                (SpotifyLoginLoad.isSpotifyAccounts(reqUrl) || SpotifyLoginLoad.isLoginUrl(reqUrl)) &&
                                "ERR_ABORTED" !in error.description.toString()
                            ) {
                                Log.w(TAG, "login load error ${error.errorCode}: ${error.description}")
                                mainHandler.removeCallbacks(loginProbe)
                                mainHandler.removeCallbacks(loginTimeout)
                                updateLoadState(SpotifyLoginLoad.FAILED)
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            if (request.isForMainFrame &&
                                loadState == SpotifyLoginLoad.LOADING &&
                                SpotifyLoginLoad.isSpotifyAccounts(request.url.toString()) &&
                                errorResponse.statusCode >= 500
                            ) {
                                Log.w(TAG, "login http error ${errorResponse.statusCode}")
                                mainHandler.removeCallbacks(loginProbe)
                                mainHandler.removeCallbacks(loginTimeout)
                                updateLoadState(SpotifyLoginLoad.FAILED)
                            }
                        }

                        override fun onReceivedSslError(
                            view: WebView,
                            handler: SslErrorHandler,
                            error: SslError,
                        ) {
                            handler.cancel()
                            val errUrl = error.url.orEmpty()
                            if (loadState == SpotifyLoginLoad.LOADING &&
                                (errUrl.isEmpty() || SpotifyLoginLoad.isSpotifyAccounts(errUrl) || SpotifyLoginLoad.isLoginUrl(errUrl))
                            ) {
                                mainHandler.removeCallbacks(loginProbe)
                                mainHandler.removeCallbacks(loginTimeout)
                                updateLoadState(SpotifyLoginLoad.FAILED)
                            }
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            Log.w(TAG, "login WebView renderer gone (crashed=${detail.didCrash()})")
                            updateLoadState(SpotifyLoginLoad.FAILED)
                            return true
                        }
                    }

                    webView = this
                    beginLoginLoad(clean = retryTrigger > 0)
                }
            },
            onRelease = { view ->
                mainHandler.removeCallbacksAndMessages(null)
                runCatching {
                    view.removeJavascriptInterface(LOGIN_TOKEN_BRIDGE)
                    view.stopLoading()
                    view.destroy()
                }
            },
        )
        }

        when (loadState) {
            SpotifyLoginLoad.LOADING, SpotifyLoginLoad.HANDOFF -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF121212)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(24.dp),
                    ) {
                        CircularProgressIndicator(color = Color(0xFF1DB954))
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.checking),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.8f),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            SpotifyLoginLoad.FAILED -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF121212)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.something_went_wrong),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { retryTrigger++ }) {
                            Text(text = stringResource(R.string.retry))
                        }
                    }
                }
            }
            SpotifyLoginLoad.SHOWN -> Unit
        }
    }

    BackHandler(enabled = canGoBack && loadState == SpotifyLoginLoad.SHOWN) {
        webView?.goBack()
    }
}
