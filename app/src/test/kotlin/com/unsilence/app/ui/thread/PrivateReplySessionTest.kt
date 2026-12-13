package com.unsilence.app.ui.thread

import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.InboxPage
import com.unsilence.app.data.relay.InboxThread
import com.unsilence.app.data.relay.ThreadRumor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PrivateReplySessionTest {
    private val thread = InboxThread("root", 20)
    private fun note(id: String, author: String, parent: String = "root", body: String = "Private") =
        ThreadRumor(id, author, 50L, 1, listOf(listOf("e", "root", "", "root"),
            listOf("e", parent, "", "reply"), listOf("p", "me")), body)

    private fun page(vararg notes: ThreadRumor, muted: MuteList? = null, parents: List<DepthRow> = emptyList()) =
        InboxPage(notes.toList(), true).forThread("root", parents, "me", muted, emptySet()) { WotLookup.Pending }

    @Test fun changingThreadsOrPausingDropsEvenALateResultForTheSameThread() = runTest {
        val reader = PrivateReplyReader(this)
        val late = CompletableDeferred<PrivateReplies>()
        val current = page(note("new", "author"))
        reader.load(thread) { withContext(NonCancellable) { late.await() } }
        yield()
        assertTrue(reader.loading)
        reader.hide()
        reader.load(thread) { current }
        yield()
        late.complete(page(note("stale", "other")))
        yield()
        assertSame(current, reader.replies)
        val next = page(note("next", "author"))
        reader.load(thread.copy(root = "next")) { next }
        assertNull(reader.replies)
        yield()
        assertSame(next, reader.replies)
        reader.hide()
        assertNull(reader.replies)
        assertNull(reader.thread)
        assertFalse(reader.loading)
    }

    @Test fun failureDoesNotExposePayloadAndClearsLoading() = runTest {
        val reader = PrivateReplyReader(this)
        reader.load(thread) { error("secret") }
        yield()
        assertNull(reader.replies)
        assertFalse(reader.loading)
        assertEquals(thread, reader.thread)
    }

    @Test fun nestsRepliesBeneathKnownParentsAndAttachesOrphansToRoot() {
        val public = page(note("public", "them")).children.getValue("root")
        val rows = page(
            note("one", "a", "public"), note("two", "b", "one"),
            note("lost", "c", "missing"), note("direct", "d"), parents = public,
        )
        assertEquals(listOf("one", "two"), rows.children.getValue("public").map { it.row.id })
        assertEquals(listOf(1, 2), rows.children.getValue("public").map { it.depth })
        assertEquals(listOf("lost", "direct"), rows.children.getValue("root").map { it.row.id })
        assertEquals(4, rows.scores.size)
    }

    @Test fun excludesMutedAuthorsWordsAndHashtagsEvenForEncryptedNotes() {
        val muted = MuteList(setOf("muted"), setOf("avoid"), emptySet(), emptySet(), privateWords = setOf("nope"))
        val tagged = ThreadRumor("tagged", "other", 60, 1, listOf(listOf("e", "root"), listOf("t", "avoid")), "body")
        val rows = page(note("1", "muted"), note("2", "other", body = "nope"), tagged, note("3", "friend"), muted = muted)
        assertEquals("3", rows.children.getValue("root").single().row.id)
        assertEquals(setOf("friend"), rows.scores.keys)
    }
}
