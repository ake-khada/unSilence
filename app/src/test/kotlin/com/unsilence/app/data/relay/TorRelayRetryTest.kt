package com.unsilence.app.data.relay

import android.content.ContextWrapper
import com.unsilence.app.data.network.transport.ArtiSocketFactory
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.RouteLane
import com.unsilence.app.data.network.transport.RouteUnavailableException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The real handshake stays on loopback. Its callback crosses the production Tor lane. */
class TorRelayRetryTest {
    private val context = object : ContextWrapper(null) {}
    private val monitor = NetworkMonitor(context)
    private val lane = RouteLane(7, 0, false, {}).apply { open(NetworkRoute.Tor) }
    private var activeTor: TorRelayCooldowns? = TorRelayCooldowns()
    private val capabilities = RelayCapabilitiesStore(context, monitor) { activeTor }
    private val client = OkHttpClient()
    private val server = MockWebServer().apply { start() }
    // The logical relay and the local fixture have different addresses.
    private val url = "wss://relay.example"
    private lateinit var handle: WebSocket
    private val sockets = WebSocket.Factory { request, listener ->
        lane.socket(WebSocket.Factory { _, callbacks ->
            client.newWebSocket(request.newBuilder().url(server.url("/")).build(), callbacks)
        }, request, listener).also { handle = it }
    }

    private fun connect(response: MockResponse, expected: RelayState): RelayConnection {
        server.enqueue(response)
        val socket = RelayConnection(url, sockets, capabilities)
        socket.connect()
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(3_000) { socket.state.first { it == expected } }
        }
        return socket
    }

    private fun successfulHandshake(check: () -> Unit) {
        val closed = CountDownLatch(1)
        val peer = object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed.countDown()
        }
        val connection = connect(MockResponse().withWebSocketUpgrade(peer), RelayState.CONNECTED)
        try {
            check()
        } finally {
            connection.close()
            assertTrue("Loopback peer did not finish closing", closed.await(5, TimeUnit.SECONDS))
        }
    }

    @Test fun repeatedRelayRejectionsPauseAutomaticTorRequests() {
        repeat(MAX_CAPABILITY_STRIKES) { connect(MockResponse().setResponseCode(503), RelayState.FAILED) }
        assertTrue("Three relay HTTP rejections should cool down automatic Tor requests", capabilities.shouldSkip(url))
        assertFalse(capabilities.shouldSkipRequest(url, RelayRequestClass.GENERAL, bypassCooldown = true))
        assertEquals(0, capabilities.strikesFor(url))
        activeTor = null
        assertFalse("Direct must remain eligible", capabilities.shouldSkip(url))
    }

    @Test fun openingATorSocketPreservesDirectFailureHistory() {
        capabilities.recordTransportFailure(url, SkipReason.HTTP_UPGRADE_5XX)
        successfulHandshake { assertEquals(1, capabilities.strikesFor(url)) }
    }

    @Test fun losingEstablishedTorSocketsDoesNotCountAsFailedHandshakes() {
        val connections = List(INTEGRAL_ESCALATION_THRESHOLD) {
            val upgrade = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
            connect(upgrade, RelayState.CONNECTED) to handle
        }
        // Break the transport after every 101, without asking RelayConnection to close.
        connections.forEach { (_, transport) -> transport.cancel() }
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) {
                connections.forEach { (connection, _) -> connection.state.first { it == RelayState.FAILED } }
            }
        }
        assertFalse("Lost open Tor streams must not cool down the relay", capabilities.shouldSkip(url))

        repeat(INTEGRAL_ESCALATION_THRESHOLD - 1) {
            connect(MockResponse().setResponseCode(200), RelayState.FAILED)
        }
        assertFalse(capabilities.shouldSkip(url))
        connect(MockResponse().setResponseCode(200), RelayState.FAILED)
        assertTrue("Consecutive failed upgrades still cool down the relay", capabilities.shouldSkip(url))
    }

    @Test fun eightAutomaticAdmissionsOnlyOpenThreeRejectedSockets() {
        repeat(8) {
            if (!capabilities.shouldSkipRequest(url, RelayRequestClass.GENERAL)) {
                connect(MockResponse().setResponseCode(503), RelayState.FAILED)
            }
        }
        assertEquals(3, server.requestCount)
        assertFalse(capabilities.shouldSkip("wss://healthy.example"))
    }

    @Test fun recentFailuresAgeOutAndKeepABoundedNumberOfRelays() {
        var now = 0L
        val table = TorRelayCooldowns { now }
        val error = ArtiSocketFactory.RouteException(3)
        repeat(2) { table.record(url, error, null) }
        now += STRIKE_TTL_MS
        table.record(url, error, null)
        assertFalse(table.shouldSkip(url, false))
        repeat(2) { table.record(url, error, null) }
        assertTrue(table.shouldSkip(url, false))
        repeat(256) { table.record("wss://relay-$it.example", error, null) }
        assertFalse(table.shouldSkip(url, false))
    }

    @Test fun directDnsDenylistDoesNotBlockTorOrGetClearedByTor() {
        repeat(DEAD_RELAY_THRESHOLD) { capabilities.recordTransportFailure(url, SkipReason.DNS_RESOLUTION) }
        assertFalse(capabilities.shouldSkip(url))
        activeTor = null
        assertTrue(capabilities.shouldSkip(url))
    }

    @Test fun nativeAndLocalOutcomesFollowDifferentCooldowns() {
        var now = 0L
        val table = TorRelayCooldowns { now }
        listOf(1, 6).forEach { code ->
            repeat(8) { table.record(url, ArtiSocketFactory.RouteException(code), null) }
        }
        repeat(8) { table.record(url, RouteUnavailableException("local deadline"), null) }
        assertFalse(table.shouldSkip(url, integral = true))
        repeat(4) { table.record(url, ArtiSocketFactory.RouteException(2), null) }
        assertFalse(table.shouldSkip(url, integral = true))
        table.record(url, ArtiSocketFactory.RouteException(4), null)
        assertTrue(table.shouldSkip(url, integral = true))
        now += 60_000
        assertTrue(table.shouldSkip(url, integral = true))
        assertFalse(table.shouldSkip(url, integral = false))
        now += 240_000
        assertFalse(table.shouldSkip(url, integral = true))
        table.clear(url)
        repeat(MAX_CAPABILITY_STRIKES) { table.record(url, ArtiSocketFactory.RouteException(3), null) }
        now += 60_000
        assertTrue(table.shouldSkip(url, integral = false))
        table.clear(url)
        assertFalse(table.shouldSkip(url, integral = false))
    }

    @Test fun torSuccessAndManualRetryHealOnlyTheSelectedRelay() {
        val table = requireNotNull(activeTor)
        repeat(MAX_CAPABILITY_STRIKES) {
            table.record(url, ArtiSocketFactory.RouteException(3), null)
            table.record("wss://other.example", ArtiSocketFactory.RouteException(3), null)
        }
        assertTrue(capabilities.shouldSkip(url))
        successfulHandshake { assertFalse(capabilities.shouldSkip(url)) }
        assertTrue(capabilities.shouldSkip("wss://other.example"))
        capabilities.clearCooldownForRelay("wss://other.example")
        assertFalse(capabilities.shouldSkip("wss://other.example"))
    }

    @Test fun cancelledAndRetiredSocketsCannotChargeTheActiveAccount() {
        repeat(2) { connect(MockResponse().setResponseCode(503), RelayState.FAILED) }
        val resolution = ArtiSocketFactory.RouteException(ArtiSocketFactory.RouteException.RESOLUTION)
        capabilities.recordSocketOutcome(url, handle, resolution, null, trackTorHandshake = false)
        assertFalse(capabilities.shouldSkip(url))

        lane.invalidate()
        activeTor = TorRelayCooldowns().also { table -> repeat(2) { table.record(url, resolution, null) } }
        capabilities.recordSocketOutcome(url, handle, resolution, null, trackTorHandshake = true)
        assertFalse(capabilities.shouldSkip(url))
        assertEquals(0, capabilities.strikesFor(url))
    }

    @After fun close() {
        lane.drain()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        server.shutdown()
        client.dispatcher.executorService.shutdownNow()
        (RelayCapabilitiesStore::class.java.getDeclaredField("persistenceScope")
            .apply { isAccessible = true }.get(capabilities) as CoroutineScope).cancel()
    }
}
