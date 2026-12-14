package com.unsilence.app.ui.thread

import com.unsilence.app.data.relay.*
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ThreadReplyDeliveryTest {
    private val author = NostrSignerSync(KeyPair())
    private val reader = NostrSignerSync(KeyPair())
    private val audience = ReplyAudience("ab".repeat(32), "cd".repeat(32), reader.pubKey)
    private val packets = sealThreadReply(author, audience, "Body never public", 1_790_000_000L)
    private val mine = listOf("wss://mine.example")
    private val theirs = listOf("wss://theirs.example")
    private val copies = PendingCopies(author.pubKey, packets, theirs, mine)

    @Test fun retryOnlySendsMissingCiphertextWithoutPublishingAnythingElse() = runTest {
        for (first in listOf(packets.recipient, packets.sender)) {
            val attempt = PendingCopies(author.pubKey, packets, theirs, mine)
            val sent = mutableListOf<String>()
            val visits = mutableListOf<Set<String>>()
            suspend fun trySend() = sendConfirmedReply(attempt, { true }) { pending, _ ->
                visits += pending.remaining().keys
                val events = pending.remaining().values.flatten().distinctBy { it.id }
                for (event in events) {
                    assertEquals(1059, event.kind)
                    assertFalse(toEventJson(event).contains("Body never public"))
                    sent += event.id
                }
                pending.acknowledge(if (visits.size == 1) first.id else events.single().id)
            }
            assertFalse(trySend())
            assertEquals(first === packets.recipient, attempt.recipientAccepted)
            assertTrue(trySend())
            assertTrue(attempt.complete)
            assertTrue(trySend())
            val missing = if (first === packets.recipient) packets.sender else packets.recipient
            assertEquals(listOf(packets.recipient.id, packets.sender.id, missing.id), sent)
            assertEquals(listOf((mine + theirs).toSet(), (if (first === packets.recipient) mine else theirs).toSet()), visits)
        }
    }

    @Test fun missingInboxStopsBeforeSigning() {
        assertNotNull(ReplyPlan(audience, emptyList(), mine).problem)
        assertNotNull(ReplyPlan(audience, theirs, emptyList()).problem)
        assertNull(ReplyPlan(audience, theirs, mine).problem)
    }

    @Test fun anInterruptedInboxCheckOffersRetryBeforeSigning() {
        assertEquals("Couldn’t check this person’s private inbox. Try again.", ReplyPlan(audience, null, mine).problem)
        assertEquals("Couldn’t check your private inbox. Try again.", ReplyPlan(audience, theirs, null).problem)
        assertEquals("Couldn’t find your private inbox.", ReplyPlan(audience, theirs, emptyList()).problem)
    }

    @Test fun sessionChangeStopsDeliveryAndLateAcceptanceCannotComplete() = runTest {
        var active = false
        assertFalse(sendConfirmedReply(copies, { active }) { _, _ -> error("stale") })
        active = true
        assertFalse(sendConfirmedReply(copies, { active }) { pending, _ ->
            pending.acknowledge(packets.recipient.id)
            pending.acknowledge(packets.sender.id)
            active = false
        })
        assertTrue(copies.complete)
    }

    @Test fun unrelatedIdsCannotAcknowledgeARecipient() = runTest {
        copies.acknowledge(author.pubKey)
        assertFalse(sendConfirmedReply(copies, { true }) { _, _ -> })
        assertFalse(copies.recipientAccepted)
        assertFalse(copies.senderAccepted)
        assertTrue(copies.unconfirmedMessage().contains("may have arrived"))
    }

    @Test fun retryOffersOnlyOwnRelaysStillNeededForAnOutstandingCopy() {
        val shared = "wss://shared.example"
        val pending = PendingCopies(author.pubKey, packets, theirs + shared, mine + shared)
        assertEquals(mine + shared, pending.authRelays)
        pending.acknowledge(packets.sender.id)
        assertEquals(listOf(shared), pending.authRelays)
        pending.acknowledge(packets.recipient.id)
        assertTrue(pending.authRelays.isEmpty())
    }

    @Test fun specificRefusalsFollowOnlyOutstandingCopiesAndTheCurrentAttempt() {
        copies.acknowledge(packets.sender.id, InboxWrite.Rejected)
        assertTrue(copies.unconfirmedMessage().contains("rejected"))
        copies.acknowledge(packets.sender.id, InboxWrite.AuthRequired)
        copies.acknowledge(packets.sender.id, InboxWrite.Rejected)
        assertTrue(copies.unconfirmedMessage().contains("requires authentication"))
        copies.acknowledge(packets.sender.id)
        copies.acknowledge(packets.sender.id, InboxWrite.AuthRequired)
        assertNull(copies.failure)
        copies.acknowledge(packets.recipient.id, InboxWrite.AuthFailed)
        assertTrue(copies.unconfirmedMessage().contains("authenticate"))
        assertTrue(copies.unconfirmedMessage().contains("Your copy was accepted"))
        copies.beginAttempt()
        assertEquals("Your copy was accepted. Recipient’s copy unconfirmed.", copies.unconfirmedMessage())
        copies.acknowledge(packets.recipient.id, InboxWrite.Restricted)
        assertTrue(copies.unconfirmedMessage().contains("denied permission"))
    }
}
