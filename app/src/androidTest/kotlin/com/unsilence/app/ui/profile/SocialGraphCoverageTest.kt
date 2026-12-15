package com.unsilence.app.ui.profile

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.unsilence.app.data.DEFAULT_WOT_MIRROR
import com.unsilence.app.data.relay.WotCoverage
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SocialGraphCoverageTest {
    @get:Rule val ui = createComposeRule()

    @Test fun halfCoverageDistinguishesActiveIncompleteAndSuccessfulRefreshes() {
        val base = SocialGraphUiState.EMPTY.copy(ownPubkey = "fixture", coverage = WotCoverage(1, 2))
        val now = 100_000L
        val state = mutableStateOf(base.copy(scoreSync = ScoreSyncStatus.Syncing))
        var taps = 0
        ui.setContent { UnsilenceTheme { CoverageCard(state.value, now) { taps++ } } }

        ui.onNodeWithText("Syncing scores…", substring = true).assertIsDisplayed()
        ui.onNodeWithText(base.activeProvider.relayHint, substring = true).assertIsDisplayed()
        ui.onNodeWithText("Fallback", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Never synced", substring = true).assertDoesNotExist()
        ui.onNodeWithText("1 of 2 follows scored").assertIsDisplayed()
        ui.onNode(hasClickAction()).assertIsNotEnabled()

        val issue = "Couldn’t reach a scoring relay over Tor. Try again."
        ui.runOnIdle { state.value = base.copy(scoreSync = ScoreSyncStatus.Incomplete, statusMessage = issue) }
        ui.onNodeWithText("Sync incomplete", substring = true).assertIsDisplayed()
        ui.onNodeWithText(issue).assertIsDisplayed()
        ui.onNodeWithText("Retry").performClick()
        ui.runOnIdle {
            assertEquals(1, taps)
            state.value = base.copy(lastWotFetchAt = now, queryRelay = DEFAULT_WOT_MIRROR)
        }

        ui.onNodeWithText("Synced just now", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Fallback · $DEFAULT_WOT_MIRROR", substring = true).assertIsDisplayed()
        ui.onNodeWithText(base.activeProvider.relayHint, substring = true).assertDoesNotExist()
        ui.onNodeWithText(issue).assertDoesNotExist()
        ui.onNodeWithText("1 of 2 follows scored").assertIsDisplayed()
        ui.onNodeWithContentDescription("Refresh").assertIsDisplayed()
    }
}
