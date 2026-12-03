package com.unsilence.app.ui.feed

import androidx.activity.compose.setContent
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.shared.CardDataFlow
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.flowOf
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class OwnDeletionPublishTest : EngagementPublishFixture() {
    private fun fixtureId() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private fun delete(id: String = note, pubkey: String = owner) =
        ui.runOnUiThread { vm.deleteEvent(id, pubkey) }

    @Test fun queuedDeletionKeepsPostAndSnapshotUntilAcceptance() {
        delete()
        val id = sent()
        assertNotNull("A queued deletion removed the original", store.getNostrEvent(note))
        assertNotNull(restoredStore().getNostrEvent(note))
        delete()
        ack(id, true)
        ui.waitUntil(4_000) { "Deletion request accepted" in notices }
        assertEquals(1, wire.size)
        assertNull(store.getNostrEvent(note))
        assertNull(restoredStore().getNostrEvent(note))
    }

    @Test fun rejectionUnreachableAndSigningRefusalKeepOriginal() {
        delete()
        ack(sent(), false)
        ui.waitUntil(4_000) { "Deletion request rejected" in notices }
        assertNotNull(store.getNostrEvent(note))
        socketAccepts = false
        delete()
        ui.waitUntil(4_000) { "Deletion request not sent" in notices }
        socketAccepts = true
        refuseSigning()
        delete()
        ui.waitUntil(4_000) { "Deletion request not signed" in notices }
        assertEquals(1, wire.size)
        assertNotNull(restoredStore().getNostrEvent(note))
    }

    @Test fun unrelatedOkDoesNotConfirmAndLateEchoStillRemovesPost() {
        delete()
        val id = sent()
        val unrelated = fixtureConnection("wss://unrelated.invalid") { true }
        ack(id, true, unrelated)
        ui.waitUntil(10_000) { "Deletion request unconfirmed" in notices }
        assertNotNull(restoredStore().getNostrEvent(note))
        val json = JSONArray(wire.single()).getJSONObject(1).toString()
        store.insert(NostrJson.decodeFromString<EventDto>(json).toNostrEvent(relay))
        assertNull(restoredStore().getNostrEvent(note))
        assertEquals(listOf("Deletion request unconfirmed"), notices.toList())
    }

    @Test fun echoedReplyDeletionBeforeOkLeavesParentAndOneSuccessNotice() {
        val reply = fixtureId()
        val tags = listOf(listOf("e", note, "", "root"))
        store.insert(EventDto(reply, owner, 1, "reply", 2, tags, "").toNostrEvent(relay))
        delete(reply)
        val id = sent()
        assertNotNull(store.getNostrEvent(reply))
        val json = JSONArray(wire.single()).getJSONObject(1).toString()
        store.insert(NostrJson.decodeFromString<EventDto>(json).toNostrEvent(relay))
        assertNull(store.getNostrEvent(reply))
        assertTrue(notices.isEmpty())
        ack(id, true)
        ui.waitUntil(4_000) { "Deletion request accepted" in notices }
        val restored = restoredStore()
        assertNull(restored.getNostrEvent(reply))
        assertNotNull(restored.getNostrEvent(note))
        assertEquals(listOf("Deletion request accepted"), notices.toList())
    }

    @Test fun oldSessionCannotApplyDeletion() {
        delete()
        val id = sent()
        gate.invalidateSession()
        ack(id, true)
        ui.waitUntil(4_000) { note !in vm.pendingDeletions.value }
        assertNotNull(store.getNostrEvent(note))
        assertTrue(notices.isEmpty())
    }

    @Test fun suppliedAuthorAndStoredAuthorMustBothBeCurrentOwner() {
        val other = fixtureId()
        val foreign = fixtureId()
        store.insert(EventDto(foreign, other, 1, "other", 1, emptyList(), "").toNostrEvent(relay))
        delete(note, other)
        delete("missing")
        delete(foreign, owner)
        ui.waitUntil(4_000) { notices.size == 3 }
        assertTrue(notices.containsAll(listOf("Delete failed — only your own events can be deleted",
            "Delete failed — event not found", "Delete failed — event author mismatch")))
        assertNotNull(store.getNostrEvent(foreign))
        assertTrue(wire.isEmpty())
    }

    @Test fun lastRecipientRelayCanAcceptAnAddressableDeletion() {
        val recipients = listOf(fixtureId(), fixtureId())
        val additional = (0..6).map { "wss://recipient-$it.invalid" }
        val blocked = additional.last()
        val sends = CopyOnWriteArrayList<String>()
        val registry = requireNotNull(connections)
        val peers = additional.associateWith { url ->
            fixtureConnection(url) { message ->
                if (message.startsWith("[\"EVENT\"")) sends.add(url)
                true
            }.also { it.connect(); check(registry.putIfAbsent(url, it) == null) }
        }
        try {
            recipients.forEachIndexed { index, recipient ->
                val urls = if (index == 0) additional.take(3) else additional.drop(3)
                store.insert(EventDto(recipient, recipient, 10002, "", 1,
                    urls.map { listOf("r", it, "read") }, "").toNostrEvent(relay))
            }
            store.addBlockedRelay(owner, blocked)
            val article = fixtureId()
            val tags = listOf(listOf("d", "article")) + recipients.map { listOf("p", it) }
            store.insert(EventDto(article, owner, 30023, "article", 2, tags, "").toNostrEvent(relay))
            delete(article)
            val id = sent()
            ui.waitUntil(4_000) { sends.size >= 6 }
            assertEquals(additional.take(6).toSet(), sends.toSet())
            val deletion = JSONArray(wire.single()).getJSONObject(1)
            assertEquals(5, deletion.getInt("kind"))
            val signedTags = deletion.getJSONArray("tags")
            assertEquals(listOf(listOf("e", article), listOf("k", "30023"), listOf("a", "30023:$owner:article")),
                (0 until signedTags.length()).map { signedTags.getJSONArray(it).let { tag -> listOf(tag.getString(0), tag.getString(1)) } })
            ack(id, false)
            assertNotNull(store.getNostrEvent(article))
            ack(id, true, peers.getValue(additional[5]))
            ui.waitUntil(4_000) { "Deletion request accepted" in notices }
            assertNull(store.getNostrEvent(article))
        } finally {
            store.removeBlockedRelay(owner, blocked)
            for ((url, peer) in peers) { registry.remove(url, peer); peer.close() }
        }
    }

    @Test fun dismissPendingReopenAndRetryAfterRejection() {
        val row = store.synthesizeFeedRow(requireNotNull(store.getNostrEvent(note)))
        ui.runOnUiThread {
            ui.activity.setContent {
                var open by remember { mutableStateOf(false) }
                val author = remember { CardDataFlow(flowOf<UserEntity?>(null)) { null } }
                UnsilenceTheme {
                    CompositionLocalProvider(LocalShowSnackbar provides { notices.add(it) }) {
                        TextButton(onClick = { open = true }) { Text("Post actions") }
                        PostActionsHost(
                            row = row.takeIf { open }, profileFlow = { author }, canDelete = { true },
                            onMuteUser = { error("unexpected mute") }, onReport = { _, _ -> error("unexpected report") },
                            pendingDeletions = vm.pendingDeletions,
                            onDelete = { vm.deleteEvent(it.id, it.pubkey) }, onDismiss = { open = false },
                        )
                    }
                }
            }
        }
        fun openConfirmation() {
            ui.onNodeWithText("Post actions").performClick()
            ui.onNodeWithText("Delete").performScrollTo().performClick()
            ui.onNodeWithText("Delete post?").assertExists()
        }
        openConfirmation()
        ui.onNodeWithText("Cancel").performClick()
        assertTrue(wire.isEmpty())
        openConfirmation()
        ui.onNodeWithText("Delete").performClick()
        val id = sent()
        ui.onNodeWithText("Deletion pending").assertIsNotEnabled()
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Post actions").performClick()
        ui.onNodeWithText("Deletion pending").assertIsNotEnabled()
        ui.onNodeWithText("Copy link").assertIsEnabled()
        ack(id, false)
        ui.waitUntil(4_000) { "Deletion request rejected" in notices }
        openConfirmation()
        ui.onNodeWithText("Delete").performClick()
        ack(sent(1), true)
        ui.waitUntil(4_000) { "Deletion request accepted" in notices }
        ui.onNodeWithText("Delete post?").assertDoesNotExist()
        assertNull(store.getNostrEvent(note))
    }
}
