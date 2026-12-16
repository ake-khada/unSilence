package com.unsilence.app.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.NotificationActor
import com.unsilence.app.data.memory.NotificationRow
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.notifications.NotifFilter
import com.unsilence.app.ui.notifications.NotificationPosition
import com.unsilence.app.ui.notifications.rememberNotificationPosition
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.ui.thread.InboxRow
import com.unsilence.app.ui.thread.ReplyTimeline
import com.unsilence.app.ui.thread.forModeration
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NotificationTextTest {
    @get:Rule val ui = createComposeRule()
    private val author = "a".repeat(64)
    private val target = "b".repeat(64)
    private val sent = 1_700_000_000L
    private val poll = NotificationRow.Single("vote", "poll_vote", author, "Kai", null, null, target, sent)
    private var opened: String? = null

    private fun render(row: NotificationRow, size: AppTextSize, scale: Float, width: Int = 320) {
        val now = mutableLongStateOf((sent + 17 * 3600) * 1000)
        val scores = mapOf(author to WotLookup.Scored(WotAssertionEntity(author, target, 94)))
        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, scale),
                LocalMinuteClock provides now,
            ) {
                UnsilenceTheme(size) {
                    Box(Modifier.width(width.dp)) {
                        NotificationEventRow(row, scores, onNoteClick = { opened = it }, onProfileClick = { opened = it })
                    }
                }
            }
        }
    }

    private fun readable(label: String) = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().let { node ->
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        // Trimmed line boxes can report vertical overflow even when every glyph fits.
        for (line in 0 until text.lineCount) {
            assertFalse("Ellipsized $label", text.isLineEllipsized(line))
            assertTrue("Overflowing $label", text.getLineLeft(line) >= -1f && text.getLineRight(line) <= text.size.width + 1f)
        }
        assertEquals(label.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
        node.fetchSemanticsNode().boundsInRoot
    }

    private fun alignedAvatar(): SemanticsNodeInteraction {
        val clicks = ui.onAllNodes(hasClickAction()).assertCountEquals(2)
        val header = clicks.onFirst().getUnclippedBoundsInRoot()
        val avatar = clicks.onLast()
        // The same 12dp inset, 18dp type icon and 8dp gap as the grouped actor strip.
        assertEquals(38f, (avatar.getUnclippedBoundsInRoot().left - header.left).value, 1f)
        return avatar
    }

    private fun checkSingle(action: String) {
        val avatar = alignedAvatar().fetchSemanticsNode().boundsInRoot
        val name = readable("Kai")
        val verb = readable(action)
        assertTrue(avatar.right < name.left && name.right < readable("94").left)
        assertEquals(avatar.center.y, name.center.y, 1f)
        assertTrue(verb.left < avatar.left && verb.top > avatar.bottom && verb.top > name.bottom)
        readable("17h")
    }

    @Test fun pollVoteKeepsBothActionsWithTheVerbBelowTheActor() {
        render(poll, AppTextSize.Default, 1f, 360)
        checkSingle("voted on your poll")
        alignedAvatar().assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp).performClick()
        ui.runOnIdle { assertEquals(author, opened) }
        ui.onNodeWithText("Kai").performClick()
        ui.runOnIdle { assertEquals(target, opened) }
    }

    @Test fun replyLeadsWithItsTypeAndUsesTheGroupedVerbLine() {
        render(poll.copy(notifType = "reply"), AppTextSize.Default, 1f, 360)
        checkSingle("replied to your note")
        ui.onNodeWithText("replied to your note").performClick()
        ui.runOnIdle { assertEquals(target, opened) }
    }

    @Test fun publicAndPrivateReplyHeadersUseTheCardOutline() {
        ui.setContent {
            UnsilenceTheme {
                val reply = notifMeta("reply")
                assertEquals(Icons.Outlined.ChatBubbleOutline, reply.icon)
                assertEquals(Brand, reply.tint)
            }
        }
    }

    @Test fun backWaitsForPublicRowsWhileBellAndFilterChangesStartAtTop() {
        val privateNote = ThreadRumor("private", author, sent + 1, 1, emptyList(), "Secret")
        val locked = listOf(InboxRow(42, privateNote.forModeration()))
        val public = (-3..59).map { poll.copy(id = "row-$it", createdAt = sent - it) }
        fun timeline(rows: List<NotificationRow>) = ReplyTimeline(rows, locked) { it.mostRecentAt }
        val original = timeline(public.drop(3))
        assertEquals("slot:42", original.scrollKeys { it.key }.first())
        val rows = mutableStateOf(original)
        val visible = mutableStateOf(true)
        val loading = mutableStateOf(false)
        val bell = mutableIntStateOf(0)
        val filter = mutableStateOf(NotifFilter.Global)
        lateinit var position: NotificationPosition
        ui.setContent {
            val tabs = rememberSaveableStateHolder()
            if (visible.value) tabs.SaveableStateProvider("notifications") {
                val current = rows.value
                val state = rememberNotificationPosition(current, filter.value, bell.intValue, loading.value)
                if (state != null) {
                    SideEffect { position = state }
                    LazyColumn(Modifier.height(320.dp), state = state.list) {
                        items(current.publicRows.size + current.locked.size) { Spacer(Modifier.height(120.dp)) }
                    }
                }
            }
        }
        fun expect(index: Int, offset: Int) = ui.runOnIdle {
            assertEquals(index, position.list.firstVisibleItemIndex)
            assertEquals(offset, position.list.firstVisibleItemScrollOffset)
        }
        ui.runOnIdle { position.list.requestScrollToItem(21, 37) }
        expect(21, 37)
        ui.runOnIdle { visible.value = false }
        ui.runOnIdle {
            rows.value = timeline(emptyList())
            loading.value = true
            visible.value = true
        }
        ui.onNode(hasScrollToIndexAction()).assertDoesNotExist()
        ui.runOnIdle { rows.value = timeline(public); loading.value = false }
        expect(24, 37)
        ui.runOnIdle { assertTrue(position.restoredSpan > 1); bell.intValue++ }
        expect(0, 0)
        ui.runOnIdle { position.list.requestScrollToItem(14, 21) }
        expect(14, 21)
        ui.runOnIdle { visible.value = false }
        ui.runOnIdle { visible.value = true }
        expect(14, 21)
        ui.runOnIdle { visible.value = false }
        ui.runOnIdle { bell.intValue++; visible.value = true }
        expect(0, 0)
        ui.runOnIdle { position.list.requestScrollToItem(5, 14) }
        expect(5, 14)
        ui.runOnIdle { filter.value = NotifFilter.Following }
        expect(0, 0)
    }

    @Test fun narrowPollVoteKeepsItsVoterAndAction() {
        render(poll, AppTextSize.Larger, 1.3f)
        checkSingle("voted on your poll")
    }

    @Test fun largeTypePreservesMentionAndShortActor() {
        render(poll.copy(notifType = "mention"), AppTextSize.Larger, 1.7f)
        checkSingle("mentioned you")
    }

    @Test fun groupedZapRetainsTheCompleteAmount() {
        val actor = NotificationActor(author, "Kai", null, null, createdAt = sent)
        val group = NotificationRow.Grouped("zap", target, listOf(actor), 1, 123_456L, null, 0, 0L, 0L, sent)
        render(group, AppTextSize.Larger, 1.7f)
        alignedAvatar()
        val verb = readable("zapped your note")
        val amount = readable("· ${formatSats(123_456L)} sats")
        assertFalse(verb.overlaps(amount))
    }
}
