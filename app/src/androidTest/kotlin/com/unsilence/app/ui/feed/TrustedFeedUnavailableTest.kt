package com.unsilence.app.ui.feed

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.relay.WotSyncIssue
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class TrustedFeedUnavailableTest {
    @get:Rule val ui = createComposeRule()

    @Test fun retryAndUnscoredBrowsingAreSeparateExplicitActions() {
        var checking by mutableStateOf(false)
        var retries = 0
        var raw = 0
        ui.setContent {
            UnsilenceTheme {
                TrustedFeedUnavailable(WotSyncIssue.NoRelayOverTor, checking,
                    onRetry = { retries++; checking = true }, onShowRaw = { raw++ })
            }
        }
        ui.onNodeWithText("Couldn’t reach a scoring relay over Tor.").assertIsDisplayed()
        ui.onNodeWithText("You may see spam.", substring = true).assertIsDisplayed()
        val retry = ui.onNodeWithText("Retry").assertIsDisplayed()
        val retryBounds = retry.fetchSemanticsNode().boundsInRoot
        val rawBounds = ui.onNodeWithText("Show Global Raw").fetchSemanticsNode().boundsInRoot
        retry.performClick()
        val busy = ui.onNodeWithText("Checking trust scores…").assertIsNotEnabled()
        assertEquals(retryBounds, busy.fetchSemanticsNode().boundsInRoot)
        assertEquals(rawBounds, ui.onNodeWithText("Show Global Raw").fetchSemanticsNode().boundsInRoot)
        ui.onNodeWithText("Couldn’t reach a scoring relay over Tor.").assertIsDisplayed()
        ui.onNodeWithText("Show Global Raw").assertIsEnabled()
        ui.runOnIdle {
            assertEquals(1, retries)
            assertEquals(0, raw)
            checking = false
        }
        ui.onNodeWithText("Show Global Raw").performClick()
        ui.runOnIdle {
            assertEquals(1, raw)
            assertEquals(1, retries)
        }
    }

    @Test fun inconclusiveMirrorDoesNotBlameTorAndActionsFitAShortViewport() {
        ui.setContent {
            UnsilenceTheme {
                Box(Modifier.size(280.dp, 200.dp)) {
                    TrustedFeedUnavailable(WotSyncIssue.Unconfirmed, false, {}, {})
                }
            }
        }
        ui.onNodeWithText("over Tor", substring = true).assertDoesNotExist()
        ui.onNodeWithText("The fallback relay returned no matching scores.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Show Global Raw").performScrollTo().assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("Retry").performScrollTo().assertIsDisplayed().assertIsEnabled()
    }
}
