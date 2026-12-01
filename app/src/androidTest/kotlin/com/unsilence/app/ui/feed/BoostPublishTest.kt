package com.unsilence.app.ui.feed

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.toNostrEvent
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class BoostPublishTest : EngagementPublishFixture() {
    private fun boost(target: String = note) = ui.runOnUiThread { vm.repost(target, owner, relay) }
    private fun count(target: String = note) = restoredCount(target, boost = true)

    @Test fun boostAndUndoCommitOnlyAfterAcceptance() {
        boost()
        val added = sent()
        assertNull("A queued boost must not enter the store before acceptance", store.getNostrEvent(added))
        assertEquals(0, count())
        boost()
        ack(added, true)
        ui.waitUntil(4_000) { "Boosted" in notices }
        assertEquals(1, wire.size)
        assertEquals(1, count())
        boost()
        val removal = sent(1)
        assertEquals(5, JSONArray(wire[1]).getJSONObject(1).getInt("kind"))
        assertEquals(1, count())
        ack(removal, false)
        ui.waitUntil(4_000) { "Boost removal rejected" in notices }
        assertEquals(1, count())
        boost()
        ack(sent(2), true)
        ui.waitUntil(4_000) { "Boost removed" in notices }
        assertEquals(0, count())
    }

    @Test fun rejectionAndZeroQueuedSendsPreserveCounts() {
        boost()
        ack(sent(), false)
        ui.waitUntil(4_000) { "Boost rejected" in notices }
        assertEquals(0, count())
        socketAccepts = false
        boost()
        ui.waitUntil(3_000) { "Boost not sent" in notices }
        assertEquals(1, wire.size)
        assertEquals(0, count())
    }

    @Test fun timeoutAllowsLateRelayEcho() {
        boost()
        val id = sent()
        ui.waitUntil(9_000) { "Boost unconfirmed" in notices }
        assertNull(store.getNostrEvent(id))
        assertEquals(0, count())
        val echo = NostrJson.decodeFromString<EventDto>(JSONArray(wire.single()).getJSONObject(1).toString())
        store.insert(echo.toNostrEvent(relay))
        assertEquals(1, count())
    }

    @Test fun signingRefusalNeverConfirmsTheBoost() {
        refuseSigning()
        boost()
        ui.waitUntil(3_000) { "Boost not signed" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, count())
    }

    @Test fun bothCopiesShowPendingAndQuoteRemainsAvailable() {
        var quoted: String? = null
        ui.runOnUiThread {
            ui.activity.setContent {
                val state by vm.reposts.collectAsState()
                UnsilenceTheme {
                    CompositionLocalProvider(LocalShowSnackbar provides { notices.add(it) }) {
                        Column {
                            for (id in listOf(note, note, "another")) {
                                EventActionBar(
                                    noteId = id, replyCount = 0, repostCount = 0, reactionCount = 0, zapTotalSats = 0,
                                    hasReacted = false, hasReposted = id in state.confirmed, repostPending = id in state.pending,
                                    hasZapped = false, isNwcConfigured = false, isZapLoading = false,
                                    extraZapSats = 0, zapFlash = null, onChevronTap = {}, onNoteClick = {},
                                    onComment = {}, onReact = {}, onReactLongPress = {}, onReactWithEmoji = {},
                                    onRepost = { vm.repost(id, owner, relay) }, onQuote = { quoted = it },
                                    onZap = {}, onSaveNwcUri = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        ui.onAllNodesWithContentDescription("Reposts")[0].performClick()
        ui.onNodeWithContentDescription("Boost").performClick()
        val id = sent()
        val pendingButtons = ui.onAllNodesWithContentDescription("Boost update pending")
        pendingButtons.assertCountEquals(2)
        ui.onAllNodesWithContentDescription("Reposts").assertCountEquals(1)
        pendingButtons[1].performClick()
        ui.onNodeWithContentDescription("Boost").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Quote").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(note, quoted) }
        assertTrue(notices.isEmpty())
        ack(id, true)
        ui.waitUntil(4_000) { "Boosted" in notices }
        assertEquals(listOf("Boosted"), notices.toList())
    }

    @Test fun previousSessionCannotConfirmBoost() {
        boost()
        val id = sent()
        ui.waitUntil { note in vm.reposts.value.pending }
        gate.invalidateSession()
        ack(id, true)
        ui.waitUntil { note !in vm.reposts.value.pending }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }

    @Test fun articleBoostKeepsItsCoordinateAndUndoTargetsTheOwnRepost() {
        val article = "a".repeat(64)
        store.insert(EventDto(article, owner, 30023, "article", 1, listOf(listOf("d", "fixture")), "").toNostrEvent(relay))
        boost(article)
        val id = sent()
        val event = JSONArray(wire.single()).getJSONObject(1)
        assertEquals(16, event.getInt("kind"))
        val tags = event.getJSONArray("tags")
        assertTrue((0 until tags.length()).map(tags::getJSONArray).any {
            it.optString(0) == "a" && it.optString(1) == "30023:$owner:fixture"
        })
        ack(id, true)
        ui.waitUntil(4_000) { "Boosted" in notices }
        assertEquals(article, store.getNostrEvent(id)?.rootId)
        boost(article)
        val deletion = sent(1)
        val deleted = JSONArray(wire[1]).getJSONObject(1).getJSONArray("tags")
        assertEquals(listOf(id), (0 until deleted.length()).map(deleted::getJSONArray)
            .filter { it.optString(0) == "e" }.map { it.getString(1) })
        ack(deletion, true)
        ui.waitUntil(4_000) { "Boost removed" in notices }
        assertEquals(0, count(article))
    }

    @Test fun pendingReactionAndBoostAreIndependent() {
        boost()
        val repost = sent()
        tap()
        val reaction = sent(1)
        boost()
        tap()
        ack(reaction, true)
        ui.waitUntil(4_000) { note in vm.reactions.value.confirmed }
        assertEquals(0, count())
        ack(repost, true)
        ui.waitUntil(4_000) { "Boosted" in notices }
        assertEquals(2, wire.size)
        assertEquals(1, count())
    }
}
