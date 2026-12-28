package com.music.bitchord.extensions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Placeholder shown where an in-tree provider UI would live.
 * A provider extension replaces these slots with its own screens
 * (library, import dialog, login WebView, canvas auth) and registers
 * itself via [ExtensionHost]. Core ships the slots, not the provider.
 */
@Composable
fun ExtensionLibrarySlot(
    providerId: String,
    modifier: Modifier = Modifier,
    onOpenPlaylist: (ExtensionPlaylist) -> Unit = {},
) {
    val libs = ExtensionRegistry.libraries()
    val lib = libs.firstOrNull { it.providerId == providerId }
    Column(modifier.padding(16.dp)) {
        Text(
            if (lib == null) "No provider extension installed"
            else "Provider extension: ${lib.displayName}",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "Install a $providerId extension to browse its library here. See docs/PROVIDER-EXTENSION.md.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun ExtensionAuthSlot(providerId: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(16.dp)) {
        Text("Sign in moved to the $providerId extension", style = MaterialTheme.typography.titleMedium)
        Text(
            "Core no longer ships a login WebView. The extension owns auth.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
