/*
 * Adapted from Myspoti (https://github.com/kota-zo/myspoti) and
 * Revera (https://github.com/caruno-git/Revera), GPL-3.0.
 */
package com.music.bitchord.auth

import android.content.Context
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated native transport for Spotify's email-code sign-in endpoints
 * (`/login/code/send` and `/login/code/verify`), ported from Revera's `LoginTransport`
 * and `PlatformStack`.
 *
 * Android WebView can still attach `X-Requested-With: <packageName>` or leak
 * embedded-WebView signals on same-origin `fetch()` calls, causing Spotify to
 * reject the email code step with HTTP 400 ("Oops! Something went wrong").
 * Intercepting those two POST endpoints via a document-start script and sending
 * them through Android 14+ `HttpEngine` (system Chromium stack) or OkHttp — while
 * keeping cookies synchronized with [CookieManager] — avoids the rejection completely.
 */
internal class SpotifyLoginTransport(
    private val view: WebView,
    private val cookieJar: () -> CookieManager = { CookieManager.getInstance() },
) {
    fun install() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return
        }
        runCatching {
            WebViewCompat.addWebMessageListener(
                view,
                BRIDGE_NAME,
                setOf(ORIGIN),
            ) { _, message, origin, mainFrame, _ ->
                if (mainFrame && origin.toString() == ORIGIN) {
                    message.data?.let(::receive)
                }
            }
            WebViewCompat.addDocumentStartJavaScript(view, SCRIPT, setOf(ORIGIN))
        }.onFailure {
            Log.w(TAG, "failed to install SpotifyLoginTransport: ${it.message}")
        }
    }

    private fun receive(raw: String) {
        val m = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val url = m.optString("url")
        val method = m.optString("method")
        val body = m.optString("body")
        if (!allowed(method, url) || body.length > MAX_BODY_BYTES) return
        val id = m.optInt("id", -1)
        val doc = m.optString("doc")
        val given = m.optJSONObject("headers") ?: JSONObject()

        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", view.settings.userAgentString)
            .header("Origin", ORIGIN)
            .header("Referer", view.url?.takeIf { it.startsWith("$ORIGIN/") } ?: "$ORIGIN/")

        for (key in given.keys()) {
            if (key.lowercase() in SKIPPED_HEADERS) continue
            val value = given.optString(key)
            if (value.isNotEmpty()) builder.header(key, value)
        }
        builder.header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("sec-ch-ua", m.optString("brands"))
            .header("sec-ch-ua-mobile", "?1")
            .header("sec-ch-ua-platform", "\"Android\"")

        cookieJar().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
            builder.header("Cookie", it)
        }

        val request = builder
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            PlatformHttpStack.fetch(
                context = view.context.applicationContext,
                url = url,
                method = method,
                headers = request.headers,
                body = body,
            ) { code, responseHeaders, text ->
                val setCookies = responseHeaders
                    .filter { it.first.equals("set-cookie", ignoreCase = true) }
                    .map { it.second }
                finish(id, doc, code, text, setCookies)
            }
            return
        }

        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                finish(id, doc, 0, "", emptyList())
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    val text = runCatching { r.body.string() }.getOrElse { "" }
                    finish(id, doc, r.code, text, r.headers.values("set-cookie"))
                }
            }
        })
    }

    private fun finish(
        id: Int,
        doc: String,
        status: Int,
        body: String,
        cookies: List<String>,
    ) {
        view.post {
            runCatching {
                val jar = cookieJar()
                cookies.forEach { jar.setCookie(ORIGIN, it) }
                jar.flush()
                Log.d(TAG, "login transport code request -> $status")
                val reply = JSONObject()
                    .put("id", id)
                    .put("doc", doc)
                    .put("status", status)
                    .put("body", body)
                view.evaluateJavascript(
                    "window.__bcLoginReply && window.__bcLoginReply($reply)",
                    null,
                )
            }
        }
    }

    companion object {
        private const val TAG = "SpotifyLoginTransport"
        private const val BRIDGE_NAME = "BitChordLoginNet"
        private const val ORIGIN = "https://accounts.spotify.com"
        private const val MAX_BODY_BYTES = 65_536

        private val SKIPPED_HEADERS = setOf(
            "cookie",
            "host",
            "content-length",
            "x-requested-with",
            "user-agent",
            "origin",
            "referer",
        )

        private val http: OkHttpClient by lazy {
            Http.client.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        internal fun allowed(method: String, url: String): Boolean = runCatching {
            val u = URI(url)
            method == "POST" &&
                u.scheme == "https" &&
                u.host == "accounts.spotify.com" &&
                u.port in listOf(-1, 443) &&
                u.userInfo == null &&
                u.path in listOf("/login/code/send", "/login/code/verify")
        }.getOrDefault(false)

        private val SCRIPT = """
            (() => {
              if (window !== window.top || window.__bcLoginReply || !window.$BRIDGE_NAME) return;
              const original = window.fetch.bind(window), pending = new Map();
              const doc = Math.random().toString(36).slice(2); let seq = 0;
              window.__bcLoginReply = r => {
                if (r.doc !== doc) return;
                const p = pending.get(r.id); if (!p) return;
                clearTimeout(p.timer); pending.delete(r.id);
                if (!r.status) p.reject(new TypeError('Login network request failed'));
                else p.resolve(new Response(r.body, {status:r.status,headers:{'content-type':'application/json'}}));
              };
              window.fetch = async (input, init) => {
                const req = new Request(input, init), u = new URL(req.url);
                if (u.origin !== '$ORIGIN' || req.method !== 'POST' ||
                    !['/login/code/send','/login/code/verify'].includes(u.pathname)) return original(input, init);
                const body = await req.clone().text();
                if (body.length > $MAX_BODY_BYTES) throw new TypeError('Login request too large');
                return new Promise((resolve,reject) => {
                  const id = ++seq;
                  const timer = setTimeout(() => {pending.delete(id);reject(new TypeError('Login request timed out'));},28000);
                  pending.set(id,{resolve,reject,timer});
                  $BRIDGE_NAME.postMessage(JSON.stringify({
                    id, doc, url: req.url, method: req.method,
                    headers: Object.fromEntries(req.headers),
                    brands: (navigator.userAgentData?.brands || []).map(b => '"' + b.brand + '";v="' + b.version + '"').join(', '),
                    body
                  }));
                });
              };
            })();
        """.trimIndent()
    }
}

@RequiresApi(34)
private class MemoryUploadProvider(private val bytes: ByteArray) : UploadDataProvider() {
    private var offset = 0

    override fun getLength(): Long = bytes.size.toLong()

    override fun read(sink: UploadDataSink, buffer: ByteBuffer) {
        val count = minOf(buffer.remaining(), bytes.size - offset)
        buffer.put(bytes, offset, count)
        offset += count
        sink.onReadSucceeded(false)
    }

    override fun rewind(sink: UploadDataSink) {
        offset = 0
        sink.onRewindSucceeded()
    }
}

/**
 * Android 14+ platform Chromium HTTP stack (`android.net.http.HttpEngine`)
 * used by [SpotifyLoginTransport] so code login requests match Chromium's TLS
 * and HTTP/2 stack without carrying WebView's `X-Requested-With` header.
 */
@RequiresApi(34)
private object PlatformHttpStack {
    @Volatile
    private var engine: HttpEngine? = null

    private val executor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "spotify-login-http").apply { isDaemon = true }
        }
    }
    private val scheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "spotify-login-timeout").apply { isDaemon = true }
        }
    }

    private const val TIMEOUT_MS = 25_000L
    private const val MAX_BYTES = 512 * 1024

    private fun engine(context: Context): HttpEngine {
        val app = context.applicationContext
        return engine ?: synchronized(this) {
            engine ?: HttpEngine.Builder(app)
                .setEnableBrotli(true)
                .build()
                .also { engine = it }
        }
    }

    fun fetch(
        context: Context,
        url: String,
        method: String,
        headers: Headers,
        body: String?,
        done: (code: Int, headers: List<Pair<String, String>>, text: String) -> Unit,
    ) {
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(32 * 1024)
        val finished = AtomicBoolean(false)
        val activeRequest = AtomicReference<UrlRequest?>(null)
        val timeout = scheduler.schedule({
            if (finished.compareAndSet(false, true)) {
                runCatching { activeRequest.get()?.cancel() }
                done(0, emptyList(), "")
            }
        }, TIMEOUT_MS, TimeUnit.MILLISECONDS)

        fun finish(code: Int, responseHeaders: List<Pair<String, String>>, text: String) {
            timeout.cancel(false)
            if (finished.compareAndSet(false, true)) done(code, responseHeaders, text)
        }

        val callback = object : UrlRequest.Callback {
            override fun onRedirectReceived(
                request: UrlRequest,
                info: UrlResponseInfo,
                newLocationUrl: String,
            ) {
                finish(info.httpStatusCode, info.headers.asList.map { it.key to it.value }, "")
                request.cancel()
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                request.read(ByteBuffer.allocateDirect(32 * 1024))
            }

            override fun onReadCompleted(
                request: UrlRequest,
                info: UrlResponseInfo,
                buffer: ByteBuffer,
            ) {
                buffer.flip()
                val n = buffer.remaining()
                if (out.size() + n > MAX_BYTES) {
                    finish(0, emptyList(), "")
                    request.cancel()
                    return
                }
                buffer.get(scratch, 0, n)
                out.write(scratch, 0, n)
                buffer.clear()
                request.read(buffer)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                finish(
                    info.httpStatusCode,
                    info.headers.asList.map { it.key to it.value },
                    out.toString(Charsets.UTF_8.name()),
                )
            }

            override fun onFailed(
                request: UrlRequest,
                info: UrlResponseInfo?,
                error: HttpException,
            ) {
                finish(0, emptyList(), "")
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                finish(0, emptyList(), "")
            }
        }

        runCatching {
            val builder = engine(context).newUrlRequestBuilder(url, executor, callback)
                .setHttpMethod(method)
            headers.forEach { (name, value) ->
                if (!name.equals("Accept-Encoding", ignoreCase = true)) {
                    builder.addHeader(name, value)
                }
            }
            if (method != "GET" && method != "HEAD") {
                if (headers["Content-Type"] == null) {
                    builder.addHeader("Content-Type", "application/json")
                }
                builder.setUploadDataProvider(
                    MemoryUploadProvider((body ?: "").toByteArray(Charsets.UTF_8)),
                    executor,
                )
            }
            val req = builder.build()
            activeRequest.set(req)
            if (!finished.get()) req.start()
        }.onFailure {
            finish(0, emptyList(), "")
        }
    }
}
