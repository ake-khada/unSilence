package com.unsilence.app.data.memory

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.relay.hasValidCanonicalSignature
import com.unsilence.app.data.relay.stubTimelineServiceProvider
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import java.io.DataInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContactListReplacementTest {
    @get:Rule val folder = TemporaryFolder()
    private val crypto = ZapCryptoTestFixture()
    private val author = crypto.sender.pubkey
    private val subject = crypto.recipient.pubkey
    private fun store() = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())

    private suspend fun signed(time: Long, follows: Boolean, label: String = "") = crypto.signedEvent(
        crypto.sender, 3, if (follows) listOf(listOf("p", subject)) else emptyList(), label, createdAt = time,
    ).also { assertTrue(it.hasValidCanonicalSignature()) }.toNostrEvent("wss://fixture.invalid")

    @Test fun liveListsChooseTheSameSignedWinnerInEitherOrder() = runBlocking {
        val pair = listOf(signed(100, true), signed(100, false)).sortedBy { it.id }
        val follows = pair.first().tags.isNotEmpty()
        for (order in listOf(pair, pair.reversed())) {
            val store = store()
            order.forEach { store.updateFollows(it) }
            assertEquals(follows, author in store.followersOf(subject))
            assertNull(store.getFollowsSnapshot(author)?.retainedContactList)
            store.updateFollows(signed(101, !follows))
            order.forEach { store.updateFollows(it) }
            assertEquals(!follows, author in store.followersOf(subject))
            assertEquals(101L, store.getFollowsCreatedAt(author))
        }
    }

    @Test fun ownerMetadataAndMembershipComeFromTheSameWinningEvent() = runBlocking {
        val pair = listOf(signed(100, true, "one"), signed(100, true, "two")).sortedBy { it.id }
        for (order in listOf(pair, pair.reversed())) {
            val store = store().apply { ownPubkey = author }
            order.forEach { store.insert(it) }
            val snapshot = requireNotNull(store.getPublishableFollowsSnapshot(author))
            assertEquals(setOf(subject), snapshot.follows)
            assertEquals(pair.first().id, snapshot.retainedContactList?.id)
            assertEquals(pair.first().content, snapshot.retainedContactList?.content)
        }
    }

    @Test fun signedVersionCanReplaceAnUnversionedListAndSurvivesRollback() = runBlocking {
        val pair = listOf(signed(100, true), signed(100, false)).sortedBy { it.id }
        val store = store().apply { ownPubkey = author }
        store.updateFollows(author, emptySet(), 100)
        store.updateFollows(pair.first())
        val previous = requireNotNull(store.getPublishableFollowsSnapshot(author))
        assertEquals(pair.first().id, previous.retainedContactList?.id)
        val edited = previous.follows + "a".repeat(64)
        assertTrue(store.applyOptimisticFollows(author, previous, edited, 101))
        assertTrue(store.revertOptimisticFollows(author, edited, 101, previous))
        store.updateFollows(pair.last())
        assertEquals(previous, store.getPublishableFollowsSnapshot(author))
    }

    @Test fun losingUpdateDoesNotInvalidateAnInFlightEdit() = runBlocking {
        val pair = listOf(signed(100, true, "one"), signed(100, true, "two")).sortedBy { it.id }
        val store = store().apply { ownPubkey = author }
        store.updateFollows(pair.first())
        val captured = requireNotNull(store.getPublishableFollowsSnapshot(author))
        store.updateFollows(pair.last())
        assertTrue(store.applyOptimisticFollows(author, captured, emptySet(), 101))
        assertEquals(pair.first().id, store.getOwnContactListEvent()?.id)
    }

    @Test fun optimisticEchoAndLateAcceptanceCannotReplaceAnEarlierWinningId() = runBlocking {
        val pair = listOf(signed(100, true, "one"), signed(100, true, "two")).sortedBy { it.id }
        val store = store().apply { ownPubkey = author }
        store.updateFollows(signed(99, false))
        val previous = requireNotNull(store.getPublishableFollowsSnapshot(author))
        assertTrue(store.applyOptimisticFollows(author, previous, setOf(subject), 100))
        store.updateFollows(pair.first())
        assertEquals(pair.first().id, store.getPublishableFollowsSnapshot(author)?.retainedContactList?.id)
        assertFalse(store.retainAcceptedOwnContactList(pair.last()))
        assertTrue(store.retainAcceptedOwnContactList(pair.first()))
        assertEquals(pair.first().id, store.getOwnContactListEvent()?.id)
    }

    @Test fun acceptedBeforeEchoKeepsTheSignedWinnerAndLegacyOwnerCanRecoverMetadata() = runBlocking {
        val pair = listOf(signed(100, true, "one"), signed(100, true, "two")).sortedBy { it.id }
        val store = store().apply { ownPubkey = author }
        store.updateFollows(author, setOf(subject), 100)
        assertNull(store.getPublishableFollowsSnapshot(author))
        store.updateFollows(pair.last())
        assertEquals(pair.last().id, store.getPublishableFollowsSnapshot(author)?.retainedContactList?.id)
        assertTrue(store.retainAcceptedOwnContactList(pair.first()))
        store.updateFollows(pair.last())
        assertEquals(pair.first().id, store.getOwnContactListEvent()?.id)
    }

    @Test fun restoredOwnersKeepSignedIdsAndOtherRestoredListsKeepTheirSetOnTies() = runBlocking {
        val pair = listOf(signed(100, false), signed(100, true)).sortedBy { it.id }
        for (own in listOf(true, false)) {
            val account = if (own) author else subject
            val store = store().apply { ownPubkey = account }
            // Only a signed owner list persists its ID. Other lists store just the derived set.
            val original = if (own) pair.first() else pair.last()
            store.updateFollows(original)
            val file = folder.newFile()
            file.outputStream().use { store.saveSnapshotBinary(it) }
            val restored = store().apply { ownPubkey = account }
            DataInputStream(file.inputStream().buffered()).use { restored.restoreSnapshotBinary(it) }
            restored.updateFollows(if (own) pair.last() else pair.first())
            assertEquals(store.getFollows(author), restored.getFollows(author))
            if (own) assertEquals(original.id, restored.getOwnContactListEvent()?.id)
            restored.updateFollows(signed(101, true))
            assertEquals(101L, restored.getFollowsCreatedAt(author))
            assertTrue(author in restored.followersOf(subject))
        }
    }

    @Test fun verificationStillNeedsTheIndexThatReturnedTheFollow() = runBlocking {
        val follow = signed(100, true)
        val unfollow = signed(101, false)
        val store = store()
        store.updateFollows(follow)
        // The other indexes still have yesterday's list. The original source has since changed.
        repeat(3) { store.updateFollows(follow) }
        assertTrue(author in store.followersOf(subject))
        store.updateFollows(unfollow)
        assertFalse(author in store.followersOf(subject))
    }
}
