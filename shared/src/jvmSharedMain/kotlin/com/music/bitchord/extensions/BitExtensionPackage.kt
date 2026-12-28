package com.music.bitchord.extensions

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json

/**
 * Opens `.bit-extension` files: a plain ZIP holding the manifest plus the
 * provider's Lua sources.
 *
 * The ZIP magic (`PK\x03\x04`) is checked first so a renamed APK or stray
 * file fails fast with a readable error. Every payload file named in the
 * manifest is hash-checked, on install and on every load. Nothing here
 * executes Lua — see [LuaProviderEngine].
 */
object BitExtensionPackage {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** ZIP local-file-header magic. */
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    data class Opened(val manifest: ExtensionManifest, val sources: Map<String, String>)

    fun open(bytes: ByteArray): Result<Opened> = runCatching {
        if (bytes.size < 4 || !bytes.copyOf(4).contentEquals(ZIP_MAGIC)) {
            throw IllegalArgumentException("not a .bit-extension (missing ZIP magic)")
        }
        if (bytes.size > MAX_PACKAGE_BYTES) {
            throw IllegalArgumentException("package exceeds $MAX_PACKAGE_BYTES bytes")
        }
        // Zip-slip guard: entries must be plain relative paths.
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory) {
                    if (name.startsWith("/") || name.contains("..") || name.startsWith("\\")) {
                        throw IllegalArgumentException("unsafe zip entry: $name")
                    }
                    entries[name] = zip.readBytes()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        val manifestBytes = entries[ExtensionManifest.MANIFEST_PATH]
            ?: throw IllegalArgumentException("package has no manifest.json")
        val manifest = try {
            json.decodeFromString<ExtensionManifest>(manifestBytes.decodeToString())
        } catch (e: Exception) {
            throw IllegalArgumentException("manifest.json does not parse: ${e.message}")
        }
        if (manifest.format != ExtensionManifest.FORMAT) {
            throw IllegalArgumentException("unsupported format ${manifest.format}")
        }
        if (manifest.id.isBlank() || manifest.entry.isBlank()) {
            throw IllegalArgumentException("manifest needs an id and an entry module")
        }
        for ((path, want) in manifest.files) {
            val have = entries[path] ?: throw IllegalArgumentException("manifest lists missing file: $path")
            if (sha256Hex(have) != want.lowercase()) {
                throw IllegalStateException("hash mismatch: $path")
            }
        }
        val entrySource = entries[manifest.entry]?.decodeToString()
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("entry module missing or empty: ${manifest.entry}")
        val sources = entries
            .filterKeys { it.endsWith(".lua") }
            .mapValues { it.value.decodeToString() }
        Opened(manifest, sources + (manifest.entry to entrySource))
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun packageSha256Hex(bytes: ByteArray): String = sha256Hex(bytes)

    /** 64 MiB cap: packages are kilobytes; anything bigger is hostile. */
    private const val MAX_PACKAGE_BYTES = 64L * 1024 * 1024
}
