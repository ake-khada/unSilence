package com.unsilence.app.ui.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.network.transport.RouteState
import com.unsilence.app.data.relay.SuggestionStatus
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class StartGraphChoicesTest {
    @get:Rule val ui = createComposeRule()

    @Test fun packsEnrichInPlaceWhilePeopleAndExitRemainAvailable() {
        val key = "ab".repeat(32)
        val person = StartGraphPersonUi(key, UserEntity(key, name = "Mira"), null, null)
        var state by mutableStateOf(StartGraphUiState(notablePeople = listOf(person)))
        var route by mutableStateOf(RouteState(NetworkRoute.Tor, RoutePhase.Connecting))
        var packRetries = 0
        var exits = 0
        ui.setContent {
            UnsilenceTheme {
                StartYourGraphScreen(state, {}, { state = state.copy(selectedPeople = setOf(it)) }, {}, { exits++ },
                    route, {}, { packRetries++ }, { error("Pack retry reloaded people") })
            }
        }
        ui.onNodeWithText("Connecting to Tor…").assertExists()
        ui.onNodeWithText("Skip").assertIsEnabled()
        ui.runOnIdle { route = route.copy(phase = RoutePhase.Ready) }
        ui.onNodeWithText("Finding starter packs…").assertExists()
        ui.onNode(isToggleable()).performClick()
        ui.onNode(isToggleable()).assertIsOn()
        val personTop = ui.onNodeWithText("Mira").fetchSemanticsNode().boundsInRoot.top
        ui.runOnIdle { state = state.copy(packStatus = SuggestionStatus.Unavailable) }
        ui.onNodeWithText("Retry").performClick()
        ui.runOnIdle {
            assertEquals(1, packRetries)
            state = state.copy(packStatus = SuggestionStatus.Ready)
        }
        ui.onNodeWithText("No starter packs found").assertExists()
        ui.onNodeWithText("Retry").assertDoesNotExist()
        ui.runOnIdle {
            state = state.copy(packs = listOf(StartGraphPackUi("gardens", "Gardens", 3, emptyList())))
        }
        ui.onNodeWithText("Gardens").assertIsDisplayed()
        assertEquals(personTop, ui.onNodeWithText("Mira").fetchSemanticsNode().boundsInRoot.top, 1f)
        assertEquals(setOf(key), state.selectedPeople)
        assertEquals(0, exits)
    }
}
