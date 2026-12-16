package com.unsilence.app.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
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
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.theme.UnsilenceTheme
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

    @Test fun compactRowKeepsItsSingleLineAndBothActions() {
        render(poll, AppTextSize.Default, 1f, 360)
        val name = readable("Kai")
        val action = readable("voted on your poll")
        assertTrue(name.right < action.left)
        assertEquals(name.center.y, action.center.y, 1f)
        val avatar = ui.onAllNodes(hasClickAction()).onLast()
        avatar.performClick()
        ui.runOnIdle { assertEquals(author, opened) }
        ui.onNodeWithText("Kai").performClick()
        ui.runOnIdle { assertEquals(target, opened) }
    }

    @Test fun narrowPollVoteKeepsItsVoterAndAction() {
        render(poll, AppTextSize.Larger, 1.3f)
        val name = readable("Kai")
        val action = readable("voted on your poll")
        assertFalse(name.overlaps(action))
        readable("94")
        readable("17h")
    }

    @Test fun largeTypePreservesMentionAndShortActor() {
        render(poll.copy(notifType = "mention"), AppTextSize.Larger, 1.7f)
        assertFalse(readable("Kai").overlaps(readable("mentioned you")))
        readable("17h")
    }

    @Test fun groupedZapRetainsTheCompleteAmount() {
        val actor = NotificationActor(author, "Kai", null, null, createdAt = sent)
        val group = NotificationRow.Grouped("zap", target, listOf(actor), 1, 123_456L, null, 0, 0L, 0L, sent)
        render(group, AppTextSize.Larger, 1.7f)
        val verb = readable("zapped your note")
        val amount = readable("· ${formatSats(123_456L)} sats")
        assertFalse(verb.overlaps(amount))
    }
}
