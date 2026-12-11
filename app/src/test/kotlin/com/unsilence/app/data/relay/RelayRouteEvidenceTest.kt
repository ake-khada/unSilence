package com.unsilence.app.data.relay

import android.content.ContextWrapper
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.network.transport.TorRuntime
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import org.junit.Assert.*
import org.junit.Test

class RelayRouteEvidenceTest {
    @Test fun onlyConfirmedTrafficOnThisContentLaneIsVisible() = runTest {
        val runtime = object : TorRuntime {
            override fun create(id: Long) = 0
            override fun bootstrap(id: Long) = 0
            override fun scopes(id: Long, content: Long, wallet: Long) = 0
            override fun stop(id: Long) = 0
        }
        val routes = NetworkRouteOwner(backgroundScope, { NetworkRoute.Direct }, {}, runtime) { error("unused") }
        routes.state.first { it.phase == RoutePhase.Ready }
        val context = object : ContextWrapper(null) {}
        val caps = RelayCapabilitiesStore(context, NetworkMonitor(context), routes)
        val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        val processor = EventProcessor(store, SignatureVerifier())
        processor.setTestScope(backgroundScope)
        val url = "wss://relay.example"
        fun socket(wallet: Boolean = false): RelayConnection {
            val factory = routes.transport.sockets(funds = wallet) {
                WebSocket.Factory { req, listener ->
                    val peer = AdmissionSocket()
                    val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("OK").build()
                    listener.onOpen(peer, response)
                    peer
                }
            }
            return RelayConnection(url, factory, caps).also { it.connect() }
        }
        val conn = socket()
        fun result() = routes.relayHistory.value.snapshot().entries[url]
        try {
            val req = """["REQ","s",{"kinds":[1]}]"""
            val eose = """["EOSE","s"]"""
            assertNull(result())
            processor.process(eose, conn)
            conn.send(req)
            processor.process("""["EOSE","other"]""", conn)
            processor.process("""["CLOSED","s","restricted"]""", conn)
            processor.process(eose, conn)
            assertNull(result())

            conn.send(req)
            processor.process(eose, conn)
            assertNotNull(result()?.readAt)
            val id = "a".repeat(64)
            val payload = """{"id":"$id"}"""
            conn.send("""["AUTH",$payload]""")
            conn.recordPublishReply(id, true)
            assertNull(result()?.publishedAt)
            conn.send("""["EVENT",$payload]""")
            conn.recordPublishReply(id, false)
            assertNull(result()?.publishedAt)
            conn.send("""["EVENT",$payload]""")
            conn.recordPublishReply(id, true)
            assertNotNull(result()?.publishedAt)

            routes.selectAccount("other")
            processor.process(eose, conn)
            assertNull(result())
            testScheduler.runCurrent()
            val wallet = socket(wallet = true)
            try {
                wallet.send(req)
                processor.process(eose, wallet)
                assertNull(result())
            } finally { wallet.close() }
            val fresh = socket()
            try {
                val crypto = ZapCryptoTestFixture()
                fresh.send(req)
                val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "fixture")
                processor.process("""["EVENT","s",${NostrJson.encodeToString(event)}]""", fresh)
                assertNotNull(result()?.readAt)
                assertNull(result()?.publishedAt)
            } finally { fresh.close() }
        } finally {
            conn.close()
            processor.stop()
        }
    }
}
