package com.unsilence.app.data.repository

import com.unsilence.app.ui.feed.ENGAGEMENT_ACK_TIMEOUT_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RelayPublishOutcomeTest {
    private val first = "wss://first.example"
    private val second = "wss://second.example"

    @Test fun onlyQueuedTargetsCanConfirmEvenWhenTheReplyArrivesDuringDispatch() = runTest {
        lateinit var reply: (String, Boolean, String) -> Unit
        var registered = false
        val outcome = awaitPublishOutcome(setOf(first, second), ENGAGEMENT_ACK_TIMEOUT_MS,
            register = { registered = true; reply = it }, unregister = { registered = false },
            dispatch = {
                assertTrue(registered)
                reply(first, true, "")
                reply("wss://unrelated.example", true, "")
                reply(second, false, "")
                setOf(second)
            })
        assertEquals(RelayPublishOutcome.Rejected, outcome)
        assertFalse(registered)
        assertEquals(0, testScheduler.currentTime)
    }

    @Test fun duplicatedRejectionCannotOutvoteAnotherTargetsAcceptance() = runTest {
        lateinit var reply: (String, Boolean, String) -> Unit
        val outcome = awaitPublishOutcome(setOf(first, second), ENGAGEMENT_ACK_TIMEOUT_MS,
            register = { reply = it }, unregister = {},
            dispatch = {
                reply(first, false, "")
                reply(first, false, "")
                reply(second, true, "")
                setOf(first, second)
            })
        assertEquals(RelayPublishOutcome.Accepted, outcome)
        assertEquals(0, testScheduler.currentTime)
    }

    @Test fun noQueuedSendFinishesImmediatelyAndASilentQueuedTargetGetsSixSeconds() = runTest {
        for (sent in listOf(emptySet(), setOf(first, second))) {
            lateinit var reply: (String, Boolean, String) -> Unit
            val outcome = awaitPublishOutcome(setOf(first, second), ENGAGEMENT_ACK_TIMEOUT_MS,
                register = { reply = it }, unregister = {},
                dispatch = { reply(first, false, ""); sent })
            if (sent.isEmpty()) {
                assertEquals(RelayPublishOutcome.NotSent, outcome)
                assertEquals(0, testScheduler.currentTime)
            } else {
                assertEquals(RelayPublishOutcome.Unconfirmed, outcome)
                assertEquals(6_000, testScheduler.currentTime)
            }
        }
    }

    @Test fun cancellationDuringDispatchUnregistersTheEventCallback() = runTest {
        val started = CompletableDeferred<Unit>()
        var registered = false
        val attempt = async {
            awaitPublishOutcome(setOf(first), ENGAGEMENT_ACK_TIMEOUT_MS,
                register = { registered = true }, unregister = { registered = false },
                dispatch = { started.complete(Unit); awaitCancellation() })
        }
        started.await()
        attempt.cancelAndJoin()
        assertFalse(registered)
    }
}
