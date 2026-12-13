package com.unsilence.app.ui.compose

import android.content.Intent
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.ui.navigation.readSharedItem
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SharedHighlightScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun shareSelectReviewCancelAndReturnToOriginalEditor() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        check(activity.keyManager.getPublicKeyHex() == null)
        val passage = "Hidden before, only this, hidden after."
        val share = readSharedItem(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, passage),
        )
        val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
        ui.runOnUiThread {
            activity.setContent {
                UnsilenceTheme {
                    ComposeScreen(
                        onDismiss = { error("Lost original share") }, navigationOwnsBack = true,
                        viewModel = vm, sharedText = share.text,
                    )
                }
            }
        }
        val original = hasSetTextAction() and hasText(passage)
        ui.onNode(original).assertExists()
        ui.onNodeWithText("Share as Highlight").assertIsDisplayed().performClick()
        ui.onNodeWithText(passage).performTextInputSelection(TextRange(15, 24))
        ui.onNodeWithText("Use selection").performClick()
        ui.onNodeWithText("only this").assertExists()
        val source = hasSetTextAction() and hasText("Source (optional)")
        ui.onNode(source).performTextReplacement("ISBN: 9780765382031")
        ui.onNodeWithText("Post").assertIsNotEnabled()
        ui.onNodeWithText("Check the source or ISBN.").assertExists()
        ui.onNode(source).performTextReplacement("978-0-7653-8203-0")
        ui.onNode(hasSetTextAction() and !source).performTextReplacement("A short comment")
        ui.onNodeWithText("Post").performClick()
        ui.runOnIdle {
            val payload = (vm.sendState.value as SendState.Confirming).payload
            assertEquals(9802, payload.kind)
            assertEquals("only this", payload.content)
            assertTrue(listOf("i", "isbn:9780765382030") in payload.tags)
            assertTrue(listOf("comment", "A short comment") in payload.tags)
            assertFalse(payload.tags.any { it.first() == "context" })
        }
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle {
            assertTrue(vm.sendState.value is SendState.Composing)
            assertEquals("978-0-7653-8203-0", vm.highlight?.citation)
            assertEquals("A short comment", vm.highlight?.comment)
            assertEquals("only this", vm.highlight?.excerpt)
        }
        // StateFlow delivery and the editor's return happen after the confirmation tap.
        ui.waitUntil("Highlight editor returns", 5_000) {
            ui.onAllNodesWithText("Change selection").fetchSemanticsNodes().size == 1
        }
        ui.onNodeWithText("978-0-7653-8203-0").assertExists()
        ui.onNodeWithText("A short comment").assertExists()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Discard highlight?").assertIsDisplayed()
        ui.onNodeWithText("Discard").performClick()
        ui.onNode(original).assertExists()
        ui.onNodeWithText("Share as Highlight").performClick()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNode(original).performTextReplacement("My edited note")
        ui.onNodeWithText("Share as Highlight").assertDoesNotExist()
        ui.runOnIdle {
            vm.startSharedHighlight()
            assertNull(vm.highlight)
            assertEquals("My edited note", (vm.blocks.value.single() as ComposeBlock.Text).content)
            assertTrue(vm.sendState.value is SendState.Composing)
        }
    }
}
