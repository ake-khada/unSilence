package com.unsilence.app.ui.feed

import android.view.ViewConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.EventEngagementSnapshot
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CardActionAccessTest {
    @get:Rule val ui = createComposeRule()

    private val note = FeedRow(
        "a".repeat(64), "b".repeat(64), 1, "A new post", 100, "[]", "",
        null, null, false, null, 0, null, "Author", null, null, 0, 0, 0, 0,
    )
    private val opened = mutableListOf<String>()
    private val menus = mutableListOf<String>()
    private val lifecycleOwner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }
    private val postActions = SemanticsMatcher("Post actions") {
        it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Post actions"
    }

    private fun render(interactive: Boolean = true) {
        val model = note.toEventModel()
        val base = previewEventCardHost(EventCardServices(
            react = { _, _, _, _ -> }, repost = { _, _, _ -> }, zap = { _, _, _, _ -> },
            saveNwcUri = {}, isNwcConfigured = { false }, lookupProfile = { _, _ -> null },
            lookupEvent = { error("unexpected lookup") }, lookupModel = { null },
            observeReference = { error("unexpected observation") },
            fetchOgMetadata = { error("unexpected preview") }, hasCachedOgMetadata = { false },
            articleRowFlow = { flowOf(null) }, ensureArticle = { _, _, _, _ -> error("unexpected article") },
            hydrateEngagement = {}, engagementRetryRevision = MutableStateFlow(0L),
            imageDimensionCache = null, thumbnailCache = null,
        ))
        val host = if (!interactive) base else base.copy(actions = base.actions.copy(
            onNoteClick = { opened += it },
            onLongPress = { menus += it.id },
        ))
        ui.runOnUiThread { lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED }
        ui.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                UnsilenceTheme {
                    EventCard(model, note, CardRole.Thread, EventEngagementSnapshot(), host)
                }
            }
        }
    }

    private fun hold(interrupt: () -> Unit = {}) {
        val target = ui.onNodeWithText(note.content, useUnmergedTree = true)
        target.performTouchInput { down(center) }
        interrupt()
        ui.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout() + 120L)
        target.performTouchInput { up() }
        ui.waitForIdle()
    }

    @Test fun firstHoldOpensTheMenuOnceAndNeverOpensTheNote() {
        render()
        hold()
        assertEquals(listOf(note.id), menus)
        assertEquals(emptyList<String>(), opened)
        ui.onNodeWithText(note.content).performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(listOf(note.id), opened)
        assertEquals(listOf(note.id), menus)
    }

    @Test fun pauseAndImmediateResumeInvalidateAHeldFingerUntilTheNextDown() {
        render()
        hold {
            ui.runOnUiThread {
                lifecycleOwner.lifecycle.currentState = Lifecycle.State.STARTED
                lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
            }
        }
        assertEquals(emptyList<String>(), menus)
        assertEquals(emptyList<String>(), opened)
        hold()
        assertEquals(listOf(note.id), menus)
    }

    @Test fun cancelledAndMovingPointersNeverShowTheMenu() {
        render()
        val target = ui.onNodeWithText(note.content, useUnmergedTree = true)
        target.performTouchInput { down(center); cancel() }
        ui.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout() + 120L)
        target.performTouchInput { swipeUp() }
        ui.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout() + 120L)
        assertEquals(emptyList<String>(), menus)
    }

    @Test fun accessibilityOpensTheSameMenuWithoutActivatingTheNote() {
        render()
        ui.onNode(postActions).performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf(note.id), menus)
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun draftPreviewDoesNotOfferPostActions() {
        render(interactive = false)
        ui.onNode(postActions).assertDoesNotExist()
    }
}
