package com.unsilence.app.ui.relays

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.relay.Reachability
import com.unsilence.app.data.relay.RelayActivity
import com.unsilence.app.data.relay.RelayActivitySnapshot
import com.unsilence.app.data.relay.RelayDirectoryEntry
import com.unsilence.app.data.relay.RelayNetwork
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RelayRouteDiscoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun monitorOnlyBecomesLocallyReadAfterRealEvidence() {
        val relay = RelayDirectoryEntry("wss://relay.example", monitorRttMs = 80, network = RelayNetwork.TOR,
            reachability = Reachability.REACHABLE, monitorPubkeys = setOf("monitor"))
        val snapshot = mutableStateOf(RelayActivitySnapshot(NetworkRoute.Tor, emptyMap(), 100L))
        compose.setContent {
            UnsilenceTheme {
                DiscoveryList(listOf(relay), DiscoveryFacet.ALL, false, snapshot.value, emptySet(), {}, {})
            }
        }
        compose.onNodeWithText("SEEN BY A RELAY MONITOR").assertIsDisplayed()
        compose.onNodeWithText("Untested through Tor").assertIsDisplayed()
        compose.onNodeWithText("READ THROUGH TOR").assertDoesNotExist()
        compose.runOnIdle { snapshot.value = snapshot.value.copy(entries = mapOf(relay.url to RelayActivity(readAt = 100L))) }
        compose.onNodeWithText("READ THROUGH TOR").assertIsDisplayed()
        compose.onNodeWithText("SEEN BY A RELAY MONITOR").assertDoesNotExist()
    }

    @Test fun configuredRelayWithPriorDirectFailureStaysVisibleAndDetailAgrees() {
        val relay = RelayDirectoryEntry("wss://relay.example", reachability = Reachability.DNS_BLOCKED)
        val snapshot = RelayActivitySnapshot(NetworkRoute.Direct, emptyMap(), 100L)
        val showDetail = mutableStateOf(false)
        compose.setContent {
            UnsilenceTheme {
                if (showDetail.value) ReachabilityRow(relay.url, snapshot, relay)
                else DiscoveryList(listOf(relay), DiscoveryFacet.ALL, false, snapshot, emptySet(), {}, {})
            }
        }
        compose.onNodeWithText("KNOWN RELAYS").assertIsDisplayed()
        compose.onNodeWithText("Previous Direct connection failed").assertIsDisplayed()
        compose.runOnIdle { showDetail.value = true }
        compose.onNodeWithText("Previous Direct connection failed").assertIsDisplayed()
        compose.onNodeWithText("Untested on Direct").assertDoesNotExist()
    }

    @Test fun routeAndPublishAreShownIndependently() {
        val url = "wss://relay.example"
        val snapshot = mutableStateOf(RelayActivitySnapshot(NetworkRoute.Tor, mapOf(url to RelayActivity(publishedAt = 1L)), 70_000L))
        compose.setContent {
            UnsilenceTheme { ReachabilityRow(url, snapshot.value) }
        }
        compose.onNodeWithText("Published through Tor").assertIsDisplayed()
        compose.onNodeWithText("Tor exit to the public address").assertIsDisplayed()
        compose.onNodeWithText("Last publish accepted 1m ago").assertIsDisplayed()
        compose.onNodeWithText("Last read", substring = true).assertDoesNotExist()
        compose.runOnIdle { snapshot.value = RelayActivitySnapshot(NetworkRoute.Direct, emptyMap(), 70_000L) }
        compose.onNodeWithText("Untested on Direct").assertIsDisplayed()
        compose.onNodeWithText("Last publish", substring = true).assertDoesNotExist()
    }
}
