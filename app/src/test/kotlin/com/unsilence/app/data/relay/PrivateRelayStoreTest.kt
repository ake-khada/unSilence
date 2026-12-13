package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateRelayStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun draftStaysWithTheSameAccountAndRelayThroughRemovalAndRestoration() = runTest {
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            folder.root.resolve("private.preferences_pb")
        }
        var account: String? = "A"
        val store = PrivateRelayStore(prefs) { account }
        val a = requireNotNull(PrivateRelayAddress.parse("localhost:4869"))
        val b = requireNotNull(PrivateRelayAddress.parse("relay:7777"))
        val draft = RoomDraft("one room", RoomReference("reply", "author", "root"))
        store.add("A", a)
        store.add("A", b)
        store.saveDraft("A", a.url, draft)
        store.remove("A", a.url)
        assertFalse(store.isSaved("A", a))
        assertTrue(store.isSaved("A", b))
        assertTrue(runCatching { store.saveDraft("A", a.url, RoomDraft("late")) }.isFailure)
        account = "B"
        assertFalse(store.isSaved("A", b))
        assertTrue(store.entries("B").first().isEmpty())
        assertTrue(runCatching { store.add("A", a) }.isFailure)
        store.add("B", a)
        assertNull(store.entries("B").first().single().draft)
        account = "A"
        val restored = PrivateRelayStore(prefs) { account }
        assertFalse(restored.isSaved("A", a))
        restored.add("A", a)
        val rows = restored.entries("A").first()
        assertEquals(2, rows.size)
        assertEquals(draft, rows.single { it.url == a.url }.draft)
        assertNull(rows.single { it.url == b.url }.draft)
        restored.remove("A", a.url)
        restored.discardDraft("A", a.url)
        assertEquals(b.url, restored.entries("A").first().single().url)
    }
}
