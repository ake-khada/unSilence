package com.unsilence.app.data.network.transport

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.*
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.unsilence.app.ui.relays.template
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.SECONDS

class PrivateOnionRoomTest {
    private val host = "a".repeat(54) + "yd.onion"
    private val peer = MockWebServer().apply { start(InetAddress.getLoopbackAddress(), 0) }
    private val address = requireNotNull(PrivateRelayAddress.parse("ws://$host:${peer.port}/private/"))
    private val lane = RouteLane(1, 0, false, {}).apply { open(NetworkRoute.Tor) }
    private val lookups = CopyOnWriteArrayList<String>()
    private val clients = TransportClients(
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns { name ->
            lookups.add(name)
            listOf(InetAddress.getLoopbackAddress())
        }.build(), tor = true, lane = lane,
    ) { error("Room must not open the preview cache") }

    @After fun stop() {
        lane.drain()
        peer.shutdown()
    }

    @Test fun sameAddressHasTwoIndependentSocketsAndOnlyTheRoomGetsItsProofAndPost() = runBlocking {
        val publicFrames = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<String>()
        fun upgrade(accept: (WebSocket, String) -> Unit) =
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, "")
                }
                override fun onMessage(webSocket: WebSocket, text: String) = accept(webSocket, text)
            })
        peer.enqueue(upgrade { _, text -> publicFrames.add(text) })
        peer.enqueue(upgrade { socket, text ->
            frames.add(text)
            if (frames.size == 1) socket.send("""["AUTH","private-only"]""")
            extractEventIdFromRaw(text)?.let { socket.send("""["OK","$it",true,""]""") }
        })
        val sender = ZapCryptoTestFixture().sender
        val memory = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        val processor = EventProcessor(memory, SignatureVerifier())
        val public = RelayConnection(address.url, AppTransport { clients }.sockets { onionRelay })
        public.connect()
        public.awaitConnected()
        val publicSub = """["REQ","public",{"kinds":[0]}]"""
        assertTrue(public.send(publicSub))
        processor.registerTap { public.send("unexpected hydration") }
        val roomConnection = clients.privateOnion(address) { true }
        val session = PrivateRoomSession(roomConnection, processor)
        val accepted = CompletableDeferred<String>()
        val reader = launch(Dispatchers.IO) {
            session.read({}) { events -> accepted.complete(events.single().id) }
        }
        try {
            withTimeout(5_000) { while (session.challenge == null || publicFrames.isEmpty()) delay(10) }
            repeat(2) {
                val request = requireNotNull(peer.takeRequest(1, SECONDS))
                assertEquals("$host:${peer.port}", request.getHeader("Host"))
                assertEquals("/private/", request.path)
            }
            assertEquals("wss://private.invalid", roomConnection.url)
            assertNull(roomConnection.activeTorCooldowns)
            assertTrue(roomConnection.usesTorTimeouts)
            assertEquals(1, frames.size)
            assertTrue(frames.single().startsWith("""["REQ","room","""))
            assertTrue(session.signIn(requireNotNull(session.challenge), address, sender.pubkey) { sender.signer.sign(it) })
            val note = sender.signer.sign(RoomDraft("this room only").template(120))
            assertTrue(session.send(note))
            assertEquals(note.id, withTimeout(2_000) { accepted.await() })
            assertEquals(4, frames.size)
            assertTrue(frames[1].contains("""["relay","${address.url}"]"""))
            assertTrue(frames[1].contains("""["challenge","private-only"]"""))
            assertEquals(frames[0], frames[2])
            assertTrue(frames[3].contains(note.id))
            assertEquals(listOf(publicSub), publicFrames)
            lane.invalidate()
            assertFalse(roomConnection.send(publicSub))
        } finally {
            reader.cancelAndJoin()
            public.close()
        }
    }

    @Test fun anUpgradeRedirectNeverReceivesARoomRequest() = runBlocking {
        val other = "b".repeat(54) + "yd.onion"
        peer.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "http://$other:${peer.port}/trap"))
        peer.enqueue(MockResponse().setResponseCode(403))
        val room = clients.privateOnion(address) { true }
        try {
            room.connect()
            withTimeout(3_000) { room.state.first { it == RelayState.FAILED } }
            assertEquals(listOf(host), lookups)
            assertEquals(1, peer.requestCount)
        } finally { room.close() }
    }

    @Test fun expiredVisitOrWrongLaneCannotStartAnUpgrade() {
        val local = requireNotNull(PrivateRelayAddress.parse("localhost"))
        assertThrows(IOException::class.java) { clients.privateOnion(local) { true } }
        assertThrows(IOException::class.java) { clients.privateOnion(address) { false }.connect() }
        val connection = clients.privateOnion(address) { true }
        lane.invalidate()
        assertThrows(IOException::class.java) { connection.connect() }
        assertTrue(lookups.isEmpty())
        assertEquals(0, peer.requestCount)
    }
}
