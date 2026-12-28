package com.music.bitchord.extensions

import android.content.Context
import com.music.bitchord.auth.AuthStore
import com.music.bitchord.data.model.Song
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * File-installed provider extensions (`files/extensions/<id>.bit-extension`).
 *
 * Owns the on-disk packages, the [ExtensionPackageManager] that loads them,
 * and the encrypted per-extension settings bridge. The UI reads [manifests]
 * and calls [importPackage]/[uninstall]; startup calls [ensureLoaded].
 */
object InstalledExtensions {
    private lateinit var manager: ExtensionPackageManager
    private lateinit var settingsBridge: ExtensionSettings
    private var dir: File? = null

    private val _manifests = MutableStateFlow<List<ExtensionManifest>>(emptyList())
    val manifests: StateFlow<List<ExtensionManifest>> = _manifests.asStateFlow()

    val settings: ExtensionSettings
        get() = settingsBridge

    fun ensureLoaded(context: Context, authStore: AuthStore): ExtensionPackageManager.Report {
        if (!::manager.isInitialized) {
            dir = File(context.filesDir, "extensions").apply { mkdirs() }
            settingsBridge = object : ExtensionSettings {
                override fun get(extensionId: String, key: String): String? =
                    authStore.settingSecret("ext.$extensionId.$key")

                override fun set(extensionId: String, key: String, value: String?) {
                    authStore.setSettingSecret("ext.$extensionId.$key", value)
                }
            }
            manager = ExtensionPackageManager(
                installDir = dir!!,
                http = SharedExtensionBridges.http,
                searchSongs = { query -> SharedExtensionBridges.searchSongs(query) },
                settings = settingsBridge,
                log = { tag, message -> android.util.Log.i("BitChord-$tag", message) },
            )
        }
        return refresh()
    }

    fun refresh(): ExtensionPackageManager.Report {
        val report = manager.refresh()
        _manifests.value = manager.loadedManifests()
        return report
    }

    /** Validates and installs raw `.bit-extension` bytes under its manifest id. */
    suspend fun importPackage(bytes: ByteArray, fileName: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!fileName.endsWith(".bit-extension")) {
                    error("not a .bit-extension file: $fileName")
                }
                val opened = BitExtensionPackage.open(bytes).getOrThrow()
                val target = File(dir ?: error("not initialized"), opened.manifest.id + ".bit-extension")
                if (target.exists() && target.nameWithoutExtension != opened.manifest.id) {
                    error("id mismatch")
                }
                target.writeBytes(bytes)
                val report = refresh()
                report.skipped[opened.manifest.id]?.let { reason -> error(reason) }
                opened.manifest.name
            }
        }

    fun uninstall(extensionId: String) {
        File(dir ?: return, "$extensionId.bit-extension").takeIf { it.exists() }?.delete()
        refresh()
    }

    /** Full songs for match resolution (delegates to the shared search). */
    suspend fun searchFullSongs(query: String): List<Song> =
        SharedExtensionBridges.searchSongs(query)
}
