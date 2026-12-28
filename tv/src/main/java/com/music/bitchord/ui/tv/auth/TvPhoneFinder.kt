package com.music.bitchord.ui.tv.auth

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.music.bitchord.connect.ConnectError
import com.music.bitchord.connect.ConnectMessage
import com.music.bitchord.connect.ConnectProtocol
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.connect.SignInHandoff
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import java.net.Inet4Address
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A phone on this network whose BitChord can sign this TV in. */
data class TvPhone(val name: String, val host: String, val port: Int)

/** The phones here now, by the "signin" mark they advertise; computers never do, and nor do other TVs. */
fun findPhones(context: Context): Flow<List<TvPhone>> = callbackFlow {
    val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    if (nsd == null) {
        send(emptyList())
        awaitClose()
        return@callbackFlow
    }
    val phones = LinkedHashMap<String, TvPhone>()
    val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            found.trySend(info)
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            launch { if (phones.remove(info.serviceName) != null) send(phones.values.toList()) }
        }
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }
    // One at a time: Android refuses a second lookup while one is running.
    launch {
        for (info in found) {
            nsd.resolve(info)?.let { phones[info.serviceName] = it }
            send(phones.values.toList())
        }
    }
    runCatching { nsd.discoverServices(ConnectProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
}

@Suppress("DEPRECATION") // Its replacement needs Android 14, and TVs older than that are the common case.
private suspend fun NsdManager.resolve(info: NsdServiceInfo): TvPhone? = suspendCancellableCoroutine { waiting ->
    resolveService(
        info,
        object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = waiting.resume(null)
            override fun onServiceResolved(info: NsdServiceInfo) {
                val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                // shortcut: IPv4 only, until a home network without it turns up.
                val host = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                waiting.resume(host?.takeIf { "signin" in info.attributes }?.let { TvPhone(info.serviceName, it, info.port) })
            }
        },
    )
}

/** Asks [phone] for its account: a SignInAccount once its owner approves, or the [ConnectError] that ended it. */
internal suspend fun signInFrom(phone: TvPhone, onCode: (String) -> Unit): ConnectMessage {
    val client = HttpClient(CIO) { install(WebSockets) }
    var ws: WebSocketSession? = null
    return try {
        ws = client.webSocketSession(host = phone.host, port = phone.port, path = ConnectProtocol.PATH)
        SignInHandoff.ask(ws, LanConnect.name.value.ifBlank { "BitChord TV" }, onCode)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ConnectError("failed")
    } finally {
        // Said out loud, so a request given up on here leaves the phone's screen too.
        withContext(NonCancellable) { withTimeoutOrNull(1_000) { runCatching { ws?.close() } } }
        ws?.cancel()
        client.close()
    }
}
