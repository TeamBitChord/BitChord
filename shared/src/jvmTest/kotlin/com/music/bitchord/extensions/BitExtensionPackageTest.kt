package com.music.bitchord.extensions

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Packs + opens the real provider sources; tampered packages must fail. */
class BitExtensionPackageTest {

    private fun providerDir(): File {
        var dir = File(System.getProperty("user.dir"))
        repeat(6) {
            val candidate = File(dir, "extensions/spotify")
            if (File(candidate, "manifest.json").isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("extensions/spotify not found above ${System.getProperty("user.dir")}")
    }

    private fun pack(sources: Map<String, ByteArray>): ByteArray {
        val files = sources.mapValues { BitExtensionPackage.sha256Hex(it.value) }
        val filesJson = files.entries.joinToString(", ") { (k, v) -> "\"$k\": \"$v\"" }
        val manifestFull = "{\"format\": 1, \"id\": \"unittest\", \"name\": \"Unit Test\", " +
            "\"version\": \"0.0.1\", \"entry\": \"main.lua\", " +
            "\"capabilities\": [], \"settings\": [], \"files\": {$filesJson}}" 
        val buf = ByteArrayOutputStream()
        ZipOutputStream(buf).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestFull.toByteArray())
            zip.closeEntry()
            for ((name, bytes) in sources) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return buf.toByteArray()
    }

    @Test
    fun realSpotifySourcesOpenAndVerify() {
        val dir = providerDir()
        val sources = dir.listFiles { f -> f.extension == "lua" }!!
            .associate { it.name to it.readBytes() }
        assertTrue(sources.containsKey("spotify.lua"), "entry module present")
        val bytes = pack(sources.mapKeys { it.key.replace("spotify.lua", "main.lua") })
        val opened = BitExtensionPackage.open(bytes).getOrThrow()
        assertEquals("unittest", opened.manifest.id)
        assertTrue(opened.sources.containsKey("main.lua"))
    }

    @Test
    fun tamperedPayloadFailsVerification() {
        val good = pack(mapOf("main.lua" to "return {}".toByteArray()))
        // Flip a byte deep in the payload; the hash check must catch it.
        val bad = good.copyOf()
        // Mid-file: inside the payload data, so either unzip or the hash
        // check must reject it (the tail only holds the zip directory,
        // which ZipInputStream never consults).
        val at = bad.size / 2
        bad[at] = (bad[at] + 1).toByte()
        val result = BitExtensionPackage.open(bad)
        assertTrue(result.isFailure, "tampered package must not open")
    }

    @Test
    fun nonExtensionIsRejected() {
        val result = BitExtensionPackage.open("definitely not a package".toByteArray())
        assertTrue(result.isFailure)
        assertFails { result.getOrThrow() }
    }

    @Test
    fun realArtifactOpensIfPresent() {
        var dir = File(System.getProperty("user.dir"))
        repeat(6) {
            val artifact = File(dir, "build/extensions/Spotify-Integration.bit-extension")
            if (artifact.isFile) {
                val opened = BitExtensionPackage.open(artifact.readBytes()).getOrThrow()
                assertEquals("spotify", opened.manifest.id)
                assertTrue(opened.sources.containsKey("spotify.lua"))
                return
            }
            dir = dir.parentFile ?: return
        }
        println("artifact not built; skipping artifact assertion (pack covered above)")
    }
}
