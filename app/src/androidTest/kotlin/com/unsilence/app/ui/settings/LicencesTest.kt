package com.unsilence.app.ui.settings

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Rule
import org.junit.Test

class LicencesTest {
    @get:Rule val ui = createComposeRule()

    @Test fun filteringByLicenceOpensTheLocalSourceNoticeAndBackPreservesResults() {
        ui.setContent { UnsilenceTheme { LicencesScreen() } }
        ui.onNode(hasSetTextAction()).performTextInput("mpl-2.0")
        ui.waitUntil(5_000) { ui.onAllNodesWithText("option-ext").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Public Suffix List").assertExists()
        ui.onNodeWithText("option-ext").assertHeightIsAtLeast(48.dp).performClick()
        ui.onNodeWithText("https://static.crates.io/crates/option-ext/", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Mozilla Public License Version 2.0", substring = true).assertExists()
        Espresso.pressBack()
        ui.onNodeWithText("Close").assertDoesNotExist()
        ui.onNodeWithText("option-ext").assertIsDisplayed()
        ui.onNodeWithText("mpl-2.0").assertExists()
    }

    @Test fun clearRestoresTheListAndLibraryCreditsAreAvailableInLightMode() {
        ui.setContent { UnsilenceTheme(AppTextSize.Larger, dark = false) { LicencesScreen() } }
        val filter = ui.onNode(hasSetTextAction())
        filter.performTextInput("no-such-library-xyz")
        ui.waitUntil(5_000) { ui.onAllNodesWithText("No matching libraries").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Clear filter")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        ui.onNodeWithText("No matching libraries").assertDoesNotExist()
        filter.performTextInput("java-websocket")
        ui.onNodeWithText("Java-WebSocket").assertIsDisplayed().performClick()
        ui.onNodeWithText("Nathan Rajlich", substring = true).assertExists()
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Java-WebSocket").assertIsDisplayed()
    }
}
