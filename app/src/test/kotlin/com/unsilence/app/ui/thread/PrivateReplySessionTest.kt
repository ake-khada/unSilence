package com.unsilence.app.ui.thread

import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.data.relay.WotScoreFilter
import org.junit.Assert.*
import org.junit.Test

class PrivateReplySessionTest {
    private fun note(id: String, author: String, parent: String = "root", body: String = "Private", time: Long = 50L) =
        ThreadRumor(id, author, time, 1, listOf(listOf("e", "root", "", "root"),
            listOf("e", parent, "", "reply"), listOf("p", "me")), body)

    private fun page(vararg notes: ThreadRumor, muted: MuteList? = null, parents: List<DepthRow> = emptyList()) =
        requireNotNull(inboxRows(
            visibleInboxRows(notes.mapIndexed { i, note -> InboxRow(i.toLong(), note.forModeration()) },
                muted, SensitiveContentMode.BLUR),
            "me", emptySet(), WotScoreFilter(),
        ) { WotLookup.Pending }.inThread("root", parents, "me"))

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

    @Test fun privateCountsAreUniqueAndStayOnTheRightBranchAcrossBothKindsOfParent() {
        val ancestors = page(note("a", "ann"), note("b", "ben", "a"), note("c", "cal")).children.getValue("root")
        val own = note("own", "me", "one")
        val replies = page(
            note("one", "friend", "b"), own, own, note("two", "friend", "one"),
            note("three", "friend", "two"), note("orphan", "friend", "missing"), parents = ancestors,
        )
        assertEquals(5, replies.underPublic("root"))
        assertEquals(4, replies.underPublic("a"))
        assertEquals(4, replies.underPublic("b"))
        assertEquals(0, replies.underPublic("c"))
        assertEquals(0, replies.underPublic("missing"))
        assertEquals(0, replies.underPublic("one"))
        assertEquals(0, replies.underPrivate("b"))
        assertEquals(3, replies.underPrivate("one"))
        assertEquals(1, replies.underPrivate("two"))
        assertEquals(0, replies.underPrivate("own"))
    }

    @Test fun initialPageAndLaterArrivalsShareOneOrderedTreeAndKeepMutedBranchesHidden() {
        val blocked = MuteList(setOf("muted"), emptySet(), emptySet(), emptySet())
        val old = note("old", "friend", time = 30)
        val parent = note("parent", "muted", time = 35)
        val child = note("child", "reader", "parent", time = 40)
        val rows = listOf(
            old, parent,
            note("last", "guest", time = 44), note("nested", "guest", "child", time = 41),
            note("hidden", "muted", time = 42), child,
        ).mapIndexed { index, rumor -> InboxRow(index.toLong(), rumor.forModeration()) }
        val visible = visibleInboxRows(rows, blocked, SensitiveContentMode.BLUR)
        val live = inboxRows(visible, "me", setOf("reader", "friend"), WotScoreFilter()) {
            if (it == "friend") WotLookup.Pending else WotLookup.Absent
        }
        val merged = requireNotNull(live.inThread("root", emptyList(), "me"))
        val branch = merged.children.getValue("root")
        assertEquals(listOf("old", "parent", "child", "nested", "last"), branch.map { it.row.id })
        assertEquals(listOf(1, 1, 2, 3, 1), branch.map { it.depth })
        assertTrue(branch[1].muted)
        assertEquals(5, merged.underPublic("root"))
        assertEquals(2, merged.underPrivate("parent"))
        assertEquals(1, merged.underPrivate("child"))
        assertEquals(setOf("friend", "reader"), merged.followed)
        assertEquals(WotLookup.Pending, merged.scores["friend"])
        assertEquals(WotLookup.Absent, merged.scores["reader"])
        assertFalse("a muted author must not appear in the scores", "muted" in merged.scores)
    }

    @Test fun liveMuteKeepsOnlyTheThreadRelationshipForVisibleChildren() {
        val blocked = MuteList(setOf("muted"), emptySet(), emptySet(), emptySet(), privateWords = setOf("avoid"))
        val notes = listOf(
            note("parent", "muted", body = "hidden parent", time = 20),
            note("child", "reader", "parent", time = 30),
            note("hidden", "friend", body = "avoid", time = 40),
            note("unrelated", "muted", time = 50),
        ).mapIndexed { index, rumor -> InboxRow(index.toLong(), rumor.forModeration()) }
        fun live(mutes: MuteList) = inboxRows(
            visibleInboxRows(notes, mutes, SensitiveContentMode.BLUR), "me", setOf("reader"), WotScoreFilter(),
        ) { key ->
            assertEquals("reader", key)
            WotLookup.Absent
        }
        val visible = live(blocked)
        assertEquals(listOf("child"), visible.notifications.map { it.note.id })
        assertEquals(listOf("child"), visible.rows.map { it.note.id })
        assertTrue(visible.forAuthor("muted").isEmpty())
        val thread = requireNotNull(visible.inThread("root", emptyList(), "me"))
        val branch = thread.children.getValue("root")
        assertEquals(listOf("parent", "child"), branch.map { it.row.id })
        assertEquals(listOf(1, 2), branch.map { it.depth })
        assertTrue(branch.first().muted)
        assertTrue(branch.first().row.content.isEmpty())
        assertTrue(branch.first().row.pubkey.isEmpty())
        assertEquals("[]", branch.first().row.tags)
        assertFalse(branch.last().muted)
        assertEquals(setOf("reader"), thread.scores.keys)
        assertNull(live(blocked.copy(privateEventIds = setOf("parent"))).inThread("root", emptyList(), "me"))
    }

    @Test fun excludesMutedAuthorsWordsAndHashtagsEvenForEncryptedNotes() {
        val muted = MuteList(setOf("muted"), setOf("avoid"), emptySet(), emptySet(), privateWords = setOf("nope"))
        val tagged = ThreadRumor("tagged", "other", 60, 1, listOf(listOf("e", "root"), listOf("t", "avoid")), "body")
        val rows = page(note("1", "muted"), note("2", "other", body = "nope"), tagged, note("3", "friend"), muted = muted)
        assertEquals("3", rows.children.getValue("root").single().row.id)
        assertEquals(setOf("friend"), rows.scores.keys)
    }
}
