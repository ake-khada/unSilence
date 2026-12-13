package com.unsilence.app.data.network.transport

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.DataInputStream
import java.net.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class NetworkRouteOwnerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val boot = CountDownLatch(1)
    private val creates = AtomicInteger()
    private val stops = AtomicInteger()
    private val bootAttempts = AtomicInteger()
    @Volatile private var bootstrapResult = 0
    private var stopResult = 0
    private val runtime = object : TorRuntime {
        override fun create(id: Long) = 0.also { creates.incrementAndGet() }
        override fun bootstrap(id: Long): Int {
            check(boot.await(8, SECONDS))
            bootAttempts.incrementAndGet()
            return bootstrapResult
        }
        override fun scopes(id: Long, content: Long, wallet: Long) = 0
        override fun stop(id: Long) = stopResult.also { stops.incrementAndGet(); boot.countDown() }
    }
    private fun owner(read: suspend () -> NetworkRoute, save: suspend (NetworkRoute) -> Unit = {}) =
        NetworkRouteOwner(scope, read, save, runtime) { error("Preview cache unused") }

    private suspend fun NetworkRouteOwner.phase(expected: RoutePhase) =
        withTimeout(6000) { state.first { it.phase == expected } }

    @After fun finish() { boot.countDown(); scope.cancel() }

    @Test fun roomMediaAndOnionSocketLoseAdmissionImmediatelyOnOwnerOrRouteChange() = runBlocking {
        val routes = NetworkRouteOwner(scope, { NetworkRoute.Direct }, {}, runtime,
            Dns { error("Onion rooms must never call device DNS") }) { error("Unexpected cache") }
        val photo = requireNotNull(RoomMedia.parse("https://images.example/file.jpg", null))
        routes.selectAccount("one")
        routes.phase(RoutePhase.Ready)
        assertNull(routes.privateRelayLane("one", NetworkRoute.Tor))
        assertNull(routes.privateMedia("one", NetworkRoute.Tor, photo) { true })
        routes.select(NetworkRoute.Tor)
        boot.countDown()
        assertEquals(NetworkRoute.Tor, routes.phase(RoutePhase.Ready).route)
        val lane = requireNotNull(routes.privateRelayLane("one", NetworkRoute.Tor))
        val tor = requireNotNull(routes.torContentFor(lane))
        assertFalse(tor.onionRelay.followRedirects)
        assertFalse(tor.onionRelay.followSslRedirects)
        assertNull(routes.privateMedia("one", NetworkRoute.Direct, photo) { true })
        val calls = routes.privateMedia("one", NetworkRoute.Tor, photo) { true } as OkHttpClient
        val synthetic = calls.dns.lookup(photo.url.host).single()
        assertEquals(photo.url.host, synthetic.hostName)
        assertEquals(0x20, synthetic.address.first().toInt())
        assertSame(tor.media.socketFactory, calls.socketFactory)
        assertNotSame(tor.onionRelay.socketFactory, calls.socketFactory)
        routes.selectAccount("two")
        assertNull(routes.torContentFor(lane))
        assertNull(routes.privateRelayLane("one", NetworkRoute.Tor))
        assertThrows(IOException::class.java) { calls.dns.lookup(photo.url.host) }
        val next = withTimeout(3_000) {
            while (routes.privateRelayLane("two", NetworkRoute.Tor) == null) yield()
            checkNotNull(routes.privateRelayLane("two", NetworkRoute.Tor))
        }
        routes.select(NetworkRoute.Direct)
        assertNull(routes.torContentFor(next))
        assertNull(routes.privateMedia("two", NetworkRoute.Tor, photo) { true })
        assertEquals(NetworkRoute.Direct, routes.phase(RoutePhase.Ready).route)
    }

    @Test fun torCooldownsSurviveHandoverAndResetWithExplicitRouteOrAccountChanges() = runBlocking {
        val routes = owner({ NetworkRoute.Tor })
        routes.phase(RoutePhase.Idle)
        val first = requireNotNull(routes.torRelayCooldowns)
        routes.defaultNetworkChanged(false)
        assertSame(first, routes.torRelayCooldowns)
        routes.defaultNetworkChanged(true)
        assertSame(first, routes.torRelayCooldowns)
        routes.selectAccount("new account")
        val second = requireNotNull(routes.torRelayCooldowns)
        assertNotSame(first, second)
        routes.select(NetworkRoute.Direct)
        assertNull(routes.torRelayCooldowns)
        routes.select(NetworkRoute.Tor)
        assertNotSame(second, requireNotNull(routes.torRelayCooldowns))
    }

    @Test fun privateSocketAndPendingLookupAreRetiredByAccountAndRouteChanges() = runBlocking {
        val routes = owner({ NetworkRoute.Direct })
        routes.selectAccount("one")
        val first = withTimeout(3_000) {
            while (routes.privateRelayLane("one") == null) yield()
            checkNotNull(routes.privateRelayLane("one"))
        }
        assertNull(routes.privateRelayLane("two"))
        val raw = first.privateSocket()
        routes.selectAccount("two")
        assertNull(routes.privateRelayLane("one"))
        assertThrows(IOException::class.java) { first.privateSocket() }
        val second = withTimeout(3_000) {
            while (routes.privateRelayLane("two") == null) yield()
            checkNotNull(routes.privateRelayLane("two"))
        }
        assertTrue(raw.isClosed)
        val resolving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = async(Dispatchers.IO) {
            runCatching {
                second.privateLookup {
                    resolving.countDown()
                    check(release.await(4, SECONDS))
                    arrayOf(InetAddress.getLoopbackAddress())
                }
            }
        }
        try {
            assertTrue(resolving.await(3, SECONDS))
            routes.select(NetworkRoute.Tor)
            assertNull(routes.privateRelayLane("two"))
            assertThrows(IOException::class.java) { second.privateSocket() }
        } finally {
            release.countDown()
            boot.countDown()
        }
        assertTrue(pending.await().exceptionOrNull() is RouteUnavailableException)
        assertThrows(IOException::class.java) { second.privateLookup { error("No DNS after switch") } }
        assertEquals(NetworkRoute.Tor, routes.phase(RoutePhase.Ready).route)
        assertNull(routes.privateRelayLane("two"))
    }

    @Test fun queuedReadWaitsForRestoreBeforeDirectCanConnect() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            val gate = CompletableDeferred<NetworkRoute>()
            val routes = owner({ gate.await() })
            val request = Request.Builder().url(server.url("/")).build()
            val call = TransportModule.nip11(routes.transport).newCall(request)
            val read = async(Dispatchers.IO) { call.execute().use { it.body.string() } }
            assertNull(server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS))
            gate.complete(NetworkRoute.Direct)
            assertEquals("ok", withTimeout(5000) { read.await() })
            assertEquals(0, creates.get())
        }
    }

    @Test fun storedTorStaysDormantUntilNetworkDemandAndUnreadyWalletIsNeverSent() = runBlocking {
        val routes = owner({ NetworkRoute.Tor })
        routes.phase(RoutePhase.Idle)
        assertEquals(0, creates.get())
        val request = Request.Builder().url("https://127.0.0.1/").build()
        val wallet = TransportModule.lnurl(routes.transport).newCall(request)
        assertThrows(RouteUnavailableException::class.java) { wallet.execute() }
        routes.phase(RoutePhase.Connecting)
        routes.foreground()
        routes.select(NetworkRoute.Tor)
        routes.selectAccount("first")
        routes.walletChanged()
        boot.countDown()
        routes.phase(RoutePhase.Ready)
        assertEquals(1, creates.get())
    }

    @Test fun corruptRestoreAndFailedWritesStayBlockedUntilExplicitRecovery() = runBlocking {
        var writable = false
        val routes = owner({ throw IOException("Unreadable") }) { if (!writable) throw IOException("Read only") }
        routes.phase(RoutePhase.Blocked)
        routes.selectAccount("account")
        routes.walletChanged()
        val f = TransportModule.nip11(routes.transport)
        val req = Request.Builder().url("https://127.0.0.1/").build()
        assertThrows(RouteUnavailableException::class.java) { f.newCall(req).execute() }
        routes.select(NetworkRoute.Tor)
        routes.phase(RoutePhase.Blocked)
        assertEquals(0, creates.get())
        assertThrows(RouteUnavailableException::class.java) { f.newCall(req).execute() }
        writable = true
        routes.select(NetworkRoute.Direct)
        assertEquals(NetworkRoute.Direct, routes.phase(RoutePhase.Ready).route)
    }

    @Test fun failedBootstrapAndStaleCompletionCannotRestoreDirect() = runBlocking {
        bootstrapResult = 6
        val saved = mutableListOf<NetworkRoute>()
        val routes = owner({ NetworkRoute.Direct }) { saved.add(it) }
        routes.phase(RoutePhase.Ready)
        val old = TransportModule.nip11(routes.transport).newCall(Request.Builder().url("https://127.0.0.1/").build())
        routes.select(NetworkRoute.Tor)
        routes.phase(RoutePhase.Connecting)
        boot.countDown()
        routes.phase(RoutePhase.Blocked)
        assertThrows(RouteUnavailableException::class.java) { old.execute() }
        assertEquals(listOf(NetworkRoute.Tor), saved)
        routes.select(NetworkRoute.Direct)
        routes.phase(RoutePhase.Ready)
        assertEquals(listOf(NetworkRoute.Tor, NetworkRoute.Direct), saved)
    }

    @Test fun retiredDirectLookupNeverConnectsWhenSystemDnsReturnsLate() {
        MockWebServer().use { server ->
            val start = CountDownLatch(1)
            val release = CountDownLatch(1)
            val lane = RouteLane(1, 0, false, {}, Dns {
                start.countDown()
                check(release.await(5, SECONDS))
                listOf(InetAddress.getLoopbackAddress())
            }, null)
            lane.open(NetworkRoute.Direct)
            val clients = lane.clients(false) { error("unused") }
            val req = Request.Builder().url(server.url("/").newBuilder().host("held.test").build()).build()
            val read = CompletableFuture.supplyAsync { runCatching { clients.nip11.newCall(req).execute().close() }.exceptionOrNull() }
            assertTrue(start.await(5, SECONDS))
            lane.invalidate()
            lane.drain()
            val drained = CompletableFuture.runAsync { lane.awaitLookups() }
            assertFalse(drained.isDone)
            release.countDown()
            drained.get(5, SECONDS)
            assertTrue(read.get(5, SECONDS) is IOException)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun switchClosesUpgradedSocketUnfinishedBodyIdlePoolAndUnstartedCall() = runBlocking {
        MockWebServer().use { server ->
            val routes = owner({ NetworkRoute.Direct })
            routes.phase(RoutePhase.Ready)
            val factory = TransportModule.nip11(routes.transport)
            val req = Request.Builder().url(server.url("/")).build()
            val stale = factory.newCall(req)
            server.enqueue(MockResponse().setBody("one"))
            factory.newCall(req).execute().use { assertEquals("one", it.body.string()) }
            server.enqueue(MockResponse().setBody("a").setHeader("Content-Length", 50))
            val response = factory.newCall(req).execute()
            assertEquals('a'.code.toByte(), response.body.source().readByte())
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
            val opened = CompletableFuture<Unit>()
            val closed = CompletableFuture<Throwable>()
            val socket = TransportModule.relay(routes.transport).newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(t) }
            })
            try {
                opened.get(6, SECONDS)
                routes.select(NetworkRoute.Tor)
                assertFalse(socket.send("retired"))
                routes.phase(RoutePhase.Connecting)
                assertTrue(closed.get(5, SECONDS) is RouteUnavailableException)
                val interrupted = assertThrows(IOException::class.java) { response.body.source().readByte() }
                assertNotNull(interrupted.routeInterruption())
                assertThrows(RouteUnavailableException::class.java) { stale.execute() }
                assertEquals(3, server.requestCount)
            } finally { response.close(); boot.countDown() }
        }
    }

    @Test fun establishedTorWaitsForANewChannelAfterLossWithoutRewritingThePreference() = runBlocking {
        val routes = owner({ NetworkRoute.Tor }) { error("Handover must preserve the saved choice") }
        routes.foreground()
        boot.countDown()
        val first = routes.phase(RoutePhase.Ready)
        val old = TransportModule.lnurl(routes.transport).newCall(Request.Builder().url("https://unused.invalid/").build())

        routes.defaultNetworkChanged(false)
        assertEquals(RoutePhase.Reconnecting, routes.state.value.phase)
        assertThrows(RouteUnavailableException::class.java) { old.execute() }
        withTimeout(3000) { while (stops.get() == 0) delay(5) }
        routes.networkAvailable() // A stale validation callback while there is no default.
        assertEquals(1, creates.get())
        assertEquals(RoutePhase.Reconnecting, routes.state.value.phase)

        routes.defaultNetworkChanged(true)
        val recovered = routes.phase(RoutePhase.Ready)
        assertEquals(NetworkRoute.Tor, recovered.route)
        assertTrue(recovered.generation > first.generation)
        assertEquals(2, creates.get())
    }

    @Test fun replacementWithoutAnOfflineGapAlsoRetiresTheOldTorRuntime() = runBlocking {
        val routes = owner({ NetworkRoute.Tor })
        routes.foreground()
        boot.countDown()
        val first = routes.phase(RoutePhase.Ready)
        routes.defaultNetworkChanged(true)
        assertTrue(routes.phase(RoutePhase.Ready).generation > first.generation)
        assertEquals(1, stops.get())
        assertEquals(2, creates.get())
    }

    @Test fun aHandoverInTheBackgroundDoesNotStartTorUntilThereIsDemand() = runBlocking {
        val routes = owner({ NetworkRoute.Tor })
        routes.foreground()
        boot.countDown()
        routes.phase(RoutePhase.Ready)
        routes.background()
        routes.defaultNetworkChanged(false)
        routes.phase(RoutePhase.Idle)
        routes.defaultNetworkChanged(true)
        routes.networkAvailable()
        assertEquals(RoutePhase.Idle, routes.state.value.phase)
        assertEquals(1, creates.get())
        routes.foreground()
        routes.phase(RoutePhase.Ready)
        assertEquals(2, creates.get())
    }

    @Test fun directNetworkChangesKeepClientsAndLeaveTorStopped() = runBlocking {
        val routes = owner({ NetworkRoute.Direct })
        val original = routes.phase(RoutePhase.Ready)
        routes.defaultNetworkChanged(false)
        routes.defaultNetworkChanged(true)
        routes.defaultNetworkChanged(true)
        assertEquals(original, routes.state.value)
        assertEquals(0, creates.get())
        assertEquals(0, stops.get())
    }

    @Test fun changingBackToDirectWhileNativeBootstrapIsRunningCannotReopenTor() = runBlocking {
        val routes = owner({ NetworkRoute.Direct })
        routes.phase(RoutePhase.Ready)
        routes.select(NetworkRoute.Tor)
        routes.phase(RoutePhase.Connecting)
        routes.select(NetworkRoute.Direct)
        assertEquals(NetworkRoute.Direct, routes.phase(RoutePhase.Ready).route)
        assertEquals(1, stops.get())
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("direct"))
            val request = Request.Builder().url(server.url("/")).build()
            TransportModule.nip11(routes.transport).newCall(request).execute().use {
                assertEquals("direct", it.body.string())
            }
            assertEquals(NetworkRoute.Direct, routes.state.value.route)
        }
    }

    @Test fun unexpectedStorageErrorKeepsTheChooserRecoverable() = runBlocking {
        val routes = owner({ throw IllegalStateException("store unavailable") })
        routes.phase(RoutePhase.Blocked)
        routes.select(NetworkRoute.Direct)
        assertEquals(NetworkRoute.Direct, routes.phase(RoutePhase.Ready).route)
    }

    @Test fun torStartsWhileRetiredLookupIsPendingButCannotAdmitUntilItFinishes() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dns = Dns {
            started.countDown()
            check(release.await(6, SECONDS))
            listOf(InetAddress.getLoopbackAddress())
        }
        val routes = NetworkRouteOwner(scope, { NetworkRoute.Direct }, {}, runtime, dns) { error("unused") }
        routes.phase(RoutePhase.Ready)
        val request = Request.Builder().url("https://held.test/").build()
        val call = TransportModule.nip11(routes.transport).newCall(request)
        val refused = async(Dispatchers.IO) { runCatching { call.execute().close() }.exceptionOrNull() }
        try {
            assertTrue(started.await(5, SECONDS))
            routes.select(NetworkRoute.Tor)
            routes.phase(RoutePhase.Connecting)
            withTimeout(2000) { while (creates.get() == 0) yield() }
            boot.countDown()
            assertNull(withTimeoutOrNull(150) { routes.state.first { it.phase == RoutePhase.Ready } })
            release.countDown()
            assertEquals(NetworkRoute.Tor, routes.phase(RoutePhase.Ready).route)
            assertNotNull(refused.await()?.routeInterruption())
        } finally { release.countDown() }
    }

    @Test fun channelTimeoutStaysOnTorAndRetriesWhenTheNetworkReturns() = runBlocking {
        bootstrapResult = 2
        val routes = owner({ NetworkRoute.Tor })
        routes.foreground()
        boot.countDown()
        withTimeout(2000) { while (bootAttempts.get() == 0) yield() }
        assertEquals(RoutePhase.Connecting, routes.state.value.phase)
        assertThrows(RouteUnavailableException::class.java) {
            TransportModule.lnurl(routes.transport).newCall(Request.Builder().url("https://unused.invalid/").build()).execute()
        }
        bootstrapResult = 0
        routes.networkAvailable()
        assertEquals(NetworkRoute.Tor, routes.phase(RoutePhase.Ready).route)
        assertEquals(1, creates.get())
        assertEquals(2, bootAttempts.get())
    }

    @Test fun failedNativeStopKeepsDirectBlockedUntilRetirementSucceeds() = runBlocking {
        val routes = owner({ NetworkRoute.Tor })
        routes.foreground()
        boot.countDown()
        routes.phase(RoutePhase.Ready)
        stopResult = 1
        routes.select(NetworkRoute.Direct)
        routes.phase(RoutePhase.Blocked)
        val http = TransportModule.nip11(routes.transport)
        val request = Request.Builder().url("https://unused.invalid/").build()
        assertThrows(RouteUnavailableException::class.java) { http.newCall(request).execute() }
        stopResult = 0
        routes.select(NetworkRoute.Direct)
        assertEquals(NetworkRoute.Direct, routes.phase(RoutePhase.Ready).route)
        assertEquals(2, stops.get())
    }

    @Test fun retiringPlatformSocksProxyClosesPartlyReadResponse() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { proxy ->
            val route = Proxy(Proxy.Type.SOCKS, proxy.localSocketAddress)
            val selector = object : ProxySelector() {
                override fun select(uri: URI) = listOf(route)
                override fun connectFailed(uri: URI, address: SocketAddress, e: IOException) = Unit
            }
            val lane = RouteLane(1, 0, false, {}, Dns { error("Proxy must resolve origin") }, selector)
            val done = CompletableFuture.supplyAsync {
                proxy.accept().use { connection ->
                    connection.soTimeout = 5000
                    val input = DataInputStream(connection.getInputStream())
                    val output = connection.getOutputStream()
                    assertEquals(5, input.readUnsignedByte())
                    input.readFully(ByteArray(input.readUnsignedByte()))
                    output.write(byteArrayOf(5, 0))
                    val header = ByteArray(4).also(input::readFully)
                    assertArrayEquals(byteArrayOf(5, 1, 0, 3), header)
                    val host = ByteArray(input.readUnsignedByte()).also(input::readFully)
                    assertEquals("example.test", host.toString(Charsets.US_ASCII))
                    input.readUnsignedShort()
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    val reader = input.bufferedReader(Charsets.US_ASCII)
                    while (!reader.readLine().isNullOrEmpty()) { }
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 30\r\n\r\nx".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    input.read()
                }
            }
            lane.open(NetworkRoute.Direct)
            val http = lane.clients(false) { error("unused") }.nip11
            val req = Request.Builder().url("http://example.test/").build()
            http.newCall(req).execute().use { response ->
                assertEquals('x'.code.toByte(), response.body.source().readByte())
                lane.drain()
                val interrupted = assertThrows(IOException::class.java) { response.body.source().readByte() }
                assertNotNull(interrupted.routeInterruption())
                assertEquals(-1, done.get(5, SECONDS))
            }
        }
    }
}
