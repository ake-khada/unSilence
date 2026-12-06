package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.categorizeTransportFailure
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

class AppTransportTest {
    private class RecordingProxy(val route: Proxy) : ProxySelector() {
        val hosts = mutableListOf<String>()
        override fun select(uri: URI): List<Proxy> = listOf(route).also { hosts += uri.host }
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    @Test fun onionStaysOffDirectDnsAndSystemProxyIncludingRedirects() {
        MockWebServer().use { proxy ->
            proxy.start()
            val selector = RecordingProxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
            val resolved = mutableListOf<String>()
            val client = OkHttpClient.Builder().directDestinations(Dns { host ->
                resolved += host
                throw AssertionError("Unexpected DNS for $host")
            }, selector).build()
            try {
                for (host in listOf("private.onion", "Private.OnIoN.", "onion")) {
                    assertThrows(RouteUnavailableException::class.java) {
                        client.newCall(Request.Builder().url("https://$host/").build()).execute().close()
                    }
                    assertThrows(RouteUnavailableException::class.java) { client.dns.lookup(host) }
                }
                assertTrue(selector.hosts.isEmpty())
                assertEquals(0, proxy.requestCount)
                proxy.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://redirect.onion/image"))
                assertThrows(RouteUnavailableException::class.java) {
                    client.newCall(Request.Builder().url("http://public.example/start").build()).execute().close()
                }
                assertEquals(listOf("public.example"), selector.hosts)
                assertEquals(1, proxy.requestCount)
                assertTrue(resolved.isEmpty())
            } finally { client.connectionPool.evictAll() }
        }
    }

    @Test fun blockedWebSocketReportsALocalFailureAndDoesNotPenalizeRelay() {
        val selector = RecordingProxy(Proxy.NO_PROXY)
        val client = OkHttpClient.Builder().directDestinations(Dns { error("unexpected DNS") }, selector).build()
        val failure = CompletableFuture<Throwable>()
        val relay = TransportModule.relay(AppTransport { client.withTransportPolicies() })
        val socket = relay.newWebSocket(Request.Builder().url("wss://private.onion").build(), object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failure.complete(t) }
        })
        try {
            val cause = failure.get(5, SECONDS)
            assertTrue(cause.toString(), cause is RouteUnavailableException)
            assertNull(categorizeTransportFailure(cause, null))
            assertTrue(selector.hosts.isEmpty())
        } finally { socket.cancel() }
    }

    @Test fun derivedClientsKeepTheirConcurrencyBudgetsAndWalletPingPolicy() {
        val policies = directClient().withTransportPolicies()
        assertSame(policies.image.dispatcher, policies.avatar.dispatcher)
        assertSame(policies.image.dispatcher, policies.dimensions.dispatcher)
        assertNotSame(policies.media.dispatcher, policies.image.dispatcher)
        assertEquals(12, policies.image.dispatcher.maxRequests)
        assertEquals(6, policies.image.dispatcher.maxRequestsPerHost)
        assertEquals(8, policies.media.dispatcher.maxRequests)
        assertEquals(4, policies.media.dispatcher.maxRequestsPerHost)
        assertEquals(2, policies.nip05.dispatcher.maxRequests)
        assertEquals(2, policies.nip05.dispatcher.maxRequestsPerHost)
        assertEquals(25_000, policies.base.pingIntervalMillis)
        assertEquals(0, policies.balance.pingIntervalMillis)
        assertEquals(0, policies.trending.pingIntervalMillis)
        assertEquals(5_000, policies.avatar.callTimeoutMillis)
        assertEquals(60_000, policies.blossom.writeTimeoutMillis)
    }

    @Test fun ordinaryDirectNamesUseConfiguredDnsAndKeepTheResponse() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("ok"))
            val selector = RecordingProxy(Proxy.NO_PROXY)
            val resolved = mutableListOf<String>()
            val client = OkHttpClient.Builder().directDestinations(Dns { host ->
                resolved += host
                listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }, selector).build()
            val host = "service.onion.example"
            val url = server.url("/").newBuilder().host(host).build()
            val calls = TransportModule.nip11(AppTransport { client.withTransportPolicies() })
            calls.newCall(Request.Builder().url(url).build()).execute().use { assertEquals("ok", it.body.string()) }
            assertEquals(listOf(host), resolved)
            assertEquals(listOf(host), selector.hosts)
            client.connectionPool.evictAll()
        }
    }

    @Test fun longLivedHttpAndSocketFactoriesSelectTheCurrentTransportForEachOperation() {
        MockWebServer().use { server ->
            server.start()
            fun clients(label: String) = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Fixture-Route", label).build())
            }.build().withTransportPolicies()
            val first = clients("first")
            val second = clients("second")
            var current = first
            val transport = AppTransport { current }
            val calls = TransportModule.nip11(transport)
            val sockets = TransportModule.relay(transport)
            val request = Request.Builder().url(server.url("/")).build()
            try {
                for (generation in listOf(first, second)) {
                    current = generation
                    server.enqueue(MockResponse().setBody("ok"))
                    calls.newCall(request).execute().use { assertEquals("ok", it.body.string()) }
                    server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
                    val opened = CompletableFuture<Unit>()
                    val ws = sockets.newWebSocket(request, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            opened.completeExceptionally(t)
                        }
                    })
                    try {
                        opened.get(5, SECONDS)
                        val expected = if (generation === first) "first" else "second"
                        repeat(2) { assertEquals(expected, server.takeRequest(5, SECONDS)?.getHeader("X-Fixture-Route")) }
                    } finally { ws.cancel() }
                }
            } finally {
                first.base.connectionPool.evictAll()
                second.base.connectionPool.evictAll()
            }
        }
    }
}
