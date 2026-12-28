package com.music.bitchord.extensions

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The manifest every `.bit-extension` package carries as `manifest.json`.
 *
 * A package is a plain ZIP holding this manifest plus the Lua
 * sources it names. [files] maps each payload path (every ZIP entry except
 * `manifest.json` itself, which cannot hash itself) to its lowercase
 * hex SHA-256, verified on install and on every load.
 *
 * Providers add no capabilities beyond these three; a package lists the
 * ones its entry module implements. Unknown capabilities are ignored so
 * old hosts stay forward-compatible.
 */
@Serializable
data class ExtensionManifest(
    val format: Int = 1,
    val id: String,
    val name: String,
    val version: String,
    /** Entry Lua file, relative to the package root, returning the provider table. */
    val entry: String,
    val capabilities: List<String> = emptyList(),
    /** Settings the host renders as a form; values stay with the host. */
    val settings: List<ExtensionSetting> = emptyList(),
    val files: Map<String, String> = emptyMap(),
) {
    companion object {
        const val FORMAT = 1
        const val MANIFEST_PATH = "manifest.json"
        val CAPABILITIES = setOf("library", "import", "canvas")
    }
}

@Serializable
data class ExtensionSetting(
    val key: String,
    val label: String,
    val hint: String = "",
    /** Secret values go to encrypted storage and render as passwords. */
    val secret: Boolean = false,
)

/** Why a package was refused, for the install UI. */
sealed interface ExtensionPackageError {
    data class NotAnExtension(val reason: String) : ExtensionPackageError
    data class BadManifest(val reason: String) : ExtensionPackageError
    data class HashMismatch(val path: String) : ExtensionPackageError
    data class MissingEntry(val path: String) : ExtensionPackageError
}
