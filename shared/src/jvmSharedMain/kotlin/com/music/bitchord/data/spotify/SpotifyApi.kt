package com.music.bitchord.data.spotify

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.LocaleTags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale

/**
 * Centralized Spotify Web Player Pathfinder persisted query hashes.
 *
 * Kept together so rotating a hash when Spotify updates open.spotify.com is a
 * one-line change. Every caller also falls back to the REST Web API when a
 * persisted query fails or changes shape.
 */
object SpotifyHashes {
    const val LIBRARY_V3 = "390c78e5b951029bad359785e69b07b536a509c581cbcd0aded5e5067f187455"
    const val FETCH_PLAYLIST = "21ea11a6ac75a5f3e01fd365d29c18e0a4a8b7dc09f89bbb5d73910190c6acaf"
    const val FETCH_PLAYLIST_LEGACY = "346811f856fb0b7e4f6c59f8ebea78dd081c6e2fb01b77c954b26259d5fc6763"
    const val FETCH_LIBRARY_TRACKS = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"
    const val SEARCH_TRACKS_V1 = "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751"
    const val SEARCH_TRACKS = "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751"
    const val SEARCH_ARTISTS = "7bf95d754fdbe32c8b161fbbe54d1ae50974900df4dce4c8f1afcbcad153224d"
    const val SEARCH_ALBUMS = "202cb3305e31e5a0767ba7925f28bd728cf8f8b0217e6da43909056071cd70e9"
    const val SEARCH_PLAYLISTS = "d520014e748f9ea44f7707d8df1819867ac1205e8b7f3e28f22fe5fc858921b1"
    const val SEARCH_DESKTOP = "eef7cc54888d91bdd6802623477873caa3948ae173a0c34fd86827b267e94c03"
    const val SEARCH_SUGGESTIONS = "f244254b94c0e824d458ac216e0f8406a73f2f69a9ff52831a2f78fa774ff6ce"
    const val HOME = "5fb7da7a03ee2776c0670856609cb85a189a3cecc36cc160b91cde79063b9cf1"
    const val GET_ALBUM = "11c9cad9cb24c4f9e25ef9456f68621cfd6006a90f679e729c1d2f2fd70dfe16"
    const val GET_TRACK = "a8ef9e9f02b836feb0da3003c31dbb30decc6f4b473ef89ca88c882386d668de"
    const val QUERY_ARTIST_OVERVIEW = "9f8134ef565e78621f1e1793555bd6633c5ac144ae0f89604ed3ae3f80b3c8e6"
    const val BROWSE_ALL = "dbd8b55e09a58afc52eab438bc228ba28fd72ac2f2148c6c26354980e4579001"
    const val BROWSE_PAGE = "f5c4e6d668f5716464a231c1cc8b22c1cbf6ad68b09929fd7de813a30581298b"
    const val RECENTS = "698be5892a3cc95331deebeff463d05dfdd5febf5254bea30b895b5a93dfb584"
    const val QUERY_WHATS_NEW_FEED = "d889c8c936ab192af8ced595427f5ba2acdf63478fdc0a181c8d477f8322630e"
    const val PROFILE_ATTRIBUTES = "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0"
    const val ADD_TO_LIBRARY = "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148"
    const val REMOVE_FROM_LIBRARY = "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148"
    const val ARE_ENTITIES_IN_LIBRARY = "134337999233cc6fdd6b1e6dbf94841409f04a946c5c7b744b09ba0dfe5a85ed"
}

/**
 * Low-level HTTP transport for Spotify's Web Player GraphQL (Pathfinder),
 * REST Web API (`api.spotify.com/v1`), and `spclient` endpoints.
 *
 * Uses the signed-in user's Web Player Bearer + Client-Token when available,
 * and transparently falls back to an anonymous web session token for signed-out
 * browsing and search so the app stays usable before login.
 */
object SpotifyApi {

    private const val TAG = "SpotifyApi"
    private const val GQL_V2_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val GQL_V1_URL = "https://api-partner.spotify.com/pathfinder/v1/query"
    private const val REST_BASE = "https://api.spotify.com/v1"
    private const val SPCLIENT_BASE = "https://spclient.wg.spotify.com"
    private const val EMBED_SEED_URL = "https://open.spotify.com/embed/playlist/37i9dQZF1DXcBWIGoYBM5M"
    private const val USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/143.0.0.0 Safari/537.36"

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val jsonMediaType = "application/json;charset=UTF-8".toMediaType()
    private val anonMutex = Mutex()

    @Volatile
    private var cachedAnonToken: String? = null

    @Volatile
    private var cachedAnonExpiresAtMs: Long = 0L

    data class Tokens(
        val bearer: String,
        val clientToken: String? = null,
        val isAnonymous: Boolean = false,
        val appVersion: String? = null,
        val userAgent: String? = null,
    )

    interface AuthProvider {
        /** Returns user session tokens when signed in, or null when signed out / unavailable. */
        suspend fun userTokens(): Tokens?

        /** Drops cached credentials so the next call re-mints them (e.g. after HTTP 401). */
        fun invalidate() {}

        /** Whether a persisted Spotify session cookie/credential exists. */
        fun hasSession(): Boolean = false

        /** Opaque identity string for the active Spotify session, or null when signed out. */
        fun sessionIdentity(): String? = if (hasSession()) "spotify:signed-in" else null
    }

    /** Installed by the Android or Desktop application at startup. */
    @Volatile
    var auth: AuthProvider? = null

    /** Per-app language hook (matches Android's per-app locale picker). */
    @Volatile
    var appLanguage: () -> String? = { null }

    val currentLocaleTag: String
        get() {
            val raw = appLanguage()?.ifEmpty { null }
                ?: Locale.getDefault().toLanguageTag().ifEmpty { "en" }
            return LocaleTags.normalizeAppTag(raw)
        }

    val acceptLanguageHeader: String
        get() = LocaleTags.acceptLanguage(currentLocaleTag)

    val currentMarket: String
        get() = LocaleTags.ytGl(currentLocaleTag).uppercase(Locale.US).takeIf { it.length == 2 } ?: "US"

    val isSignedIn: Boolean
        get() = auth?.hasSession() == true

    val sessionIdentity: String?
        get() = auth?.sessionIdentity()

    fun clearSessionCaches() {
        auth?.invalidate()
        cachedAnonToken = null
        cachedAnonExpiresAtMs = 0L
    }

    /** Resolves user tokens when signed in, or an anonymous web token when [requireUser] is false. */
    suspend fun resolveTokens(requireUser: Boolean = false): Tokens {
        val provider = auth
        if (provider != null && provider.hasSession()) {
            provider.userTokens()?.let { return it }
            if (requireUser) throw SpotifyAuthException("Spotify sign-in expired")
        }
        // Fallback bridge to legacy SpotifyLibrary.auth if only that hook was set.
        if (provider == null) {
            SpotifyLibrary.auth?.tokens()?.let {
                return Tokens(bearer = it.bearer, clientToken = it.clientToken, isAnonymous = false)
            }
        }
        if (requireUser) throw SpotifyAuthException("Sign in to Spotify to continue")
        val anon = anonymousToken() ?: throw SpotifyAuthException("Could not initialize Spotify guest session")
        return Tokens(bearer = anon, clientToken = null, isAnonymous = true)
    }

    private suspend fun anonymousToken(): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedAnonToken?.let { if (now < cachedAnonExpiresAtMs - 60_000L) return@withContext it }

        anonMutex.withLock {
            val stillNow = System.currentTimeMillis()
            cachedAnonToken?.let { if (stillNow < cachedAnonExpiresAtMs - 60_000L) return@withLock it }

            val req = Request.Builder()
                .url(EMBED_SEED_URL)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", acceptLanguageHeader)
                .build()

            val html = runCatching {
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }.getOrNull() ?: return@withLock null

            val scriptMatch = Regex(
                """<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""",
                RegexOption.DOT_MATCHES_ALL,
            ).find(html) ?: return@withLock null

            val root = runCatching { json.parseToJsonElement(scriptMatch.groupValues[1]).jsonObject }
                .getOrNull() ?: return@withLock null
            val session = root["props"]?.jsonObject
                ?.get("pageProps")?.jsonObject
                ?.get("state")?.jsonObject
                ?.get("settings")?.jsonObject
                ?.get("session")?.jsonObject
                ?: return@withLock null

            val token = session["accessToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@withLock null
            val exp = session["accessTokenExpirationTimestampMs"]?.jsonPrimitive?.longOrNull
                ?.takeIf { it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + 30 * 60_000L)

            cachedAnonToken = token
            cachedAnonExpiresAtMs = exp
            token
        }
    }

    /** Executes a Pathfinder v2 POST GraphQL query with automatic single 401 refresh retry. */
    suspend fun gql(
        operation: String,
        hash: String,
        variables: JsonObject,
        requireUser: Boolean = false,
    ): JsonObject = executeWithRetry(requireUser) { tokens ->
        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", operation)
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", hash)
                }
            }
        }
        val request = Request.Builder()
            .url(GQL_V2_URL)
            .post(body.toString().toByteArray(Charsets.UTF_8).toRequestBody(jsonMediaType))
            .applySpotifyHeaders(tokens)
            .build()
        executeJsonRequest(request, "Spotify GQL $operation")
    }

    /** Executes a Pathfinder v1 GET persisted query (e.g. `searchTracks`). */
    suspend fun gqlV1(
        operation: String,
        hash: String,
        variables: JsonObject,
        requireUser: Boolean = false,
    ): JsonObject = executeWithRetry(requireUser) { tokens ->
        val extensions = buildJsonObject {
            putJsonObject("persistedQuery") {
                put("version", 1)
                put("sha256Hash", hash)
            }
        }
        val url = GQL_V1_URL.toHttpUrl().newBuilder()
            .addQueryParameter("operationName", operation)
            .addQueryParameter("variables", variables.toString())
            .addQueryParameter("extensions", extensions.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .get()
            .applySpotifyHeaders(tokens)
            .build()
        executeJsonRequest(request, "Spotify GQLv1 $operation")
    }

    /** GET against `https://api.spotify.com/v1/<path>`. */
    suspend fun restGet(
        path: String,
        query: Map<String, String> = emptyMap(),
        requireUser: Boolean = false,
    ): JsonObject = executeWithRetry(requireUser) { tokens ->
        val url = buildRestUrl(path, query)
        val request = Request.Builder()
            .url(url)
            .get()
            .applySpotifyHeaders(tokens)
            .build()
        executeJsonRequest(request, "Spotify GET $path")
    }

    /** POST / PUT / DELETE against `https://api.spotify.com/v1/<path>`. */
    suspend fun restSend(
        method: String,
        path: String,
        body: JsonObject? = null,
        query: Map<String, String> = emptyMap(),
        requireUser: Boolean = true,
    ): JsonObject? = executeWithRetry(requireUser) { tokens ->
        val url = buildRestUrl(path, query)
        val reqBody = (body?.toString() ?: "").toByteArray(Charsets.UTF_8).toRequestBody(jsonMediaType)
        val builder = Request.Builder()
            .url(url)
            .applySpotifyHeaders(tokens)
        val request = when (method.uppercase(Locale.US)) {
            "POST" -> builder.post(reqBody).build()
            "PUT" -> builder.put(reqBody).build()
            "DELETE" -> if (body != null) builder.delete(reqBody).build() else builder.delete().build()
            else -> throw IllegalArgumentException("Unsupported method $method")
        }
        executeNullableJsonRequest(request, "Spotify $method $path")
    }

    /** GET against `https://spclient.wg.spotify.com/<path>`. */
    suspend fun spclientGet(
        path: String,
        query: Map<String, String> = emptyMap(),
        requireUser: Boolean = false,
    ): JsonObject = executeWithRetry(requireUser) { tokens ->
        val clean = path.trimStart('/')
        val url = "$SPCLIENT_BASE/$clean".toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .get()
            .applySpotifyHeaders(tokens)
            .build()
        executeJsonRequest(request, "Spotify spclient $clean")
    }

    private fun buildRestUrl(path: String, query: Map<String, String>) =
        (if (path.startsWith("https://")) path else "$REST_BASE/${path.trimStart('/')}")
            .toHttpUrl()
            .newBuilder()
            .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }
            .build()

    private fun Request.Builder.applySpotifyHeaders(tokens: Tokens): Request.Builder {
        header("Authorization", "Bearer ${tokens.bearer}")
        header("Accept", "application/json")
        header("Accept-Language", acceptLanguageHeader)
        header("app-platform", "WebPlayer")
        tokens.appVersion?.takeIf { it.isNotBlank() }?.let { header("spotify-app-version", it) }
        header("Origin", "https://open.spotify.com")
        header("Referer", "https://open.spotify.com/")
        header("User-Agent", tokens.userAgent?.takeIf { it.isNotBlank() } ?: USER_AGENT)
        tokens.clientToken?.takeIf { it.isNotBlank() }?.let { header("Client-Token", it) }
        return this
    }

    private suspend fun <T> executeWithRetry(
        requireUser: Boolean,
        block: (Tokens) -> T,
    ): T = withContext(Dispatchers.IO) {
        val firstTokens = resolveTokens(requireUser)
        try {
            block(firstTokens)
        } catch (e: SpotifyHttpException) {
            if (e.code != 401) throw e
            Log.w(TAG, "${e.message}; invalidating token and retrying once")
            if (firstTokens.isAnonymous) {
                cachedAnonToken = null
                cachedAnonExpiresAtMs = 0L
            } else {
                auth?.invalidate()
            }
            val refreshed = resolveTokens(requireUser)
            block(refreshed)
        }
    }

    private fun executeJsonRequest(request: Request, label: String): JsonObject {
        val parsed = executeNullableJsonRequest(request, label)
            ?: throw IOException("$label returned an empty body")
        val gqlError = parsed["errors"]
            ?.let { runCatching { it.jsonArray }.getOrNull() }
            ?.firstOrNull()
            ?.let { runCatching { it.jsonObject["message"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
        val dataElement = parsed["data"]
        val hasData = dataElement != null && dataElement !is kotlinx.serialization.json.JsonNull
        if (!gqlError.isNullOrBlank() && !hasData) {
            throw IOException("$label failed: $gqlError")
        }
        return parsed
    }

    private fun executeNullableJsonRequest(request: Request, label: String): JsonObject? {
        return Http.client.newCall(request).execute().use { response ->
            val payload = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SpotifyHttpException(response.code, "$label failed (HTTP ${response.code})")
            }
            if (payload.isBlank()) return@use null
            val element = runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: return@use null
            runCatching { element.jsonObject }.getOrNull()
        }
    }
}

class SpotifyAuthException(message: String) : IllegalStateException(message)

class SpotifyHttpException(val code: Int, message: String) : IOException(message)
