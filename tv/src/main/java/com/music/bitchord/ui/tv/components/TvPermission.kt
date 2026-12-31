package com.music.bitchord.ui.tv.components

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.music.bitchord.ui.tv.dialogs.findActivity

/** No one answers a question this fast: Android refused without showing it. */
private const val UNASKED_MS = 1_000L

/**
 * Asks for [permission]. Refused twice, or for good, Android no longer shows the question, and only the
 * app's page in the TV's settings can still allow it, so that opens instead.
 */
@Composable
internal fun rememberTvPermission(permission: String, onGranted: () -> Unit): () -> Unit {
    val activity = LocalContext.current.findActivity()
    var askedAt by remember { mutableLongStateOf(0L) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val unasked = SystemClock.elapsedRealtime() - askedAt < UNASKED_MS
        when {
            granted -> onGranted()
            activity != null && unasked && !activity.shouldShowRequestPermissionRationale(permission) -> runCatching {
                activity.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
                )
            }
        }
    }
    return {
        askedAt = SystemClock.elapsedRealtime()
        launcher.launch(permission)
    }
}
