package com.unsilence.app.ui.feed

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.toNostrEvent
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ReactionPublishTest : EngagementPublishFixture() {
    @Test fun onlyAcknowledgedReactionsSurviveSnapshotAndRestore() {
        ui.onNodeWithContentDescription("Reactions").performClick()
        val id = sent()
        ui.onNodeWithContentDescription("Reaction update pending").assertIsNotEnabled()
        assertNull("Pending reaction entered the store before relay OK", store.getNostrEvent(id))
        assertEquals(0, restoredCount())
        tap()
        ack(id, true)
        ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
        assertEquals(1, wire.size)
        assertEquals(1, restoredCount())
    }

    @Test fun rejectedEmojiAndRejectedUnlikePreserveConfirmedState() {
        tap("👍")
        ack(sent(), false)
        ui.waitUntil(4_000) { "Reaction rejected" in notices }
        assertEquals(0, restoredCount())
        tap()
        ack(sent(1), true)
        ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
        tap()
        val deletion = sent(2)
        assertEquals(5, JSONArray(wire[2]).getJSONObject(1).getInt("kind"))
        ack(deletion, false)
        ui.waitUntil(4_000) { "Reaction removal rejected" in notices }
        assertEquals(1, restoredCount())
        tap()
        ack(sent(3), true)
        ui.waitUntil(5_000) { store.reactionCount(note) == 0 }
        assertEquals(0, restoredCount())
    }

    @Test fun timeoutAllowsLaterVerifiedReactionToEnterNormally() {
        tap()
        val id = sent()
        ui.waitUntil(9_000) { "Reaction unconfirmed" in notices }
        assertNull(store.getNostrEvent(id))
        assertEquals(0, restoredCount())
        val relayEvent = com.unsilence.app.data.relay.NostrJson.decodeFromString<EventDto>(
            JSONArray(wire.single()).getJSONObject(1).toString())
        store.insert(relayEvent.toNostrEvent(relay))
        assertEquals(1, restoredCount())
    }

    @Test fun unreachableSocketFinishesWithoutAnAcknowledgementDeadline() {
        socketAccepts = false
        tap()
        ui.waitUntil(3_000) { "Reaction not sent" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, restoredCount())
    }

    @Test fun unavailableSignerRestoresTheButtonWithoutDispatch() {
        refuseSigning()
        tap()
        ui.waitUntil(3_000) { "Reaction not signed" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, restoredCount())
    }

    @Test fun exceptionBeforeDispatchIsReportedAsNotSent() {
        val target = "5".repeat(64)
        var fail = false
        val tags = object : AbstractList<List<String>>() {
            override val size get() = if (fail) error("Fixture tag read failed") else 0
            override fun get(index: Int): List<String> = throw IndexOutOfBoundsException()
        }
        store.insert(EventDto(target, owner, 1, "", 1, emptyList(), "").toNostrEvent(relay).copy(tags = tags))
        try {
            fail = true
            ui.runOnUiThread { vm.react(target, owner) }
            ui.waitUntil(3_000) { "Reaction not sent" in notices }
            assertTrue(wire.isEmpty())
        } finally { fail = false }
    }

    @Test fun aThrowingSocketDoesNotHideAnotherTargetsAcceptance() {
        val badRelay = "wss://throwing-fixture.invalid"
        val bad = fixtureConnection(badRelay) { throw IllegalStateException("Fixture send failed") }
        val registry = requireNotNull(connections)
        bad.connect()
        check(registry.putIfAbsent(badRelay, bad) == null)
        try {
            store.insert(EventDto("6".repeat(64), owner, 10002, "", 2,
                listOf(listOf("r", badRelay), listOf("r", relay)), "").toNostrEvent(""))
            tap()
            ack(sent(), true)
            ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
            assertEquals(1, restoredCount())
        } finally {
            registry.remove(badRelay, bad)
            bad.close()
        }
    }

    @Test fun clearedCredentialsSilenceAnAcknowledgementBeforeTeardownStarts() {
        tap()
        val id = sent()
        ui.waitUntil { note in vm.reactions.value.pending }
        ui.activity.keyManager.clear()
        ack(id, true)
        ui.waitUntil { note !in vm.reactions.value.pending }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }

    @Test fun acknowledgementFromThePreviousSessionCannotCommit() {
        tap()
        val id = sent()
        ui.waitUntil { note in vm.reactions.value.pending }
        gate.invalidateSession()
        ack(id, true)
        ui.waitUntil(5_000) { note !in vm.reactions.value.pending }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }
}
