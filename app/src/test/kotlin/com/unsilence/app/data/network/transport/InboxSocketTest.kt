package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.InboxWrite
import com.unsilence.app.data.relay.InboxWriteAuth
import com.unsilence.app.data.relay.LocalReplySigner
import com.unsilence.app.data.relay.PendingCopies
import com.unsilence.app.data.relay.RelayState
import com.unsilence.app.data.relay.deliverWraps
import com.unsilence.app.data.relay.normalizeRelayUrl
import com.unsilence.app.data.relay.sealThreadReply
import com.unsilence.app.data.relay.ReplyAudience
import com.unsilence.app.data.relay.extractEventIdFromRaw
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class InboxSocketTest {
    @Test fun signedAddressesCannotOptIntoPrivateNetworksOrRedirects() {
        val underlying = OkHttpClient.Builder().dns {
            listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)), InetAddress.getLoopbackAddress())
        }.build()
        val clients = TransportClients(underlying) { error("no previews") }
        val inbox = clients.inbox
        assertFalse(inbox.followRedirects)
        assertFalse(inbox.followSslRedirects)
        assertFalse(inbox.retryOnConnectionFailure)
        assertThrows(IOException::class.java) { inbox.dns.lookup("inbox.example") }
        listOf("localhost", "wss://192.168.1.1", "wss://[::1]", "ws://100.64.0.1",
            "ws://" + "a".repeat(54) + "yd.onion").forEach { assertNull(normalizeRelayUrl(it)) }
    }

    @Test fun realSocketDeliversTwoCopiesOnOneConnectionAndNeverAnswersRelayChallenge() = deliver(false)

    @Test fun realSocketAnswersOnlyOnOptInAndUsesThatSameConnectionForBothCopies() = deliver(true)

    private fun deliver(optIn: Boolean) = runBlocking {
        val peer = MockWebServer().apply { start(InetAddress.getLoopbackAddress(), 0) }
        val lane = RouteLane(1, 0, false, {}).apply { open(NetworkRoute.Tor) }
        // Stand in for the synthetic Tor DNS answer. The fixture never reaches any other address.
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns { listOf(InetAddress.getLoopbackAddress()) }.build()
        val clients = TransportClients(client, tor = true, lane = lane) { error("no previews") }
        val sender = NostrSignerSync(KeyPair())
        val recipient = NostrSignerSync(KeyPair())
        val target = ReplyAudience("12".repeat(32), "23".repeat(32), recipient.pubKey)
        val copies = sealThreadReply(sender, target, "secret text", 1_790_000_000L)
        val seen = CopyOnWriteArrayList<String>()
        val closed = CompletableDeferred<Int>()
        peer.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""["AUTH","challenge"]""")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                seen += text
                extractEventIdFromRaw(text)?.let { webSocket.send("""["OK","$it",true,""]""") }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(code)
            }
        }))
        val url = "ws://inbox.example:${peer.port}"
        val pending = PendingCopies(sender.pubKey, copies, listOf(url), listOf(url))
        val auth = if (optIn) InboxWriteAuth(pending, setOf(url), LocalReplySigner(sender)) else null
        val conn = lane.privateConnection(clients.inbox, url) { true }
        try {
            conn.connect()
            conn.awaitConnected()
            assertEquals(RelayState.CONNECTED, conn.state.value)
            val ok = mutableSetOf<String>()
            withTimeout(3_000) {
                conn.deliverWraps(url, pending.remaining().getValue(url), { true }, auth) { id, result ->
                    assertEquals(InboxWrite.Accepted, result)
                    ok.add(id)
                }
            }
            assertEquals(setOf(copies.sender.id, copies.recipient.id), ok)
            assertEquals("wss://private.invalid", conn.url)
            assertEquals(1, peer.requestCount)
            val events = if (optIn) {
                assertTrue(seen.first().startsWith("[\"AUTH\""))
                assertTrue(sender.pubKey in seen.first() && "challenge" in seen.first())
                assertFalse("private.invalid" in seen.first() || "secret text" in seen.first())
                seen.drop(1)
            } else seen
            assertEquals(2, events.size)
            assertTrue(events.all {
                it.startsWith("[\"EVENT\"") && "secret text" !in it && target.root !in it &&
                    target.parent !in it && "\"kind\":1059" in it
            })
            conn.close()
            assertEquals(1000, withTimeout(3_000) { closed.await() })
        } finally {
            if (conn.state.value != RelayState.DISCONNECTED) conn.close()
            lane.drain()
            peer.shutdown()
        }
    }
}
