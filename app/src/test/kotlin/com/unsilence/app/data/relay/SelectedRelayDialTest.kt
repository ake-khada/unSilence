package com.unsilence.app.data.relay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class SelectedRelayDialTest {
    private val url = "wss://relay.example"
    private val alias = "ws://" + "a".repeat(54) + "ad.onion"
    private val read = """["REQ","live",{"kinds":[1]}]"""
    private val count = """["COUNT","count",{}]"""
    private val write = """["EVENT",{"id":"${"a".repeat(64)}"}]"""

    private class Socket(val req: Request, val observer: WebSocketListener) : WebSocket by AdmissionSocket() {
        val frames = mutableListOf<String>()
        override fun request() = req
        override fun send(text: String) = frames.add(text)
        fun open() = observer.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("").build())
        fun fail() = observer.onFailure(this, SocketTimeoutException(), null)
    }

    private inner class Fixture(scope: TestScope) {
        val sockets = mutableListOf<Socket>()
        val failed = mutableListOf<Boolean>()
        var allowed = true
        val dial = SelectedRelayDial(url, alias, WebSocket.Factory { req, listener ->
            Socket(req, listener).also(sockets::add)
        }, scope, { allowed }, failed::add, headStartMs = 100)
        val conn = RelayConnection(url, dial, dialUrl = alias).also { it.connect() }
    }

    @Test fun promptOnionUsesOneSocketAndSendsInOrder() = runTest {
        val f = Fixture(this)
        listOf(read, count, write).forEach { assertTrue(f.conn.send(it)) }
        val only = f.sockets.single()
        assertTrue(only.frames.isEmpty())
        only.open()
        advanceTimeBy(110)
        assertSame(only, f.sockets.single())
        assertEquals(listOf(read, count, write), only.frames)
        assertEquals(alias, f.conn.dialUrl)
        f.conn.close()
    }

    @Test fun slowOnionRemainsAvailableForProofWithoutDuplicatingTraffic() = runTest {
        val f = Fixture(this)
        val onion = f.sockets.single()
        listOf(read, count, write).forEach { assertTrue(f.conn.send(it)) }
        advanceTimeBy(101)
        val public = f.sockets.last()
        assertEquals("relay.example", public.request().url.host)
        public.open()
        assertEquals(url, f.conn.dialUrl)
        assertEquals(listOf(read, count, write), public.frames)
        assertTrue(onion.frames.isEmpty())
        onion.open()
        assertTrue(onion.frames.isEmpty())
        val proof = RelayConnection(url, requireNotNull(f.dial.takeOnion()), dialUrl = alias, onionTrial = true)
        proof.connect()
        assertTrue(proof.isConnected)
        assertTrue(proof.send(read))
        assertEquals(listOf(read), onion.frames)
        assertNull(f.dial.takeOnion())
        f.conn.close()
        assertTrue(proof.isConnected)
        assertEquals(2, f.sockets.size)
        assertTrue(f.failed.isEmpty())
        proof.close()
    }

    @Test fun terminalTimeoutFallsBackImmediatelyAndLoserCannotCloseTheWinner() = runTest {
        val f = Fixture(this)
        val onion = f.sockets.single()
        f.conn.send(read)
        onion.fail()
        assertEquals(2, f.sockets.size)
        f.sockets.last().open()
        onion.open()
        onion.fail()
        assertTrue(f.conn.isConnected)
        assertEquals(listOf(read), f.sockets.last().frames)
        assertTrue(onion.frames.isEmpty())
        assertEquals(listOf(false), f.failed)
        advanceTimeBy(101)
        assertEquals(2, f.sockets.size)
        f.conn.close()
    }

    @Test fun localCancellationDropsTheQueueAndRetiredRouteStartsNoFallback() = runTest {
        for (explicitClose in listOf(true, false)) {
            val f = Fixture(this)
            val onion = f.sockets.single()
            assertTrue(f.conn.send(write))
            if (explicitClose) f.conn.close() else f.allowed = false
            advanceTimeBy(101)
            onion.open()
            onion.fail()
            assertTrue(onion.frames.isEmpty())
            assertEquals(1, f.sockets.size)
            assertTrue(f.failed.isEmpty())
            assertEquals(RelayState.DISCONNECTED, f.conn.state.value)
            assertFalse(f.conn.send(count))
            f.conn.close()
        }
    }

    @Test fun bothFailedReportThePublicFailureEvenIfTheOnionFailsLast() = runTest {
        val sockets = mutableListOf<Socket>()
        val dial = SelectedRelayDial(url, alias, WebSocket.Factory { req, listener ->
            Socket(req, listener).also(sockets::add)
        }, this, { true }, {}, headStartMs = 100)
        val failures = mutableListOf<Pair<WebSocket, Throwable>>()
        dial.newWebSocket(Request.Builder().url(alias).build(), object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failures.add(webSocket to t)
            }
        })
        advanceTimeBy(101)
        val public = sockets.last()
        val failure = java.io.IOException("public unavailable")
        public.observer.onFailure(public, failure, null)
        assertTrue(failures.isEmpty())
        sockets.first().fail()
        assertEquals(listOf(public to failure), failures)
        assertFalse(dial.send(read))
    }

    @Test fun openingBothTheOwnerAndThePreparedProofNotifiesOutsideTheDialLock() = runTest {
        val sockets = mutableListOf<Socket>()
        val dial = SelectedRelayDial(url, alias, WebSocket.Factory { req, listener ->
            Socket(req, listener).also(sockets::add)
        }, this, { true }, {}, headStartMs = 100)
        val delivered = mutableListOf<WebSocket>()
        val observer = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                assertFalse(Thread.holdsLock(dial))
                delivered.add(webSocket)
            }
        }
        val request = Request.Builder().url(alias).build()
        dial.newWebSocket(request, observer)
        advanceTimeBy(101)
        val public = sockets.last()
        val onion = sockets.first()
        public.open()
        onion.open()
        assertEquals(listOf(public), delivered)
        requireNotNull(dial.takeOnion()).newWebSocket(request, observer)
        assertEquals(listOf(public, onion), delivered)
        dial.cancel()
        onion.cancel()
    }

    @Test fun queueCapacityRejectsExcessBeforeAdmission() = runTest {
        val f = Fixture(this)
        repeat(256) { assertTrue(f.conn.send(read)) }
        assertFalse(f.conn.send(count))
        assertFalse(f.conn.requests.hasPendingCount())
        f.sockets.single().open()
        assertEquals(256, f.sockets.single().frames.size)
        f.conn.close()
    }
}
