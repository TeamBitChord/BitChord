package com.music.bitchord.extensions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.ThreeArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.jse.JsePlatform

/**
 * Runs one provider module with the `bitchord.*` host bridge.
 *
 * The sandbox is an allowlist: stock globals minus `io`, `os`,
 * `luajava`, `debug` and `package` (no file access, no native loading,
 * no `require`). Providers get pure computation plus exactly what the
 * host exposes: HTTP, JSON, logging, per-extension settings, and song
 * search. Network calls run on the calling IO thread — every public
 * method here must be called off the main thread.
 *
 * All cross-boundary data is JSON-shaped (see [LuaValues]); a provider
 * function receives one argument table and returns one table or nil.
 */
class LuaProviderEngine(
    entryName: String,
    sources: Map<String, String>,
    private val extensionId: String,
    private val http: ExtensionHttp,
    private val search: ExtensionSearch,
    private val settings: ExtensionSettings,
    private val log: (tag: String, message: String) -> Unit = { _, _ -> },
) {
    class ExtensionCallException(message: String) : IllegalStateException(message)

    private val globals: Globals = JsePlatform.standardGlobals().also { g ->
        g.set("io", LuaValue.NIL)
        g.set("os", LuaValue.NIL)
        g.set("luajava", LuaValue.NIL)
        g.set("debug", LuaValue.NIL)
        g.set("package", LuaValue.NIL)
    }

    /**
     * Every `.lua` file in the package runs in this sandbox, sorted with the
     * entry module last, so helpers can share through globals (`Util = ...`)
     * without `require` (the `package` library is removed). Only the entry
     * module's return value — the provider table — is kept.
     */
    private val module: LuaTable = run {
        if (!sources.containsKey(entryName)) error("entry module missing: $entryName")
        var entry: LuaValue = LuaValue.NIL
        for (name in sources.keys.sortedWith(compareBy({ it != entryName }, { it }))) {
            val chunk = globals.load(sources.getValue(name), "@$name")
            val returned = chunk.call()
            if (name == entryName) entry = returned
        }
        if (!entry.istable()) error("entry module must return its provider table")
        entry.checktable()
    }

    init {
        val api = LuaTable()
        api.set("http_get", HttpGetFn())
        api.set("http_post", HttpPostFn())
        api.set("json_decode", JsonDecodeFn())
        api.set("json_encode", JsonEncodeFn())
        api.set("log", LogFn())
        api.set("get_setting", GetSettingFn())
        api.set("set_setting", SetSettingFn())
        api.set("search_songs", SearchSongsFn())
        globals.set("bitchord", api)
    }

    /**
     * Calls `module[name](argsTable)`; null args become an empty table.
     *
     * Always runs on [Dispatchers.IO]: provider functions do blocking HTTP
     * through the bridge, and callers (view-model scopes, composables) sit
     * on Main. Running the Lua chunk itself here too keeps every crossing
     * on one thread.
     */
    suspend fun invoke(name: String, args: JsonObject = buildJsonObject {}): JsonObject? =
        withContext(Dispatchers.IO) {
            val fn = module.get(name)
            if (fn.isnil()) throw ExtensionCallException("provider has no function: $name")
            val result = try {
                fn.call(LuaValues.fromJson(args))
            } catch (e: Exception) {
                throw ExtensionCallException("provider function '$name' failed: ${e.message}")
            }
            if (result.isnil()) return@withContext null
            if (!result.istable()) throw ExtensionCallException("provider function '$name' must return a table or nil")
            val json = LuaValues.toJson(result)
            if (json !is JsonObject) throw ExtensionCallException("provider function '$name' must return an object table")
            json
        }

    /** Calls `module[name](stringArg)` for plain string in/out functions. */
    suspend fun invokeString(name: String, arg: String): String? =
        withContext(Dispatchers.IO) {
            val fn = module.get(name)
            if (fn.isnil()) throw ExtensionCallException("provider has no function: $name")
            val result = try {
                fn.call(LuaValue.valueOf(arg))
            } catch (e: Exception) {
                throw ExtensionCallException("provider function '$name' failed: ${e.message}")
            }
            if (result.isnil()) return@withContext null
            if (!result.isstring()) throw ExtensionCallException("provider function '$name' must return a string or nil")
            result.tojstring()
        }

    private inner class HttpGetFn : TwoArgFunction() {
        override fun call(url: LuaValue, headers: LuaValue): LuaValue {
            val response = http.get(url.checkjstring(), jsonStringMap(headers))
            return responseTable(response)
        }
    }

    private inner class HttpPostFn : ThreeArgFunction() {
        override fun call(url: LuaValue, body: LuaValue, headers: LuaValue): LuaValue {
            val table = if (headers.istable()) headers.checktable() else null
            val contentType = table?.get("Content-Type")
                ?.takeIf { it.isstring() }?.tojstring()
                ?: "application/json"
            val response = http.post(url.checkjstring(), body.checkjstring(), jsonStringMap(headers), contentType)
            return responseTable(response)
        }
    }

    private inner class JsonDecodeFn : OneArgFunction() {
        override fun call(text: LuaValue): LuaValue =
            runCatching { LuaValues.fromJson(Json.parseToJsonElement(text.checkjstring())) }
                .getOrElse { LuaValue.NIL }
    }

    private inner class JsonEncodeFn : OneArgFunction() {
        override fun call(value: LuaValue): LuaValue =
            LuaValue.valueOf(Json.encodeToString(LuaValues.toJson(value)))
    }

    private inner class LogFn : TwoArgFunction() {
        override fun call(tag: LuaValue, message: LuaValue): LuaValue {
            log(tag.optjstring("extension"), message.optjstring(""))
            return LuaValue.NIL
        }
    }

    private inner class GetSettingFn : OneArgFunction() {
        override fun call(key: LuaValue): LuaValue =
            settings.get(extensionId, key.checkjstring())?.let { LuaValue.valueOf(it) } ?: LuaValue.NIL
    }

    private inner class SetSettingFn : TwoArgFunction() {
        override fun call(key: LuaValue, value: LuaValue): LuaValue {
            settings.set(extensionId, key.checkjstring(), value.takeIf { !it.isnil() }?.tojstring())
            return LuaValue.NIL
        }
    }

    private inner class SearchSongsFn : OneArgFunction() {
        override fun call(query: LuaValue): LuaValue {
            val songs = runBlocking(Dispatchers.IO) { search.searchSongs(query.checkjstring()) }
            val json = Json.encodeToJsonElement(ListSerializer(ProviderCandidate.serializer()), songs)
            return LuaValues.fromJson(json)
        }
    }

    private fun jsonStringMap(value: LuaValue): Map<String, String> {
        if (!value.istable()) return emptyMap()
        val table = value.checktable()
        val out = mutableMapOf<String, String>()
        var key = table.next(LuaValue.NIL).arg1()
        while (!key.isnil()) {
            out[key.tojstring()] = table.get(key).tojstring()
            key = table.next(key).arg1()
        }
        return out
    }

    private fun responseTable(response: ExtensionHttp.Response): LuaValue {
        val table = LuaTable()
        table.set("status", LuaValue.valueOf(response.status))
        table.set("body", LuaValue.valueOf(response.body))
        return table
    }
}

/** Blocking HTTP for providers; implemented with the app's client. */
interface ExtensionHttp {
    data class Response(val status: Int, val body: String)
    fun get(url: String, headers: Map<String, String>): Response
    fun post(url: String, body: String, headers: Map<String, String>, contentType: String): Response
}

/**
 * Song search for match resolution. Results are cached by the adapter so a
 * Lua-returned video id resolves back to the full [Song] without re-searching.
 */
/** One searchable YouTube Music hit handed to providers for matching. */
@kotlinx.serialization.Serializable
data class ProviderCandidate(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationSec: Int?,
    val imageUrl: String?,
)

fun interface ExtensionSearch {
    suspend fun searchSongs(query: String): List<ProviderCandidate>
}

/** Per-extension key/value storage; secrets stay encrypted on Android. */
interface ExtensionSettings {
    fun get(extensionId: String, key: String): String?
    fun set(extensionId: String, key: String, value: String?)
}
