package com.unsilence.app.ui.relays

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.relay.PrivateRelayEntry
import com.unsilence.app.data.relay.RoomDraft
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PrivateRelayPlacementTest {
    @get:Rule val ui = createComposeRule()

    @Test fun feedMenuShowsOnlySavedRoomsAndRespectsRouteChangesAtLargeTextSize() {
        val removed = PrivateRelayEntry("ws://localhost:4999", saved = false, draft = RoomDraft("unsent"))
        var entries by mutableStateOf(listOf(removed))
        var route by mutableStateOf<NetworkRoute?>(NetworkRoute.Tor)
        val opened = mutableListOf<String>()
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                UnsilenceTheme(AppTextSize.Larger, dark = false) {
                    Column(Modifier.width(288.dp).height(340.dp).verticalScroll(rememberScrollState())) {
                        Text("Manage relays")
                        PrivateRelayShortcutRows(entries, route, opened::add) { Text("PRIVATE RELAYS") }
                    }
                }
            }
        }
        ui.onNodeWithText("PRIVATE RELAYS").assertDoesNotExist()
        val onion = PrivateRelayEntry("ws://" + "a".repeat(54) + "yd.onion:8080/room")
        val last = PrivateRelayEntry("ws://localhost:4869", draft = RoomDraft("saved"))
        ui.runOnIdle {
            entries = listOf(removed, onion) + List(12) { PrivateRelayEntry("ws://localhost:${4700 + it}") } + last
        }
        ui.onNodeWithText("PRIVATE RELAYS").assertIsDisplayed()
        ui.onNodeWithText(removed.url).assertDoesNotExist()
        ui.onNodeWithContentDescription("Remove relay").assertDoesNotExist()
        ui.onNodeWithText(last.url).performScrollTo().assertIsDisplayed().assertIsNotEnabled()
            .assert(hasText("Requires Direct"))
        ui.onNodeWithText(onion.url).assertIsEnabled()
        ui.runOnIdle { route = null }
        ui.onNodeWithText(last.url).assertIsNotEnabled()
        ui.onNodeWithText(onion.url).assertIsNotEnabled()
        ui.runOnIdle { route = NetworkRoute.Direct }
        ui.onNodeWithText(onion.url).assertIsNotEnabled().assert(hasText("Requires Tor"))
        ui.onNodeWithText(last.url).performScrollTo().assert(hasText("Resume draft")).performClick()
        ui.runOnIdle { assertEquals(listOf(last.url), opened) }
    }

    @Test fun publicAndPrivateRowsSharingAKeyHaveSeparateActions() {
        val url = "ws://" + "a".repeat(54) + "yd.onion:8080/room"
        val opened = mutableListOf<String>()
        var route by mutableStateOf<NetworkRoute?>(NetworkRoute.Direct)
        ui.setContent {
            UnsilenceTheme {
                PrivateRelayList(listOf(PrivateRelayEntry(url)), route, opened::add,
                    add = { error("Unexpected add") }, remove = { error("Unexpected remove") }) {
                    item(key = url) { Text("Public entry") }
                }
            }
        }
        ui.onNodeWithText("Public entry").assertIsDisplayed()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(url))
        ui.onNodeWithText(url).assertIsNotEnabled().assert(hasText("Requires Tor"))
        ui.runOnIdle {
            assertEquals(emptyList<String>(), opened)
            route = NetworkRoute.Tor
        }
        ui.onNodeWithText(url).assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf(url), opened) }
    }

    @Test fun scrollingToThePublicListAndBackPreservesThePrivateEditor() {
        val added = mutableListOf<String>()
        ui.setContent {
            // Mirror MainActivity's adjustResize. The default test window can pan the entire list
            // above the screen when the private editor keeps focus during the jump to the top.
            val window = requireNotNull(LocalActivity.current).window
            DisposableEffect(window) {
                val previous = window.attributes.softInputMode
                @Suppress("DEPRECATION")
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                onDispose { window.setSoftInputMode(previous) }
            }
            UnsilenceTheme {
                PrivateRelayList(emptyList(), NetworkRoute.Direct, { error("Unexpected open") },
                    add = { added += it.url }, remove = { error("Unexpected remove") }) {
                    items(24) { Text("Relay $it", Modifier.height(56.dp)) }
                }
            }
        }
        val list = ui.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("PRIVATE RELAYS"))
        list.performScrollToNode(hasSetTextAction())
        ui.onNode(hasSetTextAction()).performTextReplacement("localhost:4869")
        list.performScrollToIndex(0)
        ui.onNodeWithText("Relay 0").assertIsDisplayed()
        list.performScrollToNode(hasText("Add relay"))
        ui.onNodeWithText("Add relay").performClick()
        ui.runOnIdle { assertEquals(listOf("ws://localhost:4869"), added) }
    }
}
