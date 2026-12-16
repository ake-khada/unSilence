package com.unsilence.app.ui.thread

import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.data.relay.WotScoreFilter
import org.junit.Assert.*
import org.junit.Test

class PrivateInboxTest {
    private fun note(id: Int, author: String, root: String = "root", body: String = "private", cw: Boolean = false) =
        ThreadRumor(id.toString(), author, id.toLong(), 1, buildList {
            add(listOf("e", root, "", "root"))
            add(listOf("p", "me"))
            if (cw) add(listOf("content-warning", "sensitive"))
        }, body).forModeration()

    @Test fun inboxDeduplicatesDifferentEnvelopesAndBoundsTheNewestRows() {
        val buffer = InboxPageBuffer()
        for (i in 60 downTo 1) buffer.accept(note(i, "friend"))
        val page = buffer.items.value
        buffer.accept(note(60, "friend"))
        assertSame(page, buffer.items.value)
        assertEquals((60 downTo 13).toList(), page.map { it.note.createdAt.toInt() })
        assertEquals(48, page.map { it.slot }.distinct().size)
        for (i in 61..92) buffer.accept(note(i, "friend", body = "a".repeat(32_768)))
        assertTrue(buffer.items.value.sumOf { it.note.content.length + it.note.tags.length } <= 524_288)
        assertEquals("92", buffer.items.value.first().note.id)
    }

    @Test fun authenticatedCopiesAppearOnlyInTheRightViewsAndObeyModeration() {
        val buffer = InboxPageBuffer()
        listOf(note(1, "me"), note(2, "friend"), note(3, "guest", "second"),
            note(4, "muted"), note(5, "a", body = "avoid"), note(6, "b", cw = true)).forEach(buffer::accept)
        val mute = MuteList(setOf("muted"), emptySet(), emptySet(), emptySet(), privateWords = setOf("avoid"))
        fun page(filter: WotScoreFilter? = WotScoreFilter()) =
            inboxRows(visibleInboxRows(buffer.items.value, mute, SensitiveContentMode.HIDE), "me", setOf("friend"), filter) {
                WotLookup.Pending
            }
        val mutedRoot = mute.copy(privateEventIds = setOf("root"))
        assertEquals("3", visibleInboxRows(buffer.items.value, mutedRoot, SensitiveContentMode.HIDE).rows.single().note.id)
        val visible = page()
        assertEquals(listOf("3", "2"), visible.incoming(false).map { it.note.id })
        assertEquals(listOf("2"), visible.incoming(true).map { it.note.id })
        assertEquals("1", visible.forAuthor("me").single().note.id)
        assertEquals("2", visible.forAuthor("friend").single().note.id)
        assertTrue(visible.forAuthor("unknown").isEmpty())
        assertNull(visible.inThread("wrong", emptyList(), "me"))
        val first = requireNotNull(visible.inThread("root", emptyList(), "me"))
        assertEquals(setOf("1", "2"), first.children.getValue("root").map { it.row.id }.toSet())
        assertEquals("3", visible.inThread("second", emptyList(), "me")?.children?.get("second")?.single()?.row?.id)
        assertTrue(page(WotScoreFilter(enabled = true)).notifications.isEmpty())
        assertTrue(page(null).notifications.isEmpty())
    }

    @Test fun insertedSlotsNeverBecomePublicHydrationTargets() {
        val public = listOf(10, 7, 5, 2)
        val locked = listOf(11, 9, 8, 5, 1).map { InboxRow(it.toLong(), note(it, "sender")) }
        val timeline = ReplyTimeline(public, locked) { it.toLong() }
        val layout = listOf(null, 10, null, null, 7, 5, null, 2, null)
        assertEquals(layout, layout.indices.map(timeline::publicAt))
        for (start in layout.indices) for (end in start..layout.lastIndex) {
            val first = timeline.publicIndex(start)
            val last = timeline.publicIndex(end, end = true)
            assertEquals(layout.subList(start, end + 1).filterNotNull(), (first..last).map { public[it] })
        }
        assertEquals(-1, timeline.publicIndex(-1))
        assertEquals(public.size, timeline.publicIndex(layout.size))
        assertTrue(ReplyTimeline(emptyList<Int>(), locked) { it.toLong() }.publicAt(0) == null)
    }
}
