package com.unsilence.app.ui.settings

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.network.transport.TorRuntime
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConnectionControlsTest {
    @get:Rule val ui = createComposeRule()
    private val io = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val channel = CountDownLatch(1)
    private val starts = AtomicInteger()
    private val saves = java.util.concurrent.CopyOnWriteArrayList<NetworkRoute>()
    @Volatile private var result = 0

    private val runtime = object : TorRuntime {
        override fun create(id: Long) = 0.also { starts.incrementAndGet() }
        override fun bootstrap(id: Long): Int {
            check(channel.await(15, TimeUnit.SECONDS))
            return result
        }
        override fun scopes(id: Long, content: Long, wallet: Long) = 0
        override fun stop(id: Long) = 0
    }

    private fun owner(selected: NetworkRoute) = NetworkRouteOwner(io, { selected }, { saves.add(it) }, runtime) {
        error("No HTTP in control tests")
    }

    @After fun finish() { channel.countDown(); io.cancel() }

    private fun waitForText(label: String) {
        ui.waitUntil(7_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun signInTapStartsOneBootstrapAndOnlyReportsConnectedAfterTheChannelOpens() {
        val routes = owner(NetworkRoute.Direct)
        ui.setContent { UnsilenceTheme { SignInConnection(routes) } }
        waitForText("Connect with Tor")
        ui.onNodeWithText("Connect with Tor").performClick()
        waitForText("Connecting to Tor…")
        ui.onNodeWithText("Retry Tor").assertDoesNotExist()
        ui.onNodeWithText("Connected through Tor").assertDoesNotExist()
        channel.countDown()
        waitForText("Connected through Tor")
        assertEquals(1, starts.get())
        ui.onNodeWithText("Use Direct").performClick()
        waitForText("Connect with Tor")
        ui.waitUntil(5_000) { routes.state.value.phase == RoutePhase.Ready }
        assertEquals(listOf(NetworkRoute.Tor, NetworkRoute.Direct), saves)
    }

    @Test fun aTimedOutAttemptCanBeRetriedWithoutStartingAnotherRuntime() {
        result = 2
        channel.countDown()
        val routes = owner(NetworkRoute.Tor)
        routes.foreground()
        ui.setContent { UnsilenceTheme { ConnectionSettingsScreen(routes) } }
        waitForText("Tor hasn’t connected")
        result = 0
        ui.onNodeWithText("Retry Tor").performClick()
        waitForText("Connected through Tor")
        assertEquals(1, starts.get())
    }

    @Test fun settingsRetainsSelectedTorAfterFailureAndRetryRecoversIt() {
        result = 6
        channel.countDown()
        val routes = owner(NetworkRoute.Tor)
        routes.foreground()
        ui.setContent { UnsilenceTheme { ConnectionSettingsScreen(routes) } }
        waitForText("Tor is unavailable")
        ui.onNodeWithText("Tor for all app traffic").assertIsSelected()
        result = 0
        ui.onNodeWithText("Retry Tor").performClick()
        waitForText("Connected through Tor")
        assertEquals(2, starts.get())
        ui.onNodeWithText("Direct").performClick()
        ui.waitUntil(5_000) { routes.state.value.route == NetworkRoute.Direct && routes.state.value.phase == RoutePhase.Ready }
        ui.onNodeWithText("Direct").assertIsSelected()
    }
}
