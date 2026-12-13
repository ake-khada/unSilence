package com.unsilence.app.ui.feed

import android.os.Build
import android.view.ActionMode
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.unsilence.app.MainActivity
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.ui.compose.HighlightEdit
import com.unsilence.app.ui.compose.HighlightEditor
import com.unsilence.app.ui.compose.LocalOpenHighlight
import com.unsilence.app.ui.navigation.AppDestination
import com.unsilence.app.ui.navigation.AppNavDisplay
import com.unsilence.app.ui.navigation.rememberAppNavigator
import com.unsilence.app.ui.theme.UnsilenceTheme
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ArticleSelectionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val passage = "Meet at the old pier"
    private val article = FeedRow(
        "ab".repeat(32), "cd".repeat(32), 30023, passage, 100,
        """[["d","ferry"],["title","Ferry timetable"]]""", "", null, null,
        false, null, 0, "Alex", null, null, null, 0, 0, 0, 0,
    )

    @Test fun highlightAfterLongPressDismissesTheFloatingToolbar() = reader {
        selectInReader()
        ui.onNodeWithContentDescription("Highlight").performTouchInput { click() }
        ui.onNodeWithContentDescription("Highlight").assertDoesNotExist()
        assertDismissed()
        ui.onNodeWithText("Use whole passage").assertIsDisplayed()

        // Selecting in the read-only editor also opens a platform action mode.
        selectWord()
        ui.onNodeWithText("Use selection").performTouchInput { click() }
        ui.onNodeWithText("Add a comment (optional)").assertIsDisplayed()
        ui.onNodeWithText("Meet").assertIsDisplayed()
        assertDismissed()
    }

    @Test fun closeWithSelectionReturnsToThePreviousScreen() = reader {
        selectInReader()
        ui.onNodeWithContentDescription("Close").performTouchInput { click() }
        ui.onNodeWithText("Home").assertIsDisplayed()
        assertDismissed()
    }

    @Test fun systemBackWithSelectionReleasesTheToolbar() = reader {
        selectInReader()
        pressBack()
        assertDismissed()
        if (ui.onAllNodesWithContentDescription("Close").fetchSemanticsNodes().isNotEmpty()) pressBack()
        ui.onNodeWithText("Home").assertIsDisplayed()
    }

    private val floating = mutableSetOf<ActionMode>()

    private fun selectInReader() {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(passage).fetchSemanticsNodes().isNotEmpty() }
        selectWord()
    }

    private fun selectWord() {
        ui.onNodeWithText(passage).performTouchInput { longClick(centerLeft + Offset(24f, 0f)) }
        ui.waitUntil("Android selection toolbar must open", 5_000) {
            ui.runOnUiThread { floating.isNotEmpty() }
        }
        ui.runOnIdle { assertTrue("Android selection toolbar must be open", floating.isNotEmpty()) }
    }

    private fun assertDismissed() {
        ui.runOnIdle { assertTrue("Toolbar outlived selection", floating.isEmpty()) }
    }

    private fun reader(checks: () -> Unit) {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val window = activity.window
        val previous = window.callback
        val model = article.toEventModel()
        val editor = HighlightEdit(article.id, article.pubkey, null, listOf(passage), false)
        try {
            ui.runOnUiThread {
                window.callback = object : Window.Callback by previous {
                    override fun onActionModeStarted(mode: ActionMode) {
                        if (mode.type == ActionMode.TYPE_FLOATING) floating.add(mode)
                        previous.onActionModeStarted(mode)
                    }

                    override fun onActionModeFinished(mode: ActionMode) {
                        floating.remove(mode)
                        previous.onActionModeFinished(mode)
                    }
                }
                activity.setContent {
                    UnsilenceTheme {
                        val nav = rememberAppNavigator("reader")
                        LaunchedEffect(nav) { nav.push(AppDestination.Thread(article.id)) }
                        CompositionLocalProvider(
                            LocalOpenHighlight provides { id -> nav.push(AppDestination.Compose(highlightId = id)) },
                        ) {
                            AppNavDisplay(nav) { entry ->
                                when (entry.destination) {
                                    AppDestination.Tabs -> Text("Home")
                                    is AppDestination.Thread -> ArticleReaderScreen(
                                        entry.id, article, model, onDismiss = nav::pop, onComment = {}, onReply = {},
                                    )
                                    is AppDestination.Compose -> Column {
                                        HighlightEditor(editor, true, {}) { Text("Author") }
                                    }
                                    else -> error("Unexpected destination")
                                }
                            }
                        }
                    }
                }
            }
            checks()
        } finally {
            ui.runOnUiThread { window.callback = previous }
        }
    }
}
