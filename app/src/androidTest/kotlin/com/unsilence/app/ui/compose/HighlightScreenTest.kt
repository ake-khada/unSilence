package com.unsilence.app.ui.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unsilence.app.data.model.ContentParser
import com.unsilence.app.ui.feed.*
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HighlightScreenTest {
    @get:Rule val ui = createComposeRule()

    private fun edit(vararg paragraphs: String, sensitive: Boolean = false) =
        HighlightEdit("ab".repeat(32), "cd".repeat(32), null, paragraphs.toList(), sensitive)

    @Test fun selectARealPassageThenEditOnlyTheComment() {
        val edit = edit("Earlier paragraph", "Meet at the old pier")
        var held: PublishPayload? = null
        ui.setContent {
            Column {
                HighlightEditor(edit, true, {
                    held = buildPublishPayload(requireNotNull(edit.payloadState(100)))
                }) { Text("Author") }
            }
        }
        ui.onNodeWithText("Meet at the old pier").performClick()
        ui.onNodeWithText("Post").assertDoesNotExist()
        ui.onNodeWithText("Meet at the old pier").performTextInputSelection(TextRange(12, 20))
        ui.onNodeWithText("Use selection").performClick()
        ui.onNodeWithText("old pier").assertExists()
        ui.onNode(hasSetTextAction()).performTextInput("After sunset")
        ui.onNodeWithText("Post").performClick()
        ui.runOnIdle {
            assertEquals(9802, held?.kind)
            assertEquals("old pier", held?.content)
            assertTrue(listOf("comment", "After sunset") in held!!.tags)
            assertTrue(listOf("context", "Meet at the old pier") in held.tags)
        }
        ui.onNodeWithText("Change selection").performClick()
        ui.onNodeWithText("Earlier paragraph").performClick()
        ui.onNodeWithText("Use whole passage").performClick()
        ui.onNodeWithText("After sunset").assertExists()
        ui.onNodeWithText("Post").performClick()
        ui.runOnIdle {
            assertEquals("Earlier paragraph", held?.content)
            assertFalse(held!!.tags.any { it.first() == "context" })
        }
    }

    @Test fun warnedSourceRequiresRevealAndRetainsItsWarning() {
        val edit = edit("Covered passage", sensitive = true)
        ui.setContent { Column { HighlightEditor(edit, true, {}) {} } }
        ui.onNodeWithText("Covered passage").assertDoesNotExist()
        ui.onNodeWithText("Sensitive content · Show text").performClick()
        ui.onNodeWithText("Covered passage").assertExists()
        ui.onNodeWithText("Use whole passage").performClick()
        ui.onNodeWithText("Post").assertIsEnabled()
        ui.runOnIdle {
            assertTrue(buildPublishPayload(requireNotNull(edit.payloadState(100))).hasContentWarning)
        }
    }

    @Test fun quoteAndContextUseTheCardWithoutPreviewOrSourceFetch() {
        val id = "ab".repeat(32)
        val model = ContentParser.parse(
            "cd".repeat(32), "ef".repeat(32), 9802, "old pier",
            listOf(
                listOf("e", id),
                listOf("context", "Meet at the old pier"),
                listOf("comment", "See https://example.org/a.jpg"),
            ),
            100, "", null, null, false, null,
        )
        var opened: String? = null
        val base = previewEventCardHost(EventCardServices(
            react = { _, _, _, _ -> }, repost = { _, _, _ -> }, zap = { _, _, _, _ -> },
            saveNwcUri = {}, isNwcConfigured = { false }, lookupProfile = { _, _ -> null },
            lookupEvent = { error("automatic lookup") }, lookupModel = { null },
            observeReference = { error("automatic observation") },
            fetchOgMetadata = { error("unexpected preview") }, hasCachedOgMetadata = { false },
            articleRowFlow = { flowOf(null) }, ensureArticle = { _, _, _, _ -> error("automatic article") },
            hydrateEngagement = {}, engagementRetryRevision = MutableStateFlow(0L),
            imageDimensionCache = null, thumbnailCache = null,
        ))
        val host = base.copy(actions = base.actions.copy(onNoteClick = { opened = it }))
        ui.setContent { UnsilenceTheme { ContentFlow(model, CardRole.Feed, host, model.id) } }
        ui.onNodeWithText("old pier").assertExists()
        ui.onNodeWithText("See ", substring = true).assertExists()
        ui.onNodeWithText("Meet at the old pier").assertDoesNotExist()
        ui.onNodeWithText("Show context").performClick()
        ui.onNodeWithText("Meet at the old pier").assertExists()
        ui.runOnIdle { assertNull(opened) }
        ui.onNodeWithText("View source").performClick()
        ui.runOnIdle { assertEquals(id, opened) }
    }

    @Test fun anEvictedSourceNeverOpensAnOrdinaryPost() {
        ui.setContent { Column { HighlightEditor(null, true, { error("unexpected publish") }) {} } }
        ui.onNodeWithText("No text available to highlight").assertExists()
        ui.onNodeWithText("Post").assertDoesNotExist()
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
    }
}
