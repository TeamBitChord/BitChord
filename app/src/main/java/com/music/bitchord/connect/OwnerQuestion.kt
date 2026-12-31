package com.music.bitchord.connect

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Another device asking to pair, or to be signed in; both screens show [code]. */
class PairingRequest(
    val name: String,
    val platform: String,
    val form: String,
    val code: String,
    /** A TV asking for this phone's account, rather than a computer asking to pair. */
    val signIn: Boolean = false,
) {
    // Its own, so that a press can only ever answer the request that was on the screen.
    private val answer = CompletableDeferred<Boolean>()

    fun accept() { answer.complete(true) }

    fun decline() { answer.complete(false) }

    internal suspend fun accepted(): Boolean = answer.await()
}

/** What this device's owner is being asked. One device asks at a time; another waits a little, then is told it is busy. */
internal class OwnerQuestion {
    private val turn = Mutex()
    private var accepted = false
    private val _shown = MutableStateFlow<PairingRequest?>(null)
    val shown: StateFlow<PairingRequest?> = _shown.asStateFlow()

    /** False when another device is still asking; after true, [release] ends the turn. */
    suspend fun take(): Boolean {
        repeat(20) {
            if (turn.tryLock()) return true
            delay(REST_MS / 10)
        }
        return false
    }

    /**
     * Anything but a yes is followed by a rest. Without it a device in the middle could try key after key
     * until its code is the right one, and a refused one could ask again under the owner's finger.
     * One that hung up has had its request cancelled, and is the very one to rest from.
     */
    suspend fun release() = withContext(NonCancellable) {
        if (!accepted) delay(REST_MS)
        accepted = false
        turn.unlock()
    }

    /** Shows [request] until it is answered: false too when nobody does, or once the device has [hungUp]. */
    suspend fun ask(request: PairingRequest, hungUp: Job): Boolean {
        val watch = hungUp.invokeOnCompletion { request.decline() }
        _shown.value = request
        try {
            accepted = withTimeoutOrNull(90_000) { request.accepted() } == true
        } finally {
            watch.dispose()
            _shown.value = null
        }
        return accepted
    }

    private companion object {
        const val REST_MS = 3_000L
    }
}
