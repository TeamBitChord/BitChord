package com.music.bitchord.ui.tv.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.ui.tv.components.TvDialog
import com.music.bitchord.ui.tv.components.TvDialogButton
import com.music.bitchord.ui.tv.components.TvListHeader
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.tvInitialFocus
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType

/** A computer on this network asking to pair: both screens show the same code. */
@Composable
fun TvPairingDialog(request: LanConnect.PairingRequest) {
    TvDialog(
        title = stringResource(R.string.connect_pair_title, request.name),
        message = stringResource(R.string.connect_pair_body, request.name),
        onDismissRequest = LanConnect::declinePairing,
    ) {
        Text(
            text = request.code.chunked(3).joinToString(" "),
            style = TvType.LargeTitle.copy(fontSize = 40.sp, lineHeight = 46.sp),
            color = TvGlass.TextPrimary,
        )
        Spacer(modifier = Modifier.height(21.dp))
        TvDialogButton(text = stringResource(R.string.connect_pair_accept), onClick = LanConnect::acceptPairing)
        Spacer(modifier = Modifier.height(6.dp))
        // Focus starts here: this appears unasked, and a stray press must not pair.
        TvDialogButton(
            text = stringResource(R.string.connect_pair_decline),
            onClick = LanConnect::declinePairing,
            initialFocus = true,
        )
    }
}

/** Whether the BitChord desktop app can find this TV, and the computers already paired with it. */
@Composable
fun TvConnectDialog(onDismiss: () -> Unit) {
    val enabled by LanConnect.enabled.collectAsState()
    val name by LanConnect.name.collectAsState()
    val peers by LanConnect.peers.collectAsState()
    val paired by LanConnect.paired.collectAsState()

    TvDialog(
        title = stringResource(R.string.connect_to_pc),
        message = if (paired.isEmpty()) {
            "On your computer, open BitChord → Devices → Pair a phone and choose “$name”. Then accept the code here."
        } else {
            "Computers you pair can play music on this TV and control it."
        },
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TvListRow(
                title = "Visible to Computers",
                value = if (enabled) "On" else "Off",
                modifier = Modifier.tvInitialFocus(),
                onClick = { LanConnect.setEnabled(!enabled) },
            )
            if (paired.isNotEmpty()) TvListHeader(stringResource(R.string.connect_your_pcs))
            paired.forEach { device ->
                TvListRow(
                    title = device.name,
                    subtitle = stringResource(
                        if (peers.any { it.id == device.id }) R.string.connect_peer_connected else R.string.connect_peer_away,
                    ),
                    value = stringResource(R.string.connect_forget),
                    onClick = { LanConnect.forget(device.id) },
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        TvDialogButton(text = stringResource(R.string.done), onClick = onDismiss)
    }
}
