package com.unsilence.app.data.memory

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.relay.stubTimelineServiceProvider
import java.io.DataInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OwnDeletionSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reactionRemovedWhileSaving() = removeDuringWrite(7)
    @Test fun boostRemovedWhileSaving() = removeDuringWrite(6)
    @Test fun savingDuringReactionRemoval() = saveDuringRemoval(7)
    @Test fun savingDuringBoostRemoval() = saveDuringRemoval(6)
    @Test fun savingDuringOwnPostDeletion() = saveDuringRemoval(1)
    @Test fun siblingReactionSurvivesRemoval() = saveDuringRemoval(7, keepSibling = true)

    private val source = newStore()
    private val target = "post"

    private fun newStore() = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        .apply { ownPubkey = "owner" }

    private fun event(kind: Int, id: String = "action") = NostrEvent(
        id = id, pubkey = "owner", kind = kind, content = if (kind == 7) "+" else "",
        createdAt = 100, tags = listOf(listOf("e", target), listOf("p", "recipient")),
        sig = "", relayUrl = "", replyToId = null, rootId = target,
        hasContentWarning = false, contentWarningReason = null, firstSeenAt = 100, relaysSeen = mutableSetOf(),
    )

    private fun remove(action: NostrEvent) {
        source.insert(event(5, "delete").copy(tags = listOf(listOf("e", action.id))))
    }

    // A large retained contact list writes directly through the 8 KiB stream buffer,
    // after the early heart/boost fields and before the event section is written.
    private fun removeDuringWrite(kind: Int) = runBlocking {
        val action = event(kind)
        source.insert(action)
        val marker = "m".repeat(12_000)
        source.insert(event(3, "contacts").copy(content = marker, tags = emptyList()))
        val file = temp.newFile()
        var removed = false
        object : FileOutputStream(file) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (!removed && length == marker.length && bytes[offset] == 'm'.code.toByte()) {
                    removed = true
                    remove(action)
                }
                super.write(bytes, offset, length)
            }
        }.use { source.saveSnapshotBinary(it) }
        assertTrue("Deletion ran during the retained contact-list write", removed)
        val restored = newStore()
        DataInputStream(file.inputStream().buffered()).use { restored.restoreSnapshotBinary(it) }
        // An overlapping save may capture either complete state.
        val retained = restored.getNostrEvent(action.id) != null
        assertEquals(retained, restored.isOwnEngaged(target))
        assertEquals(if (retained) 1 else 0, count(restored, kind))
        assertEquals(!retained, restored.isDeleted(action))
        assertState(roundTrip(), action, false)
    }

    private fun saveDuringRemoval(kind: Int, keepSibling: Boolean = false) {
        val action = event(kind)
        if (keepSibling) source.insert(event(7, "sibling").copy(content = "⭐"))
        val midpoint = CountDownLatch(1)
        val finishRemoval = CountDownLatch(1)
        val tags = object : AbstractList<List<String>>() {
            override val size get() = action.tags.size
            override fun get(index: Int): List<String> {
                if (Thread.currentThread().name == "own-deletion" && source.isDeleted(action) &&
                    (kind == 1 || count(source, kind) == if (keepSibling) 1 else 0)
                ) {
                    midpoint.countDown()
                    check(finishRemoval.await(20, TimeUnit.SECONDS))
                }
                return action.tags[index]
            }
        }
        source.insert(action.copy(tags = tags))
        val deletion = FutureTask { remove(action) }
        Thread(deletion, "own-deletion").start()
        val save = FutureTask { runBlocking { roundTrip() } }
        try {
            assertTrue("Removal reached its visible midpoint", midpoint.await(10, TimeUnit.SECONDS))
            val saving = Thread(save, "concurrent-snapshot").apply { start() }
            // Let the old writer finish its torn capture, or the fixed writer wait
            // for the active deletion. Neither outcome depends on a timed sleep.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!save.isDone && saving.state != Thread.State.BLOCKED) {
                check(System.nanoTime() < deadline) { "Snapshot neither finished nor waited for deletion" }
                Thread.sleep(1)
            }
        } finally {
            finishRemoval.countDown()
            deletion.get(10, TimeUnit.SECONDS)
        }
        assertState(save.get(10, TimeUnit.SECONDS), action, keepSibling)
    }

    private fun assertState(restored: MemoryEventStore, action: NostrEvent, keepSibling: Boolean) {
        assertNull(restored.getNostrEvent(action.id))
        assertTrue(restored.isDeleted(action))
        assertFalse("A relay replay must stay suppressed", restored.insert(action))
        assertEquals(keepSibling, restored.isOwnEngaged(target))
        if (action.kind != 1) assertEquals(if (keepSibling) 1 else 0, count(restored, action.kind))
        if (keepSibling) assertEquals(setOf("sibling"), restored.reactionEventIdsForTarget("owner", target))
    }

    private fun count(store: MemoryEventStore, kind: Int) =
        if (kind == 7) store.reactionCount(target) else store.repostCount(target)

    private suspend fun roundTrip(): MemoryEventStore {
        val file = temp.newFile()
        file.outputStream().use { source.saveSnapshotBinary(it) }
        return newStore().also { restored ->
            DataInputStream(file.inputStream().buffered()).use { restored.restoreSnapshotBinary(it) }
        }
    }
}
