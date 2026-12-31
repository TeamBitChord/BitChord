package com.music.bitchord.connect

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OwnerQuestionTest {
    private val question = OwnerQuestion()
    private val connected = CompletableDeferred<Unit>()

    private fun request(name: String) = PairingRequest(name, platform = "android", form = "tv", code = "123456")

    private fun TestScope.asking(request: PairingRequest) =
        async { question.ask(request, connected) }.also { runCurrent() }

    @Test
    fun `a second device is turned away while the first is asking`() = runTest {
        assertTrue(question.take())
        assertFalse(question.take())
    }

    @Test
    fun `after a yes the next device can ask at once`() = runTest {
        question.take()
        val here = request("Here")
        val answer = asking(here)
        here.accept()
        assertTrue(answer.await())
        question.release()
        assertTrue(question.take())
        assertEquals(0L, currentTime)
    }

    /** A device in the middle hangs up on a code that doesn't match and asks again: the wait is for that one. */
    @Test
    fun `without a yes the next device waits, also when the last one is gone`() = runTest {
        question.take()
        val gone = launch {
            try {
                awaitCancellation()
            } finally {
                question.release()
            }
        }
        runCurrent()
        gone.cancel()
        assertTrue(question.take())
        assertTrue(currentTime >= 3_000L)
    }

    @Test
    fun `an answer counts only for the request it was given to`() = runTest {
        val gone = request("Gone")
        gone.decline()
        assertFalse(asking(gone).await())

        val here = request("Here")
        val answer = asking(here)
        assertSame(here, question.shown.value)
        gone.accept()
        here.decline()
        assertFalse(answer.await())
        assertNull(question.shown.value)
    }

    @Test
    fun `a device that hangs up takes its question with it`() = runTest {
        val answer = asking(request("Here"))
        connected.complete(Unit)
        assertFalse(answer.await())
        assertNull(question.shown.value)
    }
}
