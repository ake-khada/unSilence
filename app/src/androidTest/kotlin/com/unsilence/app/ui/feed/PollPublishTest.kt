package com.unsilence.app.ui.feed

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.unsilence.app.data.model.PollInfo
import com.unsilence.app.data.model.PollOption
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PollPublishTest : EngagementPublishFixture() {
    private val poll get() = PollInfo(listOf(PollOption("a", "Alpha"), PollOption("b", "Beta")), true, null, listOf(relay))

    private fun vote(choices: Set<String> = setOf("a"), endsAt: Long? = null, targets: List<String> = listOf(relay)) =
        ui.runOnUiThread { vm.votePoll(note, owner, choices, setOf("a", "b"), true, targets, endsAt) }

    private fun tally() = tallyPollVotes(runBlocking { vm.pollResponsesFlow(note).first() }, poll, 1, owner)

    private fun echo(index: Int = 0) {
        val json = JSONArray(wire[index]).getJSONObject(1).toString()
        store.insert(NostrJson.decodeFromString<EventDto>(json).toNostrEvent(relay))
    }

    @Test fun queuedVoteAndUpdateOnlyChangeTheTallyOnAcceptance() {
        store.insert(EventDto("0".repeat(64), owner, 1018, "", 2,
            listOf(listOf("e", note), listOf("response", "b")), "").toNostrEvent(relay))
        vote(setOf("a", "b"), targets = emptyList())
        val id = sent()
        ui.waitForIdle()
        assertNull("Pending response entered the store", store.getNostrEvent(id))
        assertEquals(setOf("b"), tally().ownChoices)
        assertNull(restoredStore().getNostrEvent(id))
        vote(setOf("b"))
        ack(id, true)
        ui.waitUntil(4_000) { "Vote confirmed" in notices }
        assertEquals(1, wire.size)
        assertEquals(note, restoredStore().getNostrEvent(id)?.rootId)
        assertEquals(setOf("a", "b"), tally().ownChoices)
        assertEquals(1, tally().totalVotes)
    }

    @Test fun unansweredVoteCanBeDiscoveredLater() {
        vote()
        val id = sent()
        ui.waitUntil(10_000) { "Vote unconfirmed" in notices }
        assertNull(store.getNostrEvent(id))
        assertEquals(0, tally().totalVotes)
        echo()
        assertEquals(setOf("a"), tally().ownChoices)
        assertEquals(listOf("Vote unconfirmed"), notices.toList())
    }

    @Test fun noQueueOrSignatureLeavesTheVoteUncounted() {
        socketAccepts = false
        vote()
        ui.waitUntil(4_000) { "Vote not sent" in notices }
        socketAccepts = true
        refuseSigning()
        vote()
        ui.waitUntil(4_000) { "Vote not signed" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, tally().totalVotes)
    }

    @Test fun onlyTheDeclaredTargetCanConfirmAndBlockingItDoesNotReroute() {
        val url = "wss://poll-fixture.invalid"
        val declared = fixtureConnection(url) { message -> wire.add(message); true }
        declared.connect()
        val registry = requireNotNull(connections)
        check(registry.putIfAbsent(url, declared) == null)
        try {
            vote(targets = listOf("$url/", url))
            val id = sent()
            ack(id, true)
            ack(id, false, declared)
            ui.waitUntil(4_000) { "Vote rejected" in notices }
            assertEquals(1, wire.size)
            assertNull(store.getNostrEvent(id))
            store.addBlockedRelay(owner, url)
            vote(targets = listOf(url))
            ui.waitUntil(4_000) { "Vote not sent" in notices }
            assertEquals(1, wire.size)
        } finally {
            store.removeBlockedRelay(owner, url)
            registry.remove(url, declared)
            declared.close()
        }
    }

    @Test fun expiredPollAndEmptySelectionDoNotSend() {
        vote(emptySet())
        vote(endsAt = 1)
        ui.waitUntil(4_000) { "This poll has ended" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, tally().totalVotes)
    }

    @Test fun expiredSessionCannotConfirmVote() {
        vote()
        val id = sent()
        gate.invalidateSession()
        ack(id, true)
        ui.waitUntil(4_000) { note !in vm.pendingVotes.value }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }

    @Test fun reactionCanCompleteWhileVoteIsOutstanding() {
        vote()
        val voteId = sent()
        tap()
        ack(sent(1), true)
        ui.waitUntil(4_000) { note in vm.reactions.value.confirmed }
        assertEquals(0, tally().totalVotes)
        ack(voteId, true)
        ui.waitUntil(4_000) { "Vote confirmed" in notices }
        assertEquals(1, tally().totalVotes)
    }

    @Test fun copiesLockSubmittedChoicesAndRejectionKeepsThemEditable() {
        ui.runOnUiThread {
            ui.activity.setContent {
                val actions = remember { vm.pollActionCallbacks() }
                UnsilenceTheme {
                    Column {
                        repeat(2) { PollCard(note, owner, 1, poll, relay, actions) }
                    }
                }
            }
        }
        ui.onAllNodesWithText("Alpha")[0].performClick()
        ui.onAllNodesWithText("Beta")[0].performClick()
        ui.onAllNodesWithText("Vote")[0].performClick()
        val id = sent()
        val pending = ui.onAllNodesWithText("Vote pending")
        pending.assertCountEquals(2)
        for (i in 0..1) {
            pending[i].assertIsNotEnabled()
            ui.onAllNodesWithText("Alpha")[i].assertIsOn().assertIsNotEnabled()
            ui.onAllNodesWithText("Beta")[i].assertIsOn().assertIsNotEnabled()
        }
        ui.onAllNodesWithText("0 voters", substring = true).assertCountEquals(2)
        ack(id, false)
        ui.waitUntil(4_000) { "Vote rejected" in notices }
        ui.onAllNodesWithText("Alpha")[0].assertIsOn().assertIsEnabled()
        ui.onAllNodesWithText("Vote")[0].assertIsEnabled().performClick()
        ack(sent(1), true)
        ui.waitUntil(4_000) { "Vote confirmed" in notices }
        ui.onAllNodesWithText("1 voter", substring = true).assertCountEquals(2)
    }
}
