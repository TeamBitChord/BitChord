package com.music.bitchord.extensions

import com.music.bitchord.data.Http
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The stock bridges: HTTP over the shared OkHttp client, song search over
 * the YouTube Music client. No Android APIs — usable from tests and, later,
 * the desktop app unchanged.
 */
object SharedExtensionBridges {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val http = object : ExtensionHttp {
        override fun get(url: String, headers: Map<String, String>): ExtensionHttp.Response =
            call(url, null, headers, null)

        override fun post(url: String, body: String, headers: Map<String, String>, contentType: String): ExtensionHttp.Response =
            call(url, body.toRequestBody(contentType.toMediaType()), headers, contentType)

        private fun call(url: String, body: okhttp3.RequestBody?, headers: Map<String, String>, contentType: String?): ExtensionHttp.Response {
            val request = Request.Builder()
                .url(url)
                .apply {
                    headers.forEach { (name, value) -> header(name, value) }
                    if (body != null) post(body) else get()
                }
                .build()
            Http.client.newCall(request).execute().use { response ->
                return ExtensionHttp.Response(response.code, response.body?.string().orEmpty())
            }
        }
    }

    suspend fun searchSongs(query: String): List<Song> =
        YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull()
            ?.filterIsInstance<SearchResult.Track>()
            ?.map { it.song }
            .orEmpty()

    /** Non-persistent settings for tests and previews. */
    class MemorySettings : ExtensionSettings {
        private val values = mutableMapOf<String, String>()
        override fun get(extensionId: String, key: String): String? = values["$extensionId.$key"]
        override fun set(extensionId: String, key: String, value: String?) {
            if (value == null) values.remove("$extensionId.$key") else values["$extensionId.$key"] = value
        }
    }
}
