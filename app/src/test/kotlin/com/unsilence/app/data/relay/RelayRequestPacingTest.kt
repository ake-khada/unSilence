package com.unsilence.app.data.relay

import com.unsilence.app.data.network.transport.ArtiSocketFactory
import com.unsilence.app.data.network.transport.AppTransport
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.TOR_EPHEMERAL_HANDSHAKE_MS
import com.unsilence.app.data.network.transport.RouteLane
import com.unsilence.app.data.network.transport.TransportClients
import com.unsilence.app.data.network.transport.withTransportPolicies
import android.content.ContentResolver
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.WOT_REGISTRY_LOOKUP_RELAYS
import kotlinx.coroutines.flow.MutableStateFlow
import com.unsilence.app.data.auth.*
import com.unsilence.app.data.blossom.FeedAvatarFailures
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.PaginatedFetchResult
import com.unsilence.app.data.network.Nip05VerificationCacheEntry
import com.unsilence.app.data.network.Nip05VerificationStatus
import com.unsilence.app.data.network.nip05VerificationCacheKey
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import dagger.Lazy
import com.unsilence.app.domain.model.FeedFilter
import com.unsilence.app.ui.profile.ConnectionsTab
import com.unsilence.app.ui.profile.ConnectionsViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.Dispatcher as ServerDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Exercises production pooled admission/draining with held loopback requests. */
class RelayRequestPacingTest {
    private class Fixture(
        private val bridgeLoopback: Boolean = false,
        private val handshakeGate: CountDownLatch? = null,
        private val stallFirstUpgrade: Boolean = false,
        private val limitEngagementHistory: Boolean = false,
        private val followerIndexes: Boolean = false,
        private val monitorRelay: Boolean = false,
        tor: Boolean = false,
        torReady: Boolean = true,
        val torCooldowns: TorRelayCooldowns? = if (tor) TorRelayCooldowns() else null,
    ) : AutoCloseable {
        val remote = ConcurrentHashMap<String, List<EventDto>>()
        val silentUpgrades = ConcurrentHashMap.newKeySet<String>()
        val held = ConcurrentHashMap.newKeySet<String>()
        val closed = ConcurrentHashMap.newKeySet<String>()
        val requests = CopyOnWriteArrayList<Pair<String, JsonArray>>()
        val closes = CopyOnWriteArrayList<Pair<String, String>>()
        val sockets = ConcurrentHashMap<String, WebSocket>()
        val opens = ConcurrentHashMap<String, AtomicInteger>()
        val attempts = ConcurrentHashMap<String, AtomicInteger>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val server = MockWebServer().apply {
            dispatcher = object : ServerDispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val relay = requireNotNull(request.getHeader("X-Fixture-Relay"))
                    val attempt = attempts.computeIfAbsent(relay) { AtomicInteger() }.incrementAndGet()
                    if (relay in silentUpgrades || (stallFirstUpgrade && attempt == 1)) {
                        return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    check(handshakeGate?.await(5, TimeUnit.SECONDS) != false)
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            sockets[relay] = webSocket
                            opens.computeIfAbsent(relay) { AtomicInteger() }.incrementAndGet()
                            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val arr = NostrJson.parseToJsonElement(text).jsonArray
                            val id = arr[1].jsonPrimitive.content
                            when (arr[0].jsonPrimitive.content) {
                                "REQ" -> {
                                    requests += relay to arr
                                    if (relay !in held) {
                                        val history = remote[relay].orEmpty()
                                        val result = if (limitEngagementHistory) engagementHistory(arr, history) else history
                                        result.forEach { webSocket.send("""["EVENT","$id",${NostrJson.encodeToString(it)}]""") }
                                        webSocket.send(if (relay in closed) """["CLOSED","$id","restricted: fixture"]""" else """["EOSE","$id"]""")
                                    }
                                }
                                "CLOSE" -> closes += relay to id
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { active.decrementAndGet() }
                    })
                }
            }
            start()
        }
        val client = OkHttpClient.Builder()
            .readTimeout(if (stallFirstUpgrade) 0 else 10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
            val request = chain.request()
            val relay = "wss://${request.url.host}"
            check(request.url.host.endsWith(".test") || (bridgeLoopback && isBridgeFallbackRelay(relay)) ||
                (monitorRelay && relay == RelayPool.RELAY_MONITOR_URL) ||
                (followerIndexes && relay in FOLLOWER_INDEX_RELAY_URLS)) { "External network forbidden" }
            chain.proceed(request.newBuilder().header("X-Fixture-Relay", "wss://${request.url.host}").url(server.url("/")).build())
        }.build()
        val context = object : ContextWrapper(null) {}
        val monitor = NetworkMonitor(context)
        val capabilities = RelayCapabilitiesStore(context, monitor) { torCooldowns }
        val keys = KeyManager(context)
        val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        val processor = EventProcessor(store, SignatureVerifier())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val preferences = RelayPreferencesStore(object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }, scope)
        lateinit var subscription: Subscription
        val transport = if (tor) {
            val lane = RouteLane(1, 0, false, {}).apply { if (torReady) open(NetworkRoute.Tor) }
            TransportClients(client, tor = true, lane = lane) { error("No HTTP cache in relay fixture") }
        } else client.withTransportPolicies()
        val pool = RelayPool(
            RelayConnectionFactory(AppTransport { transport }.sockets { relay }, capabilities, RelayTrafficMetrics()), processor,
            Lazy { preferences },
            SigningManager(keys, object : ContentResolver(context) {}), keys, Lazy { store }, capabilities,
            Lazy { subscription }, monitor, Nip11Fetcher(transport.nip11, Lazy { store }),
        )
        init {
            runBlocking { processor.setTestScope(scope) }
            subscription = Subscription(pool, processor, pool, capabilities)
        }
        suspend fun until(predicate: () -> Boolean) = withTimeout(10_000) {
            while (!predicate()) delay(10)
        }
        override fun close() {
            subscription.resetForTest()
            pool.disconnectAll()
            for ((owner, field) in listOf(pool to "scope", capabilities to "persistenceScope", subscription to "reconnectScope")) {
                (owner.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(owner) as CoroutineScope).cancel()
            }
            processor.stop(); scope.cancel()
            client.dispatcher.executorService.shutdownNow(); client.connectionPool.evictAll(); server.shutdown()
        }
    }

    private fun field(owner: Any, name: String): Any =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)!!

    @Test fun `Direct skips onion pool ephemeral and heal without an upgrade or health penalty`() = runBlocking {
        Fixture().use { f ->
            val relay = "ws://" + "a".repeat(54) + "ad.onion"
            val urls = listOf(relay)
            f.pool.connect(urls)
            assertEquals(0, f.pool.connectAndAwait(urls))
            assertNull(f.pool.measureRtt(relay))
            val id = "refs-direct-onion"
            assertEquals(OneShotOutcome.SKIPPED, f.pool.fetchOneShotOutcomes(
                id, urls, """["REQ","$id",{"limit":0}]""", 1000,
            )[relay])
            f.pool.reconnectAll()
            assertTrue(f.attempts.isEmpty())
            assertEquals(0, f.pool.connectedCountOf(urls))
            assertTrue((field(f.pool, "pendingReconnect") as Set<*>).isEmpty())
            assertTrue((field(f.pool, "reconnecting") as Map<*, *>).isEmpty())
            assertEquals(0, f.capabilities.strikesFor(relay))
        }
    }

    @Test fun `starter packs reuse the ready general relay socket`() = runBlocking {
        Fixture(tor = true).use { f ->
            val relay = "wss://packs.test"
            prepare(f, relay)
            f.held.remove(relay)
            assertEquals(SuggestionStatus.Ready, f.pool.fetchFollowPackEvents(listOf(relay)).last().status)
            assertEquals(1, f.requests.count { it.first == relay && it.second[2].jsonObject["kinds"] == buildJsonArray { add(39089) } })
            assertEquals(1, f.opens.getValue(relay).get())
        }
    }

    @Test fun `pack from a healthy relay is delivered before a stalled sibling and stays outside MES`() = runBlocking {
        Fixture(tor = true).use { f ->
            val good = "wss://good-packs.test"
            val slow = "wss://slow-packs.test"
            prepare(f, good)
            prepare(f, slow)
            val crypto = ZapCryptoTestFixture()
            val pack = crypto.signedEvent(crypto.sender, FOLLOW_PACK_KIND, listOf(listOf("d", "garden")) +
                listOf(crypto.sender.pubkey, crypto.recipient.pubkey, crypto.attacker.pubkey).map { listOf("p", it) }, "")
            f.remote[good] = listOf(pack)
            f.held.remove(good)
            val first = CompletableDeferred<FollowPackPage>()
            val last = async {
                f.pool.fetchFollowPackEvents(listOf(good, slow)).onEach {
                    if (it.packs.isNotEmpty()) first.complete(it)
                }.last()
            }
            assertEquals("garden", withTimeout(3_000) { first.await() }.packs.single().dTag)
            assertFalse(last.isCompleted)
            f.until { f.requests.any { it.first == slow } }
            val id = f.requests.first { it.first == slow }.second[1].jsonPrimitive.content
            f.sockets.getValue(slow).send("""["CLOSED","$id","restricted"]""")
            assertEquals(pack.id, last.await().packs.single().eventId)
            assertNull(f.store.getNostrEvent(pack.id))
            assertFalse((field(f.processor, "verifiedEvents") as Map<*, *>).containsKey(pack.id))
            f.until { f.closes.any { it.first == good } }
            assertEquals(2, f.opens.values.sumOf { it.get() })
        }
    }

    @Test fun `packs reuse the bootstrap reader requested before Tor was ready`() = runBlocking {
        Fixture(tor = true).use { f ->
            val relay = "wss://bootstrap-packs.test"
            f.pool.suspendSocketsForBackground()
            f.pool.addPurpose(relay, ConnectionPurpose.PERSISTENT)
            f.pool.connect(listOf(relay))
            f.pool.resumeSocketsForForeground()
            assertEquals(SuggestionStatus.Ready, f.pool.fetchFollowPackEvents(listOf(relay)).last().status)
            f.pool.connect(listOf(relay))
            f.until { f.pool.healthyReadRelayUrls().contains(relay) }
            assertEquals(1, f.opens.getValue(relay).get())
        }
    }

    @Test fun `cold pack readers do not queue behind three stalled pooled handshakes`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(tor = true, handshakeGate = gate).use { f ->
            val urls = (1..6).map { "wss://cold-$it.test" }
            f.silentUpgrades.addAll(urls.take(3))
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, FOLLOW_PACK_KIND, listOf(listOf("d", "garden")) +
                listOf(crypto.sender.pubkey, crypto.recipient.pubkey, crypto.attacker.pubkey).map { listOf("p", it) }, "")
            for (url in urls.drop(3).take(2)) f.remote[url] = listOf(event)
            f.pool.connect(urls)
            f.until { urls.all(f.attempts::containsKey) }
            val first = async { f.pool.fetchFollowPackEvents(urls).first { it.packs.isNotEmpty() } }
            delay(1_000)
            gate.countDown()
            assertEquals(event.id, withTimeout(1_500) { first.await() }.packs.single().eventId)
            f.until { f.closes.isNotEmpty() }
            assertTrue(urls.take(3).none(f.opens::containsKey))
            assertTrue(f.attempts.values.all { it.get() == 1 })
        }
    }

    @Test fun `a pooled Tor reader can finish connecting inside the pack visit`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(tor = true, handshakeGate = gate).use { f ->
            val relay = "wss://cold-packs.test"
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, FOLLOW_PACK_KIND, listOf(listOf("d", "garden")) +
                listOf(crypto.sender.pubkey, crypto.recipient.pubkey, crypto.attacker.pubkey).map { listOf("p", it) }, "")
            f.remote[relay] = listOf(event)
            f.pool.connect(listOf(relay))
            f.until { f.attempts.containsKey(relay) }
            val read = async { f.pool.fetchFollowPackEvents(listOf(relay)).last() }
            delay(TOR_EPHEMERAL_HANDSHAKE_MS + 150L)
            gate.countDown()
            val result = read.await()
            assertEquals(SuggestionStatus.Ready, result.status)
            assertEquals(event.id, result.packs.single().eventId)
            assertNull(f.store.getNostrEvent(event.id))
            assertEquals(1, f.opens.getValue(relay).get())
        }
    }

    @Test fun `empty pack coverage requires every attempted relay to finish`() = runBlocking {
        Fixture(tor = true).use { f ->
            val urls = (1..5).map { "wss://group-$it.test" }
            f.closed.add(urls.first())
            val refused = f.pool.fetchFollowPackEvents(urls).last()
            assertTrue(refused.packs.isEmpty())
            assertEquals(SuggestionStatus.Unavailable, refused.status)
            assertEquals(urls.toSet(), f.requests.map { it.first }.toSet())
            val empty = listOf("wss://completed-empty.test")
            assertEquals(SuggestionStatus.Ready, f.pool.fetchFollowPackEvents(empty).last().status)
            assertEquals(SuggestionStatus.Unavailable, f.pool.fetchFollowPackEvents(emptyList()).last().status)
        }
    }

    private fun connection(f: Fixture, url: String): RelayConnection =
        (field(field(f.pool, "connectionRegistry"), "pooled") as Map<*, *>)[url] as RelayConnection

    /** Observe the existing owner job; no clock changes or production test hook. */
    private suspend fun profilePass(f: Fixture, request: suspend () -> Unit): Job? {
        val owner = (field(f.pool, "scope") as CoroutineScope).coroutineContext[Job]!!
        val before = owner.children.toSet()
        request()
        return owner.children.firstOrNull { it !in before }
    }

    @Test fun `repeated score batches during a Tor cooldown also bound healthy indexer requests`() = runBlocking {
        Fixture(tor = true).use { f ->
            val hint = "wss://unreachable.test"
            val indexer = "wss://indexer.test"
            val keys = ZapCryptoTestFixture()
            val signer = keys.sender.pubkey
            f.store.setActiveWotProvider(signer, hint)
            f.pool.onBlockedRelaysChanged(WOT_REGISTRY_LOOKUP_RELAYS.toSet())
            f.preferences.setIndexerUrls(listOf(indexer))
            f.until { f.preferences.indexerRelayUrlsSnapshot() == listOf(indexer) }
            f.pool.connect(listOf(indexer))
            f.until { indexer in f.pool.connectedRelayUrls() }
            seedTorTimeouts(f, hint, INTEGRAL_ESCALATION_THRESHOLD)
            assertTrue(f.capabilities.shouldSkip(hint))
            suspend fun fetch(refresh: WotRefresh = WotRefresh.Automatic) =
                f.pool.fetchWotAssertions(signer, hint, listOf(keys.recipient.pubkey), refresh = refresh)
            repeat(8) { assertFalse(fetch()) }
            assertEquals(2, f.requests.count { it.first == indexer })
            assertFalse(fetch(WotRefresh.Manual))
            assertEquals(3, f.requests.count { it.first == indexer })
            assertTrue(f.requests.none { "#d" in it.second[2].jsonObject })
            assertFalse(f.attempts.containsKey(hint))
        }
    }

    @Test fun `score discovery before Tor is ready cannot suppress the first online lookup`() = runBlocking {
        Fixture(tor = true).use { f ->
            val relay = "wss://score-provider.test"
            val crypto = ZapCryptoTestFixture()
            val provider = crypto.sender.pubkey
            val subject = crypto.recipient.pubkey
            f.store.setActiveWotProvider(provider, relay)
            f.remote[relay] = listOf(crypto.signedEvent(crypto.sender, 30382,
                listOf(listOf("d", subject), listOf("rank", "85")), ""))
            f.pool.suspendSocketsForBackground()
            assertFalse(f.pool.fetchWotAssertions(provider, relay, listOf(subject)))
            assertTrue(f.requests.isEmpty())
            f.pool.resumeSocketsForForeground()
            assertTrue(f.pool.fetchWotAssertions(provider, relay, listOf(subject)))
            assertTrue(f.requests.any { (url, frame) -> url == relay && "#d" in frame[2].jsonObject })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a score page that expires in the queue cannot evict a working relay`() = runBlocking {
        Fixture().use { f ->
            val relay = "wss://scores.test"
            f.pool.onBlockedRelaysChanged(WOT_REGISTRY_LOOKUP_RELAYS.toSet())
            val keys = ZapCryptoTestFixture()
            val signer = keys.sender.pubkey
            val subject = keys.recipient.pubkey
            f.store.setActiveWotProvider(signer, relay)
            f.remote[relay] = listOf(keys.signedEvent(keys.sender, 30382,
                listOf(listOf("d", subject), listOf("rank", "65")), ""))
            suspend fun fetch() = f.pool.fetchWotAssertions(signer, relay, listOf(subject))
            f.pool.connect(listOf(relay))
            f.until { relay in f.pool.connectedRelayUrls() }
            assertTrue(fetch())
            val before = f.requests.size
            freezeRefill(f, relay)
            tokens(f, relay).set(0)
            val dispatcher = StandardTestDispatcher()
            val page = async(dispatcher) { fetch() }
            try {
                dispatcher.scheduler.runCurrent()
                assertEquals(1, queued(f, relay).size)
                dispatcher.scheduler.advanceTimeBy(WOT_FETCH_TIMEOUT_MS + 1)
                assertTrue(page.isCompleted)
                assertFalse(page.await())
                assertTrue(queued(f, relay).isEmpty())
                assertEquals(before, f.requests.size)
                tokens(f, relay).set(2)
                assertTrue(fetch())
                assertEquals(before + 1, f.requests.size)
                assertTrue("#d" in f.requests.last().second[2].jsonObject)
            } finally {
                page.cancel()
                dispatcher.scheduler.runCurrent()
            }
        }
    }

    @Test fun `a deliberate open shares four targets between author relays and indexers after an ordinary miss`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val indexers = (1..4).map { "wss://index-$it.test" }
            f.preferences.setIndexerUrls(indexers)
            f.preferences.indexerRelayUrlsFlow().first { it == indexers }
            val crypto = ZapCryptoTestFixture()
            val address = "alice@identity.test"
            val profile = crypto.signedEvent(crypto.sender, 0, emptyList(),
                """{"nip05":"$address","picture":"https://images.test/old.jpg"}""")
            val pubkey = profile.pubkey
            val ordinary = profilePass(f) { f.pool.fetchProfiles(listOf(pubkey), 1) }
            withTimeout(15_000) { requireNotNull(ordinary).join() }
            assertTrue((field(f.pool, "profileFallbackNegCache") as Map<*, *>).containsKey(pubkey))

            val outbox = "wss://author.test"
            val blocked = "wss://blocked.test"
            val readOnly = "wss://read-only.test"
            val hints = listOf(outbox, "wss://hint-1.test", "wss://hint-2.test")
            f.store.insert(profile.toNostrEvent(outbox))
            val tags = listOf(listOf("r", readOnly, "read"), listOf("r", blocked), listOf("r", outbox, "write"))
            f.store.insert(crypto.signedEvent(crypto.sender, 10002, tags, "").toNostrEvent(outbox))
            val key = requireNotNull(nip05VerificationCacheKey(pubkey, address))
            assertTrue(f.store.storeNip05Verification(Nip05VerificationCacheEntry(
                key, Nip05VerificationStatus.VERIFIED, System.currentTimeMillis(), pubkey, relayHints = hints,
            )))
            f.pool.onBlockedRelaysChanged(setOf(blocked))
            f.pool.activeSingleRelayFeedUrl = outbox
            f.requests.clear()
            assertNull(profilePass(f) { f.pool.fetchProfiles(listOf(pubkey), 1) })
            val expected = (hints + indexers.first()).toSet()
            repeat(2) { visit ->
                // Cover a cold open and a revisit on warm sockets. Immediate ephemeral
                // reconnects have their own transport cooldown, which this path respects.
                if (visit == 1) f.pool.connectAndAwait(expected.toList(), 5_000)
                assertEquals("visit $visit", expected, withTimeout(10_000) { f.pool.fetchOpenedProfile(pubkey) })
                f.until { f.requests.size >= expected.size * (visit + 1) }
                assertEquals(expected.associateWith { visit + 1 }, f.requests.groupingBy { it.first }.eachCount())
            }
        }
    }

    @Test fun `a dead picture traverses the usual relay phases only for an admitted feed author`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val locality = "wss://card.test"
            val indexer = "wss://index.test"
            val outbox = "wss://author.test"
            val old = "https://images.test/deleted.jpg"
            val fresh = "https://images.test/replacement.jpg"
            f.preferences.setIndexerUrls(listOf(indexer))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(indexer) }
            val crypto = ZapCryptoTestFixture()
            val author = crypto.sender.pubkey
            val stale = crypto.signedEvent(crypto.sender, 0, emptyList(), """{"picture":"$old"}""", createdAt = 100)
            val replacement = crypto.signedEvent(crypto.sender, 0, emptyList(), """{"picture":"$fresh"}""", createdAt = 101)
            f.store.insert(stale.toNostrEvent(locality))
            val routes = crypto.signedEvent(crypto.sender, 10002, listOf(listOf("r", outbox, "write")), "")
            f.store.insert(routes.toNostrEvent(outbox))
            f.remote[locality] = listOf(stale)
            f.remote[indexer] = listOf(stale)
            f.remote[outbox] = listOf(replacement)
            f.processor.start()
            val failures = FeedAvatarFailures()
            val resolver = ProfileResolver(f.store, Lazy { f.pool }, failures)
            val hints = mapOf(author to listOf(locality))
            try {
                failures.session.recordGone(author, old)
                resolver.requestMissing(listOf(author), hints, fromFeed = false)
                assertTrue("A non-feed lookup of a fresh populated profile stays idle",
                    (field(resolver, "queued") as Set<*>).isEmpty())
                resolver.requestMissing(listOf(author), hints, fromFeed = true)
                f.until { f.store.getUserEntity(author)?.picture == fresh }
                assertEquals(listOf(locality, indexer, outbox), f.requests.map { it.first })
                assertNull(failures.session.eligiblePicture(author))
                failures.session.recordGone(author, fresh)
                resolver.requestMissing(listOf(author), hints, fromFeed = true)
                assertTrue((field(resolver, "queued") as Set<*>).isEmpty())
            } finally {
                resolver.clear()
                (field(resolver, "scope") as CoroutineScope).cancel()
            }
        }
    }

    private suspend fun skippedProfileRetry(suspended: Boolean) {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 0, emptyList(),
                """{"name":"fixture","picture":"https://images.test/avatar.png"}""")
            f.remote[url] = listOf(event)
            f.processor.start()
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val users = com.unsilence.app.data.repository.UserRepository(f.store, resolver)
            try {
                if (suspended) f.pool.suspendSocketsForBackground()
                else f.pool.onBlockedRelaysChanged(setOf(url))
                val pass = profilePass(f) { users.fetchProfilesWithFanout(listOf(event.pubkey), 1) }
                assertNotNull(pass)
                assertNull("In-flight duplicate must remain suppressed",
                    profilePass(f) { users.fetchProfilesWithFanout(listOf(event.pubkey), 1) })
                withTimeout(10_000) { pass!!.join() }
                assertTrue(f.requests.isEmpty())
                if (suspended) f.pool.resumeSocketsForForeground()
                else f.pool.onBlockedRelaysChanged(emptySet())
                users.fetchProfilesWithFanout(listOf(event.pubkey), 1)
                val resolved = withTimeoutOrNull(5_000) {
                    f.until { f.store.getUserEntity(event.pubkey)?.picture == "https://images.test/avatar.png" }
                    true
                }
                assertEquals("A pass selecting no target must allow the next ordinary demand", true, resolved)
                assertEquals(1, f.requests.size)
                assertEquals(listOf(event.pubkey), f.requests.single().second[2].jsonObject
                    .getValue("authors").jsonArray.map { it.jsonPrimitive.content })
            } finally { (field(resolver, "scope") as CoroutineScope).cancel() }
        }
    }

    @Test fun `suspended profile pass can resolve on next foreground demand`() = runBlocking {
        skippedProfileRetry(suspended = true)
    }

    @Test fun `fully blocked profile pass can resolve after unblock`() = runBlocking {
        skippedProfileRetry(suspended = false)
    }

    @Test fun `hint retry releases only the group with no selected targets`() = runBlocking {
        Fixture().use { f ->
            val blocked = "wss://blocked-profile.test"
            val selected = "wss://selected-profile.test"
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            f.pool.onBlockedRelaysChanged(setOf(blocked))
            val pass = profilePass(f) { f.pool.fetchProfilesFromHints(mapOf(a to listOf(blocked))) }
            withTimeout(5_000) { pass?.join() }
            f.pool.fetchProfilesFromHints(mapOf(b to listOf(selected)))
            f.until { f.requests.size == 1 }
            f.pool.onBlockedRelaysChanged(emptySet())
            f.pool.fetchProfilesFromHints(mapOf(a to listOf(blocked), b to listOf(selected)))
            val retried = withTimeoutOrNull(5_000) { f.until { f.requests.size == 2 }; true }
            assertEquals("Only the skipped hint group must retry", true, retried)
            assertEquals(listOf(selected, blocked), f.requests.map { it.first })
        }
    }

    @Test fun `selected profile passes preserve suppression for picture avatarless CLOSED and timeout`() = runBlocking {
        for (mode in listOf("picture", "avatarless", "CLOSED", "timeout")) {
            Fixture(bridgeLoopback = true).use { f ->
                val url = BRIDGE_FALLBACK_RELAY_URLS.single()
                f.preferences.setIndexerUrls(listOf(url))
                f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
                val crypto = ZapCryptoTestFixture()
                val content = if (mode == "picture")
                    """{"name":"fixture","picture":"https://images.test/avatar.png"}"""
                    else """{"name":"fixture"}"""
                val event = crypto.signedEvent(crypto.sender, 0, emptyList(), content)
                if (mode == "picture" || mode == "avatarless") f.remote[url] = listOf(event)
                if (mode == "CLOSED") f.closed += url
                if (mode == "timeout") f.held += url
                f.processor.start()
                f.pool.connectAndAwait(listOf(url), 5_000)
                val resolver = ProfileResolver(f.store, Lazy { f.pool })
                val users = com.unsilence.app.data.repository.UserRepository(f.store, resolver)
                try {
                    val pass = profilePass(f) { users.fetchProfilesWithFanout(listOf(event.pubkey), 1) }
                    assertNotNull(pass)
                    withTimeout(12_000) { pass!!.join() }
                    assertEquals(mode, 1, f.requests.size)
                    if (mode == "picture" || mode == "avatarless") {
                        assertEquals("fixture", users.getUser(event.pubkey)?.name)
                        assertEquals(if (mode == "picture") "https://images.test/avatar.png" else null,
                            users.getUser(event.pubkey)?.picture)
                    }
                    assertNull(mode, profilePass(f) { users.fetchProfilesWithFanout(listOf(event.pubkey), 1) })
                    assertEquals(mode, 1, f.requests.size)
                    assertTrue((field(f.pool, "profileFetchAttempted") as Map<*, *>).containsKey(event.pubkey))
                    assertEquals(mode, mode != "picture",
                        (field(f.pool, "profileFallbackNegCache") as Map<*, *>).containsKey(event.pubkey))
                } finally { (field(resolver, "scope") as CoroutineScope).cancel() }
            }
        }
    }

    @Test fun `empty profile pass cannot clear a newer attempt stamp`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            f.pool.suspendSocketsForBackground()
            val author = "a".repeat(64)
            val pass = profilePass(f) { f.pool.fetchProfiles(listOf(author), 1) }
            @Suppress("UNCHECKED_CAST")
            val stamps = field(f.pool, "profileFetchAttempted") as ConcurrentHashMap<String, Long>
            val newer = stamps.getValue(author) + 1
            stamps[author] = newer // Another pass owns this newer stamp.
            withTimeout(10_000) { pass?.join() }
            assertEquals(newer, stamps[author])
            assertFalse("Empty selection must not write a negative-cache stamp",
                (field(f.pool, "profileFallbackNegCache") as Map<*, *>).containsKey(author))
        }
    }

    @Test fun `overlapping hint groups keep selected authors and release invalid hints`() = runBlocking {
        Fixture().use { f ->
            val blocked = "wss://blocked-overlap.test"
            val selected = "wss://selected-overlap.test"
            val author = "a".repeat(64)
            val invalid = "b".repeat(64)
            f.pool.onBlockedRelaysChanged(setOf(blocked))
            val pass = profilePass(f) { f.pool.fetchProfilesFromHints(mapOf(
                author to listOf(blocked, selected), invalid to listOf("not a relay"))) }
            withTimeout(10_000) { pass?.join() }
            f.until { f.requests.size == 1 }
            val stamps = field(f.pool, "hintedProfileFetchAttempted") as Map<*, *>
            assertTrue(stamps.containsKey(author))
            assertFalse("No normalized target is not a profile attempt", stamps.containsKey(invalid))
            f.pool.onBlockedRelaysChanged(emptySet())
            f.pool.fetchProfilesFromHints(mapOf(author to listOf(blocked, selected), invalid to listOf(blocked)))
            f.until { f.requests.size == 2 }
            assertEquals(listOf(invalid), f.requests.last().second[2].jsonObject.getValue("authors")
                .jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test fun `empty row relay response has no profile waiting to drain`() = runBlocking {
        profileHintWait()
    }

    @Test fun `silent row relay gets its full timeout without an extra empty profile wait`() = runBlocking {
        profileHintWait(silent = true)
    }

    @Test fun `queued row relay timeout leaves no profile to drain or send later`() = runBlocking {
        profileHintWait(queuedOnly = true)
    }

    private suspend fun profileHintWait(silent: Boolean = false, queuedOnly: Boolean = false) {
        Fixture().use { f ->
            val relay = "wss://row.test"
            val indexer = "wss://index.test"
            f.preferences.setIndexerUrls(listOf(indexer))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(indexer) }
            val crypto = ZapCryptoTestFixture()
            val author = crypto.sender.pubkey
            f.remote[indexer] = listOf(crypto.signedEvent(crypto.sender, 0, emptyList(),
                """{"picture":"https://images.test/author.jpg"}"""))
            f.processor.start()
            if (queuedOnly) exhaust(f, relay) else prepare(f, relay)
            if (!silent) f.held.remove(relay)
            prepare(f, indexer)
            f.held.remove(indexer)
            val start = System.nanoTime()
            f.pool.fetchProfiles(listOf(author), 1, mapOf(author to listOf(relay)))
            if (queuedOnly) f.until { queued(f, relay).isNotEmpty() }
            f.until { f.requests.any { it.first == indexer } }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            f.until { f.store.getUserEntity(author)?.picture != null }
            if (queuedOnly) {
                assertTrue(queued(f, relay).isEmpty())
                tokens(f, relay).set(1)
                drain(f, relay)
                assertEquals(1, tokens(f, relay).get())
            }
            assertEquals(if (queuedOnly) 0 else 1, f.requests.count {
                it.second[1].jsonPrimitive.content.startsWith("hint-profiles-")
            })
            assertEquals(1, f.requests.count { it.first == indexer })
            val budgetMs = if (queuedOnly || silent) 5_000L else 0L
            assertTrue("Unexpected indexer start at $elapsedMs ms", elapsedMs in budgetMs..(budgetMs + 1_800L))
        }
    }

    @Test fun `row relay EOSE cannot advance past a verified undrained profile`() = runBlocking {
        Fixture().use { f ->
            val relay = "wss://row.test"
            val indexer = "wss://index.test"
            f.preferences.setIndexerUrls(listOf(indexer))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(indexer) }
            val crypto = ZapCryptoTestFixture()
            val author = crypto.sender.pubkey
            f.remote[relay] = listOf(crypto.signedEvent(crypto.sender, 0, emptyList(),
                """{"picture":"https://images.test/author.jpg"}"""))
            f.pool.connectAndAwait(listOf(relay, indexer), 5_000)
            val pass = profilePass(f) { f.pool.fetchProfiles(listOf(author), 1, mapOf(author to listOf(relay))) }
            f.until { f.closes.any { it.first == relay } }
            delay(150)
            assertNull(f.store.getUserEntity(author))
            assertEquals(listOf(relay), f.requests.map { it.first })
            assertEquals(1, f.processor.drainForTest())
            withTimeout(1_500) { requireNotNull(pass).join() }
            assertNotNull(f.store.getUserEntity(author)?.picture)
            assertEquals(listOf(relay), f.requests.map { it.first })
        }
    }

    @Test fun `one verified relay list keeps the guard across empty row relays`() = runBlocking {
        Fixture().use { f ->
            val relay = "wss://row.test"
            val empty = "wss://empty.test"
            val indexer = "wss://index.test"
            val crypto = ZapCryptoTestFixture()
            val author = crypto.sender.pubkey
            f.preferences.setIndexerUrls(listOf(indexer))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(indexer) }
            f.remote[relay] = listOf(crypto.signedEvent(crypto.sender, 10002,
                listOf(listOf("r", "wss://writer.test", "write")), ""))
            f.pool.connectAndAwait(listOf(relay, empty, indexer), 5_000)
            val pass = profilePass(f) {
                f.pool.fetchProfiles(listOf(author), 1, mapOf(author to listOf(relay, empty)))
            }
            f.until { f.closes.map { it.first }.containsAll(listOf(relay, empty)) }
            delay(150)
            assertFalse(f.requests.any { it.first == indexer })
            assertEquals(1, f.processor.drainForTest())
            assertEquals(listOf("wss://writer.test"), f.store.writeRelaysFor(author).toList())
            requireNotNull(pass).cancelAndJoin()
        }
    }

    @Test fun `cancelling a pending row relay lookup removes its evidence tap`() = runBlocking {
        Fixture().use { f ->
            val relay = "wss://held.test"
            prepare(f, relay)
            val taps = field(f.processor, "taps") as Collection<*>
            val baseline = taps.size
            val author = "a".repeat(64)
            val pass = profilePass(f) { f.pool.fetchProfiles(listOf(author), 1, mapOf(author to listOf(relay))) }
            f.until { f.requests.size == 1 }
            assertTrue(taps.size > baseline)
            requireNotNull(pass).cancelAndJoin()
            assertEquals(baseline, taps.size)
            assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
            assertEquals(1, f.requests.size)
        }
    }

    @Test fun `mixed profile phases release only never selected authors`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val bridge = BRIDGE_FALLBACK_RELAY_URLS.single()
            val selected = "wss://selected-fanout.test"
            val blocked = "wss://blocked-fanout.test"
            f.preferences.setIndexerUrls(listOf(bridge))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(bridge) }
            f.pool.onBlockedRelaysChanged(setOf(bridge, blocked))
            val crypto = ZapCryptoTestFixture()
            val events = listOf(crypto.sender, crypto.recipient).map {
                crypto.signedEvent(it, 0, emptyList(),
                    """{"name":"fixture","picture":"https://images.test/avatar.png"}""")
            }
            val (a, b) = events.map { it.pubkey }
            f.remote[selected] = listOf(events[0])
            f.remote[blocked] = listOf(events[1])
            f.processor.start()
            f.pool.connectAndAwait(listOf(selected), 5_000)
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val users = com.unsilence.app.data.repository.UserRepository(f.store, resolver)
            val hints = mapOf(a to listOf(selected), b to listOf(blocked))
            try {
                val pass = profilePass(f) { users.fetchProfilesWithFanout(listOf(a, b), 1, hints) }
                withTimeout(12_000) { pass!!.join() }
                assertEquals(1, f.requests.size)
                assertNotNull(users.getUser(a))
                assertNull(users.getUser(b))
                val stamps = field(f.pool, "profileFetchAttempted") as Map<*, *>
                assertTrue(stamps.containsKey(a))
                assertFalse(stamps.containsKey(b))
                f.pool.onBlockedRelaysChanged(setOf(bridge))
                users.fetchProfilesWithFanout(listOf(a, b), 1, hints)
                f.until { users.getUser(b) != null }
                assertEquals(listOf(selected, blocked), f.requests.map { it.first })
                assertEquals(listOf(b), f.requests.last().second[2].jsonObject.getValue("authors")
                    .jsonArray.map { it.jsonPrimitive.content })
            } finally { (field(resolver, "scope") as CoroutineScope).cancel() }
        }
    }

    private suspend fun multiRelayCapabilitySuccess(reverse: Boolean) = coroutineScope {
        Fixture().use { f ->
            val urls = listOf("wss://health-a.test", "wss://health-b.test")
            urls.forEach { prepare(f, it) }
            val phase = async { profilePhase(f, urls.first(), listOf("a".repeat(64)), "prof-fb", urls) }
            try {
                f.until { f.requests.size == 2 }
                val id = f.requests.first().second[1].jsonPrimitive.content
                urls.forEach {
                    f.capabilities.learnFromClosed(it, "error: fixture structural rejection")
                    assertEquals(1, f.capabilities.get(it)?.consecutiveCapabilityFailures)
                }
                val order = if (reverse) urls.reversed() else urls
                assertTrue(f.sockets.getValue(order[0]).send("""["EOSE","$id"]"""))
                f.until { (order[0] to id) in f.closes }
                assertEquals(0, f.capabilities.get(order[0])?.consecutiveCapabilityFailures)
                assertEquals(1, f.capabilities.get(order[1])?.consecutiveCapabilityFailures)
                assertFalse("The second relay still owns the phase", phase.isCompleted)
                assertTrue(f.sockets.getValue(order[1]).send("""["EOSE","$id"]"""))
                withTimeout(2_000) { phase.await() }
                f.until { f.closes.size == 2 }
                assertEquals("Every target's genuine EOSE must clear its own capability failures",
                    0, f.capabilities.get(order[1])?.consecutiveCapabilityFailures)
                assertEquals(2, f.requests.size)
                urls.forEach {
                    assertEquals(1, f.closes.count { close -> close == it to id })
                    assertEquals(0, count(f, it).get())
                }
            } finally { phase.cancelAndJoin() }
        }
    }

    @Test fun `finite request credits both relays in forward EOSE order`() = runBlocking {
        multiRelayCapabilitySuccess(reverse = false)
    }

    @Test fun `finite request credits both relays in reverse EOSE order`() = runBlocking {
        multiRelayCapabilitySuccess(reverse = true)
    }

    @Test fun `second relay metadata success preserves existing relay-wide half-open policy`() = runBlocking {
        Fixture().use { f ->
            val urls = listOf("wss://mixed-first.test", "wss://mixed-second.test")
            urls.forEach { prepare(f, it) }
            val mixed = urls[1]
            repeat(MAX_CAPABILITY_STRIKES) { f.capabilities.learnFromClosed(mixed, "error: kind not allowed: 1") }
            assertTrue(f.capabilities.shouldSkip(mixed))
            // Use an expired persisted strike timestamp, without a production clock seam.
            @Suppress("UNCHECKED_CAST")
            val caps = field(f.capabilities, "caps") as ConcurrentHashMap<String, RelayCapabilities>
            caps.computeIfPresent(mixed) { _, value -> value.copy(lastCapabilityStrikeAt = System.currentTimeMillis() - 360_000) }
            assertFalse(f.capabilities.shouldSkip(mixed))
            val phase = async { profilePhase(f, urls.first(), listOf("a".repeat(64)), "prof-fb", urls) }
            try {
                f.until { f.requests.size == 2 }
                val id = f.requests.first().second[1].jsonPrimitive.content
                assertTrue(f.sockets.getValue(urls[0]).send("""["EOSE","$id"]"""))
                f.until { (urls[0] to id) in f.closes }
                assertEquals(MAX_CAPABILITY_STRIKES, f.capabilities.get(mixed)?.consecutiveCapabilityFailures)
                assertTrue(f.sockets.getValue(mixed).send("""["EOSE","$id"]"""))
                withTimeout(2_000) { phase.await() }
                assertEquals("Existing success policy is relay-wide, independent of responder order",
                    0, f.capabilities.get(mixed)?.consecutiveCapabilityFailures)
                assertFalse(f.capabilities.shouldSkip(mixed))
                assertEquals(2, f.requests.size)
            } finally { phase.cancelAndJoin() }
        }
    }

    /** A NOTICE after the test frames proves the socket listener consumed them. */
    private suspend fun throughListener(f: Fixture, url: String, vararg frames: String) {
        val marker = """["NOTICE","barrier-${System.nanoTime()}"]"""
        val consumed = CompletableDeferred<Unit>()
        val tap = RelayMessageTap { message ->
            if (message is RelayTapMessage.Control && message.raw == marker && message.relayUrl == url) {
                consumed.complete(Unit)
            }
        }
        f.processor.registerTap(tap)
        try {
            frames.forEach { assertTrue(f.sockets.getValue(url).send(it)) }
            assertTrue(f.sockets.getValue(url).send(marker))
            withTimeout(2_000) { consumed.await() }
        } finally { f.processor.unregisterTap(tap) }
    }

    @Test fun `late duplicate cancelled timed-out and queued EOSE cannot clear capability failures`() = runBlocking {
        for (ending in listOf("EOSE", "cancel", "timeout", "queued")) {
            Fixture().use { f ->
                val url = "wss://late-health.test"
                if (ending == "queued") exhaust(f, url) else prepare(f, url)
                val baseline = f.requests.size
                val id = "hint-profiles-health-$ending"
                val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url),
                    """["REQ","$id",{"kinds":[0]}]""", if (ending == "timeout") 250 else 10_000) }
                try {
                    if (ending == "queued") f.until { queued(f, url).size == 1 }
                    else f.until { f.requests.size == baseline + 1 }
                    when (ending) {
                        "EOSE" -> { throughListener(f, url, """["EOSE","$id"]"""); lookup.await() }
                        "cancel" -> lookup.cancelAndJoin()
                        "timeout" -> assertEquals(OneShotOutcome.TIMEOUT, withTimeout(2_000) { lookup.await() }[url])
                    }
                    f.capabilities.learnFromClosed(url, "error: fixture rejection after termination")
                    throughListener(f, url, """["EOSE","$id"]""")
                    assertEquals(ending, 1, f.capabilities.get(url)?.consecutiveCapabilityFailures)
                    assertEquals(baseline + if (ending == "queued") 0 else 1, f.requests.size)
                } finally { lookup.cancelAndJoin() }
            }
        }
    }

    @Test fun `same-id EOSE on an unrelated socket cannot clear capability failures`() = runBlocking {
        Fixture().use { f ->
            val owner = "wss://health-owner.test"
            val unrelated = "wss://health-unrelated.test"
            listOf(owner, unrelated).forEach { prepare(f, it) }
            val id = "hint-profiles-health-owner"
            send(f, owner, id)
            f.until { f.requests.size == 1 }
            f.capabilities.learnFromClosed(unrelated, "error: fixture rejection")
            throughListener(f, unrelated, """["EOSE","$id"]""")
            assertEquals(1, f.capabilities.get(unrelated)?.consecutiveCapabilityFailures)
            assertEquals(1, count(f, owner).get())
            assertTrue(f.closes.isEmpty())
        }
    }

    @Test fun `late admitted EOSE from replaced socket cannot clear current relay failures`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://health-replaced.test"
            prepare(f, url)
            val id = "hint-profiles-health-replaced"
            send(f, url, id)
            f.until { f.requests.size == 1 }
            val old = connection(f, url)
            old.close()
            prepare(f, url)
            f.until { connection(f, url) !== old }
            send(f, url, id)
            f.until { f.requests.size == 2 }
            f.capabilities.learnFromClosed(url, "error: fixture rejection on current socket")
            // Model replacement between EventProcessor admission and this handler.
            RelayPool::class.java.getDeclaredMethod("handleEose", RelayConnection::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(f.pool, old, """["EOSE","$id"]""")
            assertEquals("Old socket must not clear current health", 1,
                f.capabilities.get(url)?.consecutiveCapabilityFailures)
            assertEquals(1, count(f, url).get())
            assertSame(connection(f, url), (field(f.pool, "relayOneShotOwners") as Map<*, *>)[RelayOneShotOwnerKey(id, url)])
            throughListener(f, url, """["EOSE","$id"]""")
            assertEquals(0, f.capabilities.get(url)?.consecutiveCapabilityFailures)
            assertEquals(0, count(f, url).get())
        }
    }

    @Test fun `finite EOSE preserves transport strikes and permanent restriction`() = runBlocking {
        for (restricted in listOf(false, true)) {
            Fixture().use { f ->
                val url = "wss://health-domains.test"
                prepare(f, url)
                val id = "hint-profiles-health-domains"
                send(f, url, id)
                f.until { f.requests.size == 1 }
                f.capabilities.recordTransportFailure(url, SkipReason.CONNECT_TIMEOUT)
                f.capabilities.learnFromClosed(url, if (restricted) "restricted: fixture" else "error: fixture")
                val before = f.capabilities.get(url)!!
                throughListener(f, url, """["EOSE","$id"]""")
                val after = f.capabilities.get(url)!!
                assertEquals(before.strikes, after.strikes)
                assertEquals(before.lastStrikeAt, after.lastStrikeAt)
                assertEquals(before.restricted, after.restricted)
                assertEquals(if (restricted) before.consecutiveCapabilityFailures else 0,
                    after.consecutiveCapabilityFailures)
            }
        }
    }

    @Test fun `ephemeral genuine EOSE still clears capability failures`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://health-ephemeral.test"
            f.held += url
            val id = "hint-profiles-health-ephemeral"
            val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url),
                """["REQ","$id",{"kinds":[0]}]""", 5_000) }
            try {
                f.until { f.requests.size == 1 }
                f.capabilities.learnFromClosed(url, "error: fixture rejection")
                assertTrue(f.sockets.getValue(url).send("""["EOSE","$id"]"""))
                assertEquals(OneShotOutcome.EOSE, withTimeout(2_000) { lookup.await() }[url])
                assertEquals(0, f.capabilities.get(url)?.consecutiveCapabilityFailures)
                assertEquals(1, f.requests.size)
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `page success and live EOSE retain their existing health behavior`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://health-page.test"
            prepare(f, url)
            val page = async {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                    RelayPool::class.java.declaredMethods.single { it.name == "paginatedFetch" }
                        .apply { isAccessible = true }.invoke(f.pool, connection(f, url),
                            buildJsonObject { put("kinds", buildJsonArray { add(1) }) },
                            "health-page", 5_000L, 1, { _: Int, _: Int -> }, continuation)
                }
            }
            try {
                f.until { f.requests.size == 1 }
                val id = f.requests.single().second[1].jsonPrimitive.content
                f.capabilities.learnFromClosed(url, "error: fixture structural rejection")
                throughListener(f, url, """["EOSE","$id"]""")
                withTimeout(2_000) { page.await() }
                assertEquals(0, f.capabilities.get(url)?.consecutiveCapabilityFailures)
                assertTrue(f.pool.sendToRelay(url, """["REQ","feed-health-control",{"kinds":[1]}]"""))
                f.until { f.requests.size == 2 }
                f.capabilities.learnFromClosed(url, "error: fixture structural rejection")
                throughListener(f, url, """["EOSE","feed-health-control"]""")
                assertEquals(1, f.capabilities.get(url)?.consecutiveCapabilityFailures)
                assertNotNull(connection(f, url).requests.request("feed-health-control"))
                assertFalse((url to "feed-health-control") in f.closes)
            } finally { page.cancelAndJoin() }
        }
    }

    @Test fun `CLOSED and failed dispatch do not credit capability success`() = runBlocking {
        for (failedSend in listOf(false, true)) {
            Fixture().use { f ->
                val url = "wss://health-unsuccessful.test"
                prepare(f, url)
                val id = "hint-profiles-health-unsuccessful"
                f.capabilities.learnFromClosed(url, "error: fixture structural rejection")
                if (failedSend) {
                    connection(f, url).requests.clear() // Existing socket rejects local sends.
                    send(f, url, id)
                    assertTrue(f.requests.isEmpty())
                    assertEquals(0, count(f, url).get())
                } else {
                    send(f, url, id)
                    f.until { f.requests.size == 1 }
                    throughListener(f, url, """["CLOSED","$id","blocked: fixture"]""")
                    assertEquals(0, count(f, url).get())
                }
                throughListener(f, url, """["EOSE","$id"]""")
                assertEquals(1, f.capabilities.get(url)?.consecutiveCapabilityFailures)
            }
        }
    }

    @Test fun `legacy direct search and hashtag EOSE keep existing success credit`() = runBlocking {
        for (hashtag in listOf(false, true)) {
            Fixture().use { f ->
                val url = "wss://health-search.test"
                prepare(f, url)
                val token = 42L
                try {
                    if (hashtag) f.pool.searchHashtag(listOf(url), "fixture", token)
                    else f.pool.searchNotes(listOf(url), "fixture", token)
                    f.until { f.requests.size == if (hashtag) 1 else 2 }
                    val ids = f.requests.map { it.second[1].jsonPrimitive.content }
                    ids.forEach { id ->
                        assertNull((field(f.pool, "relayOneShotOwners") as Map<*, *>)[RelayOneShotOwnerKey(id, url)])
                        f.capabilities.learnFromClosed(url, if (hashtag) "error: fixture rejection"
                            else "error: search filter is required")
                        throughListener(f, url, """["EOSE","$id"]""")
                        assertEquals(0, f.capabilities.get(url)?.consecutiveCapabilityFailures)
                        assertEquals(!hashtag, f.capabilities.get(url)?.searchOnly)
                    }
                    assertEquals(if (hashtag) 1 else 2, f.requests.size)
                } finally { f.pool.closeSearch(token) }
            }
        }
    }

    @Test fun `stalled upgrades recover all pooled entry paths and replay a buffered live request once`() = runBlocking {
        Fixture(stallFirstUpgrade = true).use { f ->
            val urls = listOf("connect", "await", "lookup", "reconnect").map { "wss://$it.test" }
            urls.forEach { f.pool.addPurpose(it, ConnectionPurpose.PERSISTENT) }
            f.processor.start()
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "recovered live frame")
            f.remote[urls[0]] = listOf(event)
            f.pool.connect(listOf(urls[0]))
            val awaiting = async { f.pool.connectAndAwait(listOf(urls[1]), 100, false, RelayRequestClass.GENERAL) }
            val lookup = async {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<RelayConnection?> { continuation ->
                    RelayPool::class.java.getDeclaredMethod("getOrCreateConnection", String::class.java,
                        RelayRequestClass::class.java, kotlin.coroutines.Continuation::class.java)
                        .apply { isAccessible = true }
                        .invoke(f.pool, urls[2], RelayRequestClass.GENERAL, continuation)
                }
            }
            reconnect(f, urls[3], 0)
            f.until { f.attempts.size == 4 }
            val original = urls.associateWith { connection(f, it) }
            assertEquals(0, awaiting.await())
            // A second caller shares the same attempt; cancellation must not close it.
            val joined = launch { f.pool.connectAndAwait(listOf(urls[0]), 30_000, false, RelayRequestClass.GENERAL) }
            yield()
            joined.cancelAndJoin()
            assertSame(original.getValue(urls[0]), connection(f, urls[0]))
            assertEquals(RelayState.CONNECTING, connection(f, urls[0]).state.value)
            val delivered = CopyOnWriteArrayList<String>()
            val eose = CompletableDeferred<Unit>()
            val handle = f.subscription.subscribe(listOf(urls[0]), NostrFilter(kinds = listOf(1)),
                onevent = { delivered += it.id }, oneose = { if (it) eose.complete(Unit) })
            try {
                assertNull(lookup.await()) // Its five-second caller wait leaves the shared socket intact.
                val liveId = f.subscription.activeSubIds().single()
                assertNotNull(original.getValue(urls[0]).requests.request(liveId))
                assertTrue(f.requests.isEmpty()) // Accepted locally, never reached the silent server.
                sendDirect(f, urls[1], "hint-batch-stalled")
                assertEquals(1, count(f, urls[1]).get())
                withTimeout(20_000) {
                    f.pool.connectionStates.first { states -> urls.all { states[it] == RelayState.CONNECTED } }
                    eose.await()
                    f.until { delivered.isNotEmpty() }
                }
                urls.forEach { url ->
                    assertNotSame(original.getValue(url), connection(f, url))
                    assertEquals(2, f.attempts.getValue(url).get())
                    assertEquals(1, f.opens.getValue(url).get())
                }
                assertEquals(0, (field(f.pool, "relayOneShotCount") as Map<*, *>)[urls[1]].let { (it as? AtomicInteger)?.get() ?: 0 })
                assertNull(connection(f, urls[1]).requests.request("hint-batch-stalled"))
                assertEquals(listOf(event.id), delivered)
                assertEquals(listOf(liveId), f.requests.map { it.second[1].jsonPrimitive.content })
                // Ordered barrier: duplicate replay would have arrived ahead of this frame.
                assertTrue(f.pool.sendToRelay(urls[0], """["REQ","feed-barrier",{"kinds":[1]}]"""))
                f.until { f.requests.size >= 2 }
                assertEquals(1, f.requests.count { it.second[1].jsonPrimitive.content == liveId })
            } finally { handle.close(); awaiting.cancelAndJoin(); lookup.cancelAndJoin() }
        }
    }

    @Test fun `finite request waiting for a pooled upgrade keeps its shorter owner deadline`() = runBlocking {
        Fixture(stallFirstUpgrade = true).use { f ->
            val url = "wss://finite-upgrade.test"
            f.pool.connect(listOf(url))
            f.until { f.attempts.containsKey(url) }
            val result = withTimeout(3_000) { f.pool.fetchOneShotOutcomes("hint-batch-upgrade", listOf(url),
                """["REQ","hint-batch-upgrade",{"kinds":[1]}]""", 30_000) }
            assertEquals(mapOf(url to OneShotOutcome.TIMEOUT), result)
            assertEquals(RelayState.CONNECTING, connection(f, url).state.value)
            assertTrue(f.requests.isEmpty())
            assertEquals(0, (field(f.pool, "relayOneShotCount") as Map<*, *>)[url].let { (it as? AtomicInteger)?.get() ?: 0 })
        }
    }

    @Test fun `background and account teardown cancel pending upgrades without new attempts`() = runBlocking {
        Fixture(stallFirstUpgrade = true).use { f ->
            val url = "wss://background-upgrade.test"
            f.pool.addPurpose(url, ConnectionPurpose.PERSISTENT)
            f.pool.connect(listOf(url))
            f.until { f.attempts.containsKey(url) }
            val original = connection(f, url)
            f.pool.suspendSocketsForBackground()
            assertFalse(original.isConnected)
            f.pool.disconnectAll()
            f.until { f.client.dispatcher.runningCallsCount() == 0 }
            assertTrue((field(f.pool, "reconnecting") as Map<*, *>).isEmpty())
            assertTrue((field(f.pool, "reconnectAttempts") as Map<*, *>).isEmpty())
            assertTrue((field(f.pool, "pendingReconnect") as Set<*>).isEmpty())
            assertTrue((field(field(f.pool, "connectionRegistry"), "pooled") as Map<*, *>).isEmpty())
            assertTrue(f.requests.isEmpty())
            assertEquals(1, f.attempts.getValue(url).get())
        }
    }

    private fun release(f: Fixture, url: String, id: String) {
        RelayPool::class.java.getDeclaredMethod("handleEose", RelayConnection::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(f.pool, connection(f, url), """["EOSE","$id"]""")
    }

    private suspend fun lookupOutcome(f: Fixture, url: String): OneShotOutcome? {
        val id = "hint-batch-block-check"
        val req = """["REQ","$id",{"kinds":[1],"limit":1}]"""
        return f.pool.fetchOneShotOutcomes(id, listOf(url), req, timeoutMs = 5_000)[url]
    }

    private fun seedTorTimeouts(f: Fixture, url: String, count: Int) {
        val table = requireNotNull(f.torCooldowns)
        repeat(count) {
            table.record(url, ArtiSocketFactory.RouteException(ArtiSocketFactory.RouteException.TIMEOUT), null)
        }
    }

    private fun reconnect(f: Fixture, url: String, attempt: Int) {
        RelayPool::class.java.getDeclaredMethod("reconnectWithBackoff", String::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(f.pool, url, attempt)
    }

    @Test fun `automatic reconnect respects a Tor cooldown that starts during backoff and recovers once`() = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong()
        Fixture(tor = true, torCooldowns = TorRelayCooldowns(clock::get)).use { f ->
            val url = "wss://backoff.test"
            val pending = field(f.pool, "pendingReconnect") as Set<*>
            val tickets = field(f.pool, "reconnecting") as Map<*, *>
            f.pool.addPurpose(url, ConnectionPurpose.PERSISTENT)
            reconnect(f, url, 1)
            assertTrue(url in tickets)
            seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD)
            assertTrue(f.capabilities.shouldSkip(url))
            f.until { url !in tickets }
            assertFalse(f.attempts.containsKey(url))
            assertTrue(url in pending)

            clock.addAndGet(60_000)
            assertFalse(f.capabilities.shouldSkip(url))
            f.pool.reconnectAll()
            f.until { f.opens.containsKey(url) && url !in tickets }
            assertFalse(url in pending)
            assertEquals(1, f.attempts.getValue(url).get())
            assertTrue(connection(f, url).isConnected)
        }
    }

    @Test fun `foreground reconnect defers only the cooling Tor relay and manual retry still works`() = runBlocking {
        Fixture(tor = true).use { f ->
            val url = "wss://cooling.test"
            val other = "wss://healthy.test"
            val urls = listOf(url, other)
            urls.forEach { f.pool.addPurpose(it, ConnectionPurpose.PERSISTENT) }
            f.pool.connect(urls)
            f.until { urls.all { f.opens.containsKey(it) && connection(f, it).isConnected } }
            f.pool.suspendSocketsForBackground()
            seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD)
            f.pool.resumeSocketsForForeground()
            val pending = field(f.pool, "pendingReconnect") as Set<*>
            f.until { f.opens[other]?.get() == 2 && (url in pending || f.attempts[url]?.get() == 2) }
            assertEquals(1, f.attempts.getValue(url).get())
            assertTrue(f.capabilities.shouldSkip(url))
            f.capabilities.clearCooldownForRelay(url)
            f.pool.reconnectAll()
            f.until { f.opens[url]?.get() == 2 && url !in pending }
            assertEquals(2, f.attempts.getValue(other).get())
        }
    }

    @Test fun `automatic reconnect still heals Direct transport strikes`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://direct.test"
            repeat(MAX_CAPABILITY_STRIKES) { f.capabilities.recordTransportFailure(url, SkipReason.CONNECT_TIMEOUT) }
            assertTrue(f.capabilities.shouldSkip(url))
            reconnect(f, url, 0)
            f.until { f.opens.containsKey(url) && !f.capabilities.shouldSkip(url) }
            assertEquals(1, f.attempts.getValue(url).get())
        }
    }

    @Test fun `automatic reconnect cannot reopen a relay blocked during backoff`() = runBlocking {
        Fixture(tor = true).use { f ->
            val url = "wss://blocked.test"
            val tickets = field(f.pool, "reconnecting") as Map<*, *>
            reconnect(f, url, 1)
            assertTrue(url in tickets)
            f.pool.onBlockedRelaysChanged(setOf(url))
            f.until { url !in tickets }
            assertFalse(f.attempts.containsKey(url))
            assertFalse(url in (field(f.pool, "pendingReconnect") as Set<*>))
        }
    }

    @Test fun `owner cancellation and shortened Tor waits do not penalize the destination`() = runBlocking {
        Fixture(tor = true).use { f ->
            val url = "wss://short.test"
            f.silentUpgrades += url
            seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD - 1)
            val read = launch { lookupOutcome(f, url) }
            f.until { f.attempts.containsKey(url) }
            read.cancelAndJoin()
            delay(100) // Allow the ordinary per-URL opening gap to pass.
            val id = "eng-short-window"
            f.pool.sendOneShotBatch(listOf(url), listOf("""["REQ","$id",{"kinds":[7]}]"""), listOf(id), 500)
            assertEquals(2, f.attempts.getValue(url).get())
            assertFalse(f.capabilities.shouldSkip(url))
        }
    }

    @Test fun `a Tor lane must be ready for the entire handshake allowance`() = runBlocking {
        for (initiallyReady in listOf(false, true)) {
            Fixture(tor = true, torReady = initiallyReady).use { f ->
                val url = "wss://handover.test"
                val lane = requireNotNull(f.transport.lane)
                f.silentUpgrades += url
                seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD - 1)
                val read = async { lookupOutcome(f, url) }
                f.until { f.attempts.containsKey(url) }
                delay(150)
                if (initiallyReady) lane.invalidate() else lane.open(NetworkRoute.Tor)
                assertEquals(OneShotOutcome.TIMEOUT, read.await())
                assertFalse(f.capabilities.shouldSkip(url))
            }
        }
    }

    @Test fun `a matching reply on a live Tor socket clears a newer cooldown`() = runBlocking {
        Fixture(tor = true).use { f ->
            val url = "wss://recovering.test"
            f.held += url
            val read = async { lookupOutcome(f, url) }
            f.until { f.requests.size == 1 }
            seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD)
            val peer = f.sockets.getValue(url)
            assertTrue(f.capabilities.shouldSkip(url))
            val id = f.requests.single().second[1].jsonPrimitive.content
            assertTrue(peer.send("""["EOSE","$id"]"""))
            assertEquals(OneShotOutcome.EOSE, read.await())
            assertFalse(f.capabilities.shouldSkip(url))
        }
    }

    @Test fun `five full Tor upgrade timeouts pause only the silent relay`() = runBlocking {
        Fixture(tor = true).use { f ->
            val silent = "wss://silent.test"
            val healthy = "wss://healthy.test"
            f.silentUpgrades += silent
            repeat(INTEGRAL_ESCALATION_THRESHOLD) {
                assertFalse(f.capabilities.shouldSkip(silent))
                assertEquals(OneShotOutcome.TIMEOUT, lookupOutcome(f, silent))
            }
            assertTrue(f.capabilities.shouldSkip(silent))
            assertEquals(OneShotOutcome.SKIPPED, lookupOutcome(f, silent))
            assertEquals(INTEGRAL_ESCALATION_THRESHOLD, f.attempts.getValue(silent).get())
            assertEquals(OneShotOutcome.EOSE, lookupOutcome(f, healthy))
            assertEquals(0, f.capabilities.strikesFor(silent))
        }
    }

    @Test fun `queued lookup respects a Tor cooldown that began while waiting`() = runBlocking {
        Fixture(tor = true).use { f ->
            val url = "wss://queued.test"
            val permits = field(f.pool, "ephemeralSemaphore") as Semaphore
            repeat(MAX_EPHEMERAL_CONNECTIONS) { permits.acquire() }
            val lookup = async { lookupOutcome(f, url) }
            try {
                f.until { url in (field(f.pool, "ephemeralLastOpenNanos") as Map<*, *>) }
                seedTorTimeouts(f, url, INTEGRAL_ESCALATION_THRESHOLD)
            } finally { repeat(MAX_EPHEMERAL_CONNECTIONS) { permits.release() } }
            assertEquals(OneShotOutcome.SKIPPED, lookup.await())
            assertFalse(f.attempts.containsKey(url))
        }
    }

    @Test fun `slow Tor ephemeral upgrades complete each read once and admit the next queued lookup`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(handshakeGate = gate, tor = true).use { f ->
            val urls = (0..MAX_EPHEMERAL_CONNECTIONS).map { "wss://slow-$it.test" }
            val id = "eng-slow-upgrades"
            val lookup = async { f.pool.fetchOneShotOutcomes(id, urls, """["REQ","$id",{"kinds":[7]}]""", 6_000) }
            try {
                f.until { f.attempts.size == MAX_EPHEMERAL_CONNECTIONS }
                delay(2_400)
            } finally { gate.countDown() }

            assertEquals(urls.associateWith { OneShotOutcome.EOSE }, lookup.await())
            assertEquals(urls.associateWith { 1 }, f.requests.groupingBy { it.first }.eachCount())
            assertEquals(urls.associateWith { 1 }, f.attempts.mapValues { it.value.get() })
            assertEquals(MAX_EPHEMERAL_CONNECTIONS, (field(f.pool, "ephemeralSemaphore") as Semaphore).availablePermits)
        }
    }

    @Test fun `Tor ephemeral keeps the original response window after an ordinary upgrade`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(handshakeGate = gate, tor = true).use { f ->
            val url = "wss://slow-reply.test"
            val id = "eng-delayed-end"
            f.held += url
            val lookup = async {
                f.pool.sendOneShotBatch(listOf(url), listOf("""["REQ","$id",{"kinds":[7]}]"""), listOf(id), 2_000)
            }
            try {
                f.until { f.attempts.containsKey(url) }
                delay(1_500)
                gate.countDown()
                f.until { f.requests.size == 1 }
                delay(1_000)
                assertTrue(f.sockets.getValue(url).send("""["EOSE","$id"]"""))
                lookup.await()
                f.until { f.closes.contains(url to id) }
            } finally { gate.countDown(); lookup.cancelAndJoin() }
        }
    }

    @Test fun `Tor ephemeral upgrade cannot extend the total raw lookup deadline`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(handshakeGate = gate, tor = true).use { f ->
            val url = "wss://silent-reply.test"
            val id = "eng-no-end"
            f.held += url
            val lookup = async {
                f.pool.sendOneShotBatch(listOf(url), listOf("""["REQ","$id",{"kinds":[7]}]"""), listOf(id), 2_000)
            }
            try {
                f.until { f.attempts.containsKey(url) }
                delay(2_900)
                gate.countDown()
                f.until { f.requests.size == 1 }
                // The old outer limit was two seconds for the upgrade plus two for replies.
                withTimeout(1_650) { lookup.await() }
                assertEquals(1, f.attempts.getValue(url).get())
                assertEquals(MAX_EPHEMERAL_CONNECTIONS, (field(f.pool, "ephemeralSemaphore") as Semaphore).availablePermits)
            } finally { gate.countDown(); lookup.cancelAndJoin() }
        }
    }

    @Test fun `Direct ephemeral handshake retains its short cutoff`() = runBlocking {
        val gate = CountDownLatch(1)
        Fixture(handshakeGate = gate).use { f ->
            val url = "wss://slow-direct.test"
            try {
                assertEquals(OneShotOutcome.TIMEOUT, withTimeout(3_500) { lookupOutcome(f, url) })
                assertTrue(f.requests.isEmpty())
            } finally { gate.countDown() }
        }
    }

    @Test fun `relay guard skips an ephemeral lookup blocked while waiting for capacity`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://queued.test"
            val permits = field(f.pool, "ephemeralSemaphore") as Semaphore
            val capacity = permits.availablePermits
            repeat(capacity) { permits.acquire() }
            val lookup = async { lookupOutcome(f, url) }
            try {
                val opening = field(f.pool, "ephemeralLastOpenNanos") as Map<*, *>
                f.until { url in opening }
                f.pool.onBlockedRelaysChanged(setOf(url))
            } finally {
                repeat(capacity) { permits.release() }
            }

            assertEquals(OneShotOutcome.SKIPPED, lookup.await())
            assertFalse(f.attempts.containsKey(url))
            assertTrue(f.requests.isEmpty())
            assertEquals(capacity, permits.availablePermits)
        }
    }

    @Test fun `relay guard skips an ephemeral lookup blocked during its handshake`() = runBlocking {
        val handshake = CountDownLatch(1)
        Fixture(handshakeGate = handshake).use { f ->
            val url = "wss://connecting.test"
            val permits = field(f.pool, "ephemeralSemaphore") as Semaphore
            val capacity = permits.availablePermits
            val lookup = async { lookupOutcome(f, url) }
            try {
                f.until { f.attempts[url]?.get() == 1 }
                f.pool.onBlockedRelaysChanged(setOf(url))
            } finally {
                handshake.countDown()
            }

            assertEquals(OneShotOutcome.SKIPPED, lookup.await())
            f.until { f.opens[url]?.get() == 1 && f.active.get() == 0 }
            assertTrue(f.requests.isEmpty())
            assertEquals(capacity, permits.availablePermits)
        }
    }

    @Test fun `relay guard preserves unblocked ephemeral lookup completion`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://allowed.test"
            assertEquals(OneShotOutcome.EOSE, lookupOutcome(f, url))
            assertEquals(listOf(url), f.requests.map { it.first })
        }
    }

    @Test fun `relay guard leaves a blocked pooled handshake unable to send`() = runBlocking {
        val handshake = CountDownLatch(1)
        Fixture(handshakeGate = handshake).use { f ->
            val url = "wss://pooled.test"
            f.pool.connect(listOf(url))
            f.until { f.attempts[url]?.get() == 1 }
            val lookup = async(start = CoroutineStart.UNDISPATCHED) { send(f, url, "hint-batch-pooled-block") }
            try {
                assertFalse(lookup.isCompleted)
                f.pool.onBlockedRelaysChanged(setOf(url))
            } finally {
                handshake.countDown()
            }
            lookup.await()
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun `relay guard counts only registered targets toward lookup completion`() {
        Fixture().use { f ->
            val record = RelayPool::class.java.getDeclaredMethod(
                "recordOneShotRelayCoverage", String::class.java, String::class.java, OneShotOutcome::class.java,
            ).apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val targets = field(f.pool, "oneShotSubTargets") as MutableMap<String, Set<String>>
            val first = "wss://first.test"
            val second = "wss://second.test"
            for (outcome in listOf(OneShotOutcome.EOSE, OneShotOutcome.CLOSED)) {
                val id = "coverage-$outcome"
                val done = CompletableDeferred<Unit>()
                f.pool.oneShotEoseCallbacks[id] = done
                targets[id] = setOf(first, second)
                record.invoke(f.pool, id, first, outcome)
                record.invoke(f.pool, id, first, outcome)
                record.invoke(f.pool, id, "wss://unrelated.test", outcome)
                assertFalse(done.isCompleted)
                record.invoke(f.pool, id, second, outcome)
                assertTrue(done.isCompleted)
            }
            val legacy = CompletableDeferred<Unit>()
            f.pool.oneShotEoseCallbacks["legacy"] = legacy
            record.invoke(f.pool, "legacy", first, OneShotOutcome.EOSE)
            assertTrue(legacy.isCompleted)
        }
    }

    private fun limiter(f: Fixture, url: String): Any = (field(f.pool, "rateLimiters") as Map<*, *>)[url]!!
    private fun freezeRefill(f: Fixture, url: String) {
        (field(limiter(f, url), "lastRefill") as java.util.concurrent.atomic.AtomicLong)
            .set((System.nanoTime() / 1_000_000) + 60_000)
    }
    private suspend fun send(f: Fixture, url: String, id: String) {
        f.pool.sendOneShotBatch(listOf(url), listOf("""["REQ","$id",{"kinds":[1],"limit":1}]"""), listOf(id))
    }
    private suspend fun prepare(f: Fixture, url: String) {
        f.held += url
        f.pool.connect(listOf(url))
        withTimeout(5_000) { f.pool.connectionStates.first { it[url] == RelayState.CONNECTED } }
    }

    private suspend fun profilePhase(
        f: Fixture, url: String, authors: List<String>,
        prefix: String = "hint-profiles", urls: List<String> = listOf(url),
    ) {
        f.pool.fetchProfilePhase(authors, urls, prefix, includeActiveFeedRelay = true)
    }

    /** Completed request IDs must not accumulate in pool-owned maps or active-ID sets. */
    private fun retainedRequestContainers(f: Fixture, ids: Set<String>): List<String> =
        RelayPool::class.java.declaredFields.mapNotNull { member ->
            member.isAccessible = true
            val keys = when (val value = member.get(f.pool)) {
                is Map<*, *> -> value.keys
                is Set<*> -> value
                else -> return@mapNotNull null
            }
            member.name.takeIf {
                keys.any { key ->
                    key in ids || (key is RelayOneShotOwnerKey && key.subId in ids)
                }
            }
        }

    @Test fun `completed hinted profile requests leave no retained request bookkeeping`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://hint-lifetime.test"
            prepare(f, url)
            val ids = mutableSetOf<String>()
            repeat(3) { index ->
                val author = (index + 1).toString(16).padStart(64, '0')
                f.pool.fetchProfilesFromHints(mapOf(author to listOf(url)))
                f.until { f.requests.size == index + 1 }
                val id = f.requests.last().second[1].jsonPrimitive.content
                ids += id
                assertTrue(f.sockets.getValue(url).send("""["EOSE","$id"]"""))
                f.until { (url to id) in f.closes }
                // Observe slot accounting under the same lock used by terminal release.
                synchronized(field(f.pool, "socketLifecycleLock")) {
                    assertEquals(0, count(f, url).get())
                }
            }
            assertEquals(3, f.requests.size)
            assertEquals(3, f.closes.size)
            assertEquals(1, f.opens.getValue(url).get())
            assertEquals("completed requests must not leave per-ID terminal markers",
                emptyList<String>(), retainedRequestContainers(f, ids))
        }
    }

    @Test fun `EOSE and CLOSED then cleanup cannot release an unrelated occupied slot`() = runBlocking {
        for (closed in listOf(false, true)) {
            Fixture().use { f ->
                val url = "wss://release-order.test"
                prepare(f, url)
                val id = "hint-profiles-terminal"
                val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url),
                    """["REQ","$id",{"kinds":[0],"limit":1}]""", 5_000) }
                f.until { f.requests.size == 1 }
                send(f, url, "hint-profiles-unrelated")
                f.until { f.requests.size == 2 }
                val terminal = if (closed) """["CLOSED","$id","blocked: fixture"]"""
                    else """["EOSE","$id"]"""
                assertTrue(f.sockets.getValue(url).send(terminal))
                assertEquals(if (closed) OneShotOutcome.CLOSED else OneShotOutcome.EOSE,
                    withTimeout(2_000) { lookup.await() }[url])
                f.until { (url to id) in f.closes }
                f.pool.cleanupOneShotSub(id)
                release(f, url, id) // Exercise idempotency even if a late handler already ran.
                assertEquals(1, count(f, url).get())
                assertEquals(1, f.closes.count { it == url to id })
                assertFalse((url to "hint-profiles-unrelated") in f.closes)
            }
        }
    }

    @Test fun `cancel cleanup then late EOSE cannot release an unrelated occupied slot`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://cancel-release.test"
            prepare(f, url)
            val id = "hint-profiles-cancelled"
            val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url),
                """["REQ","$id",{"kinds":[0],"limit":1}]""", 5_000) }
            f.until { f.requests.size == 1 }
            send(f, url, "hint-profiles-unrelated")
            f.until { f.requests.size == 2 }
            lookup.cancelAndJoin()
            f.until { (url to id) in f.closes }
            release(f, url, id)
            f.pool.cleanupOneShotSub(id)
            assertEquals(1, count(f, url).get())
            assertEquals(1, f.closes.count { it == url to id })
            assertFalse((url to "hint-profiles-unrelated") in f.closes)
        }
    }

    @Test fun `late release from replaced socket preserves the new request owner`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://replaced-release.test"
            prepare(f, url)
            val id = "hint-profiles-same-id"
            send(f, url, id)
            f.until { f.requests.size == 1 }
            val old = connection(f, url)
            old.close()
            prepare(f, url)
            f.until { connection(f, url) !== old }
            send(f, url, id)
            f.until { f.requests.size == 2 }
            val current = connection(f, url)
            RelayPool::class.java.getDeclaredMethod("releaseOneShotForRelay", String::class.java,
                String::class.java, RelayConnection::class.java).apply { isAccessible = true }
                .invoke(f.pool, id, url, old)
            assertEquals(1, count(f, url).get())
            assertSame(current, (field(f.pool, "relayOneShotOwners") as Map<*, *>)[RelayOneShotOwnerKey(id, url)])
            assertTrue(f.closes.isEmpty())
            assertTrue(f.sockets.getValue(url).send("""["EOSE","$id"]"""))
            f.until { (url to id) in f.closes }
            assertEquals(0, count(f, url).get())
            assertEquals(1, f.closes.count { it == url to id })
        }
    }

    @Test fun `author fallback phase settles both pooled relays on wire EOSE`() = runBlocking {
        pooledProfilePhase("prof-fb")
    }

    @Test fun `bridge profile phase settles both pooled relays on wire EOSE`() = runBlocking {
        pooledProfilePhase("bridge-profiles")
    }

    @Test fun `fallback phase releases a CLOSED target without replaying it`() = runBlocking {
        pooledProfilePhase("prof-fb", lastClosed = true)
    }

    private suspend fun pooledProfilePhase(prefix: String, lastClosed: Boolean = false) = coroutineScope {
        Fixture().use { f ->
            val urls = listOf("wss://profile-a.test", "wss://profile-b.test")
            urls.forEach { prepare(f, it) }
            val authors = listOf("a".repeat(64))
            val phase = async { profilePhase(f, urls.first(), authors, prefix, urls) }
            try {
                f.until { f.requests.size == 2 }
                val id = f.requests.first().second[1].jsonPrimitive.content
                assertTrue(id.startsWith("$prefix-"))
                assertEquals(urls.toSet(), f.requests.map { it.first }.toSet())
                f.requests.forEach { (_, req) ->
                    assertEquals(id, req[1].jsonPrimitive.content)
                    assertEquals(buildJsonObject {
                        put("kinds", buildJsonArray { add(0); add(10002) })
                        put("authors", buildJsonArray { add(authors.single()) })
                    }, req[2])
                }
                assertTrue(f.sockets.getValue(urls[0]).send("""["EOSE","$id"]"""))
                withTimeout(2_000) { f.until { (urls[0] to id) in f.closes } }
                assertFalse("the silent relay still owns this phase", phase.isCompleted)
                assertEquals(0, count(f, urls[0]).get())
                assertEquals(1, count(f, urls[1]).get())
                val terminal = if (lastClosed) """["CLOSED","$id","blocked: fixture"]"""
                    else """["EOSE","$id"]"""
                assertTrue(f.sockets.getValue(urls[1]).send(terminal))
                withTimeout(2_000) { phase.await() }
                // A later frame received by each server is a wire-order barrier for
                // CLOSEs enqueued by the EOSE handler and the phase's finally cleanup.
                urls.forEach { url ->
                    assertTrue(f.pool.sendToRelay(url, """["REQ","feed-barrier",{"kinds":[1]}]"""))
                }
                f.until { f.requests.count { it.second[1].jsonPrimitive.content == "feed-barrier" } == 2 }
                urls.forEach { url ->
                    assertEquals(1, f.closes.count { it == url to id })
                    assertEquals(0, count(f, url).get())
                }
                assertFalse(f.pool.oneShotEoseCallbacks.containsKey(id))
                assertEquals("no closed profile request is replayed", 2,
                    f.requests.count { it.second[1].jsonPrimitive.content == id })
            } finally { phase.cancelAndJoin() }
        }
    }

    @Test fun `indexer profile relay facts complete on pooled wire EOSE`() = runBlocking {
        pooledProfileFacts(indexer = true)
    }

    @Test fun `bridge profile relay facts complete on pooled wire EOSE`() = runBlocking {
        pooledProfileFacts(indexer = false)
    }

    @Test fun `indexer relay facts CLOSED does not certify successful coverage`() = runBlocking {
        pooledProfileFacts(indexer = true, closed = true)
    }

    @Test fun `bridge relay facts CLOSED does not certify successful coverage`() = runBlocking {
        pooledProfileFacts(indexer = false, closed = true)
    }

    private suspend fun pooledProfileFacts(indexer: Boolean, closed: Boolean = false) = coroutineScope {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            prepare(f, url)
            // Using the bridge as the explicit indexer prevents a second miss
            // phase, while the empty configuration exercises the real bridge path.
            if (indexer) {
                f.preferences.setIndexerUrls(listOf(url))
                f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            }
            val author = "a".repeat(64)
            val lookup = async { f.pool.fetchProfileRelayFacts(author) }
            try {
                f.until { f.requests.size == 1 }
                val (target, req) = f.requests.single()
                val id = req[1].jsonPrimitive.content
                assertEquals(url, target)
                assertTrue(id.startsWith(if (indexer) "profile-relays-" else "bridge-profile-relays-"))
                assertEquals(buildJsonObject {
                    put("kinds", buildJsonArray { add(10002); add(10006); add(10007) })
                    put("authors", buildJsonArray { add(author) })
                    put("limit", 3)
                }, req[2])
                val terminal = if (closed) """["CLOSED","$id","blocked: fixture"]"""
                    else """["EOSE","$id"]"""
                assertTrue(f.sockets.getValue(url).send(terminal))
                assertEquals("CLOSED is completion, not successful coverage", !closed,
                    withTimeout(2_000) { lookup.await() })
                f.until { (url to id) in f.closes }
                assertEquals(0, count(f, url).get())
                assertFalse(f.pool.oneShotEoseCallbacks.containsKey(id))
                assertEquals(1, f.requests.size)
                assertEquals(1, f.opens.getValue(url).get())
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `relay facts require EOSE from every selected relay`() = runBlocking {
        mixedProfileFacts(lastClosed = false)
    }

    @Test fun `partial relay facts EOSE plus CLOSED is not successful coverage`() = runBlocking {
        mixedProfileFacts(lastClosed = true)
    }

    private suspend fun mixedProfileFacts(lastClosed: Boolean) = coroutineScope {
        Fixture(bridgeLoopback = true).use { f ->
            val urls = listOf(BRIDGE_FALLBACK_RELAY_URLS.single(), "wss://facts-second.test")
            urls.forEach { prepare(f, it) }
            f.preferences.setIndexerUrls(urls)
            f.preferences.indexerRelayUrlsFlow().first { it.toSet() == urls.toSet() }
            val lookup = async { f.pool.fetchProfileRelayFacts("a".repeat(64)) }
            try {
                f.until { f.requests.size == 2 }
                val id = f.requests.first().second[1].jsonPrimitive.content
                assertTrue(f.sockets.getValue(urls[0]).send("""["EOSE","$id"]"""))
                f.until { (urls[0] to id) in f.closes }
                assertFalse(lookup.isCompleted)
                val terminal = if (lastClosed) """["CLOSED","$id","blocked: fixture"]"""
                    else """["EOSE","$id"]"""
                assertTrue(f.sockets.getValue(urls[1]).send(terminal))
                assertEquals(!lastClosed, withTimeout(2_000) { lookup.await() })
                f.until { (urls[1] to id) in f.closes }
                urls.forEach { assertEquals(0, count(f, it).get()) }
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `skipped relay facts do not certify successful coverage`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            f.pool.suspendSocketsForBackground()
            assertFalse(withTimeout(2_000) { f.pool.fetchProfileRelayFacts("a".repeat(64)) })
            assertTrue(f.requests.isEmpty())
            assertTrue(f.opens.isEmpty())
        }
    }

    @Test fun `relay facts pipeline retries CLOSED and caches only successful coverage`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            prepare(f, url)
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val pipeline = ProfilePipeline(f.pool, f.store,
                com.unsilence.app.data.repository.UserRepository(f.store, resolver),
                f.preferences, f.capabilities, f.monitor, PrimalCacheClient(f.transport.primal))
            val author = "a".repeat(64)
            try {
                for (reject in listOf(true, false)) {
                    val before = f.requests.size
                    val lookup = async { pipeline.fetchProfileRelayFacts(author) }
                    try {
                        withTimeout(2_000) { f.until { f.requests.size == before + 1 } }
                        val id = f.requests.last().second[1].jsonPrimitive.content
                        assertTrue(f.sockets.getValue(url).send(if (reject)
                            """["CLOSED","$id","blocked: fixture"]""" else """["EOSE","$id"]"""))
                        assertEquals(!reject, withTimeout(2_000) { lookup.await() })
                    } finally { lookup.cancelAndJoin() }
                }
                assertTrue(withTimeout(2_000) { pipeline.fetchProfileRelayFacts(author) })
                assertEquals("successful coverage is reused without a third REQ", 2, f.requests.size)
            } finally {
                (field(pipeline, "pipelineScope") as CoroutineScope).cancel()
                (field(resolver, "scope") as CoroutineScope).cancel()
            }
        }
    }

    @Test fun `profile reference fallback reads each outbox once and preserves per-id exclusions`() = runBlocking {
        Fixture().use { f ->
            val relayA = "wss://a.test"
            val relayB = "wss://b.test"
            val reads = AtomicInteger()
            val writes = object : AbstractList<String>() {
                private val values = listOf(relayA, "https://a.test/", relayB)
                override val size get() = values.size
                override fun get(index: Int) = values[index].also { reads.incrementAndGet() }
            }
            val crypto = ZapCryptoTestFixture()
            val actor = crypto.sender.pubkey
            @Suppress("UNCHECKED_CAST")
            val lists = field(f.store, "relayListsByPubkey") as MutableMap<String, com.unsilence.app.data.memory.RelayList>
            lists[actor] = com.unsilence.app.data.memory.RelayList(emptyList(), writes)
            val note = crypto.signedEvent(crypto.recipient, 1, listOf(listOf("p", actor)), "", 1000)
                .toNostrEvent(relayA)
            val ids = (1..3).map { it.toString().padStart(64, '0') }
            val hints = mapOf(ids[0] to listOf("a.test/"), ids[2] to listOf(relayB))
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val pipeline = ProfilePipeline(f.pool, f.store,
                com.unsilence.app.data.repository.UserRepository(f.store, resolver),
                f.preferences, f.capabilities, f.monitor, PrimalCacheClient(f.transport.primal))
            try {
                val tried = withTimeout(10_000) {
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                        ProfilePipeline::class.java.getDeclaredMethod("outboxFallback", List::class.java,
                            List::class.java, Map::class.java, kotlin.coroutines.Continuation::class.java)
                            .apply { isAccessible = true }.invoke(pipeline, listOf(note), ids, hints, continuation)
                    }
                }
                assertEquals(mapOf(ids[0] to setOf(relayB), ids[1] to setOf(relayA, relayB),
                    ids[2] to setOf(relayA)), tried)
                f.until { f.requests.size == 2 }
                assertEquals(mapOf(relayA to listOf(ids[1], ids[2]), relayB to listOf(ids[0], ids[1])),
                    f.requests.associate { (relay, req) ->
                        relay to req[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content }
                    })
                assertEquals("a batch validates each outbox entry once", writes.size, reads.get())
            } finally {
                (field(pipeline, "pipelineScope") as CoroutineScope).cancel()
                (field(resolver, "scope") as CoroutineScope).cancel()
            }
        }
    }

    @Test fun `profile engagement keeps chunking and destinations while reserving replies`() = runBlocking {
        Fixture(limitEngagementHistory = true).use { f ->
            val urls = listOf("wss://profile-first.test", "wss://profile-second.test")
            f.preferences.setIndexerUrls(urls)
            f.preferences.indexerRelayUrlsFlow().first { it == urls }
            val crypto = ZapCryptoTestFixture()
            val roots = (1..6).map { n -> crypto.signedEvent(crypto.sender,
                if (n == 6) 30023 else 1, if (n == 6) listOf(listOf("d", "fixture")) else emptyList(),
                "root $n", createdAt = 1_000) }
            // Earlier profile stages populate MES before the engagement stage runs.
            val notes = roots.map { it.toNostrEvent(urls[0]) }
            notes.forEach(f.store::insert)
            val replies = roots.flatMap { root -> (1..2).map { n ->
                crypto.signedEvent(crypto.recipient, 1, listOf(listOf("e", root.id, "", "reply")),
                    "reply $n", createdAt = 2_000L + n)
            } }
            val busy = (1..500).map { n -> crypto.signedEvent(crypto.recipient, 7,
                listOf(listOf("e", roots.first().id), listOf("p", crypto.sender.pubkey)), "+", createdAt = 3_000L + n) }
            urls.forEach { f.remote[it] = busy + replies }
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val pipeline = ProfilePipeline(f.pool, f.store,
                com.unsilence.app.data.repository.UserRepository(f.store, resolver),
                f.preferences, f.capabilities, f.monitor, PrimalCacheClient(f.transport.primal))
            try {
                // Execute the existing production stage; avoid unrelated profile discovery.
                withTimeout(15_000) {
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                        ProfilePipeline::class.java.getDeclaredMethod("fetchEngagement", List::class.java,
                            List::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
                            .invoke(pipeline, notes, urls, continuation)
                    }
                }
                f.processor.drainForTest()
                for (root in roots) assertEquals("Profile receives older replies beside busy reactions", 2,
                    f.store.currentStatsSnapshot(root.id).replyCount)
                assertEquals("Six targets still require two chunks on each of two relays", 4, f.requests.size)
                assertEquals(urls.toSet(), f.opens.keys)
                for (url in urls) {
                    val requests = f.requests.filter { it.first == url }.map { it.second }
                    assertEquals(2, requests.size)
                    assertTrue(requests.all { it[1].jsonPrimitive.content.startsWith("prof-eng-") })
                    assertEquals(listOf(10, 4), requests.map { it.size - 2 }) // five IDs; one article ID + #a/#A
                    val coord = "30023:${crypto.sender.pubkey}:fixture"
                    val coordinate = requests.last().drop(2).map { it.jsonObject }
                    assertEquals(listOf(coord), coordinate.single { "#a" in it }["#a"]!!.jsonArray.map { it.jsonPrimitive.content })
                    assertEquals(listOf(coord), coordinate.single { "#A" in it }["#A"]!!.jsonArray.map { it.jsonPrimitive.content })
                }
                f.until { f.closes.size == 4 }
                assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
            } finally {
                (field(pipeline, "pipelineScope") as CoroutineScope).cancel()
                (field(resolver, "scope") as CoroutineScope).cancel()
            }
        }
    }

    @Test fun `deliberately excluded feed relay is not a failed facts target`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val queried = BRIDGE_FALLBACK_RELAY_URLS.single()
            val excluded = "wss://active-feed.test"
            prepare(f, queried)
            f.pool.activeSingleRelayFeedUrl = excluded
            f.preferences.setIndexerUrls(listOf(queried, excluded))
            f.preferences.indexerRelayUrlsFlow().first { it.size == 2 }
            val lookup = async { f.pool.fetchProfileRelayFacts("a".repeat(64)) }
            try {
                f.until { f.requests.size == 1 }
                val (url, req) = f.requests.single()
                assertEquals(queried, url)
                assertTrue(f.sockets.getValue(url).send("""["EOSE",${req[1]}]"""))
                assertTrue(withTimeout(2_000) { lookup.await() })
                assertEquals(setOf(queried), f.opens.keys)
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `queued then silent relay facts retain the overall deadline`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            exhaust(f, url)
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            withTimeout(10_000) {
                val lookup = async { f.pool.fetchProfileRelayFacts("a".repeat(64)) }
                try {
                    f.until { queued(f, url).size == 1 }
                    delay(3_000) // Spend part of the phase budget waiting for a token.
                    tokens(f, url).set(1)
                    drain(f, url)
                    f.until { f.requests.size == 6 }
                    assertFalse(lookup.await()) // No response after dispatch.
                    assertTrue(queued(f, url).isEmpty())
                    assertEquals(5, count(f, url).get())
                } finally { lookup.cancelAndJoin() }
            }
        }
    }

    @Test fun `silent relay facts expire without successful coverage`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            prepare(f, url)
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            val lookup = async { f.pool.fetchProfileRelayFacts("a".repeat(64)) }
            try {
                f.until { f.requests.size == 1 }
                val id = f.requests.single().second[1].jsonPrimitive.content
                assertFalse(withTimeout(10_000) { lookup.await() })
                f.until { (url to id) in f.closes }
                assertEquals(0, count(f, url).get())
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `cancelled relay facts remove queued work before tokens become available`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = BRIDGE_FALLBACK_RELAY_URLS.single()
            exhaust(f, url)
            f.preferences.setIndexerUrls(listOf(url))
            f.preferences.indexerRelayUrlsFlow().first { it == listOf(url) }
            val lookup = async { f.pool.fetchProfileRelayFacts("a".repeat(64)) }
            f.until { queued(f, url).size == 1 }
            lookup.cancelAndJoin()
            assertTrue(queued(f, url).isEmpty())
            tokens(f, url).set(1)
            drain(f, url)
            assertEquals(1, tokens(f, url).get())
            assertEquals(5, f.requests.size)
            assertEquals(5, count(f, url).get())
        }
    }

    @Test fun `cancelled bridge profile phase cannot dispatch queued siblings`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://bridge-cancel.test"
            exhaust(f, url)
            val phase = async { profilePhase(f, url,
                (1..201).map { it.toString(16).padStart(64, '0') }, "bridge-profiles") }
            f.until { queued(f, url).size == 3 }
            phase.cancelAndJoin()
            assertTrue(queued(f, url).isEmpty())
            assertTrue(f.pool.oneShotEoseCallbacks.keys.none { it.startsWith("bridge-profiles-") })
            assertEquals(5, f.requests.size)
            assertEquals(5, count(f, url).get())
        }
    }

    @Test fun `profile CLOSED remains a distinct outcome with no live replay`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-closed.test"
            prepare(f, url)
            val id = "bridge-profile-relays-fixture"
            val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url),
                """["REQ","$id",{"kinds":[10002,10006,10007],"authors":["${"a".repeat(64)}"],"limit":3}]""", 5_000) }
            try {
                f.until { f.requests.size == 1 }
                assertTrue(f.sockets.getValue(url).send("""["CLOSED","$id","blocked: fixture"]"""))
                assertEquals(mapOf(url to OneShotOutcome.CLOSED), withTimeout(2_000) { lookup.await() })
                f.until { (url to id) in f.closes }
                assertEquals(0, count(f, url).get())
                assertEquals(1, f.requests.size)
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `a refused page finishes immediately and retains partial events alongside a healthy relay`() = runBlocking {
        Fixture().use { f ->
            val refused = "wss://page-refused.test"
            val healthy = "wss://page-healthy.test"
            val urls = listOf(refused, healthy)
            for (url in urls) prepare(f, url)
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "partial")
            val page = async {
                f.pool.fetchPaginatedEvents(urls, buildJsonObject { put("kinds", buildJsonArray { add(1) }) }, "fixture")
            }
            try {
                f.until { f.requests.size == 2 }
                val ids = f.requests.associate { (url, frame) -> url to frame[1].jsonPrimitive.content }
                throughListener(f, refused, """["EVENT","${ids.getValue(refused)}",${NostrJson.encodeToString(event)}]""",
                    """["CLOSED","${ids.getValue(refused)}","error: temporarily unavailable"]""")
                throughListener(f, healthy, """["EOSE","${ids.getValue(healthy)}"]""")
                val result = withTimeout(2_000) { page.await() }.associateBy { it.relay }
                assertEquals(0, result.getValue(refused).completedPages)
                assertEquals(1, result.getValue(healthy).completedPages)
                assertEquals(1, result.getValue(refused).totalEvents)
                assertEquals(event.createdAt, result.getValue(refused).oldestCreatedAt)
                assertEquals(0, result.getValue(healthy).totalEvents)
                assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
            } finally { page.cancelAndJoin() }
        }
    }

    @Test fun `pagination skips a rate limited relay and still queries its healthy sibling`() = runBlocking {
        Fixture().use { f ->
            val limited = "wss://page-limited.test"
            val healthy = "wss://page-healthy.test"
            for (url in listOf(limited, healthy)) prepare(f, url)
            assertTrue(f.pool.sendToRelay(limited, """["REQ","prior",{"kinds":[1]}]"""))
            f.until { f.requests.size == 1 }
            throughListener(f, limited, """["CLOSED","prior","ERROR: rate-limited: bandwidth budget"]""")
            assertTrue(f.pool.isRateLimited(limited))
            assertEquals(0, f.capabilities.get(limited)?.consecutiveCapabilityFailures ?: 0)
            connection(f, limited).close()
            f.held.clear()
            val filter = buildJsonObject { put("kinds", buildJsonArray { add(1) }) }
            f.pool.fetchPaginatedEvents(listOf(limited, healthy), filter, "later")
            assertEquals(listOf(healthy), f.requests.drop(1).map { it.first })
            assertEquals(1, f.opens.getValue(limited).get())
            (field(limiter(f, limited), "cooldownUntil") as java.util.concurrent.atomic.AtomicLong).set(Long.MIN_VALUE)
            assertEquals(1, f.pool.fetchPaginatedEvents(listOf(limited), filter, "retry").single().completedPages)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `completed and refused siblings release while a silent page waits for its deadline`() = runBlocking {
        Fixture().use { f ->
            val healthy = "wss://page-ok.test"
            val refused = "wss://page-refused.test"
            val silent = "wss://page-silent.test"
            val urls = listOf(healthy, refused, silent)
            for (url in urls) prepare(f, url)
            val dispatcher = StandardTestDispatcher()
            val pages = async(dispatcher) {
                f.pool.fetchPaginatedEvents(urls, buildJsonObject { put("kinds", buildJsonArray { add(1) }) }, "mixed")
            }
            try {
                dispatcher.scheduler.runCurrent()
                f.until { f.requests.size == 3 }
                val ids = f.requests.associate { (url, frame) -> url to frame[1].jsonPrimitive.content }
                throughListener(f, healthy, """["EOSE","${ids.getValue(healthy)}"]""")
                throughListener(f, refused, """["CLOSED","${ids.getValue(refused)}","blocked: query disallowed"]""")
                dispatcher.scheduler.runCurrent()
                assertEquals(setOf(ids.getValue(silent)), (field(f.pool, "_activePages") as Map<*, *>).keys)
                dispatcher.scheduler.advanceTimeBy(10_001)
                dispatcher.scheduler.runCurrent()
                assertTrue(pages.isCompleted)
                val results = pages.await()
                assertTrue(results.all { it.totalPages == 1 })
                assertEquals(listOf(healthy), results.filter { it.completedPages > 0 }.map { it.relay })
            } finally {
                pages.cancel()
                dispatcher.scheduler.runCurrent()
            }
        }
    }

    @Test fun `later contact list chunks skip the index that refused the first chunk`() = runBlocking {
        Fixture(followerIndexes = true).use { f ->
            val urls = FOLLOWER_INDEX_RELAY_URLS.distinct()
            for (url in urls) prepare(f, url)
            val limited = urls.first()
            f.held.retainAll(setOf(limited))
            val authors = (1..(FOLLOWERS_PAGE_SIZE + 1)).map { it.toString(16).padStart(64, '0') }
            val verification = async { f.pool.fetchLatestFollowLists(authors) }
            try {
                f.until { f.requests.any { it.first == limited } }
                val id = f.requests.first { it.first == limited }.second[1].jsonPrimitive.content
                throughListener(f, limited, """["CLOSED","$id","ERROR: rate-limited: read budget exhausted"]""")
                assertTrue(withTimeout(2_000) { verification.await() })
                assertEquals(urls.associateWith { if (it == limited) 1 else 2 }, f.requests.groupingBy { it.first }.eachCount())
            } finally { verification.cancelAndJoin() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `silent follower indexes cannot verify contact lists and a later EOSE can`() = runBlocking {
        Fixture(followerIndexes = true).use { f ->
            val urls = FOLLOWER_INDEX_RELAY_URLS.distinct()
            for (url in urls) prepare(f, url)
            val dispatcher = StandardTestDispatcher()
            val authors = listOf("a".repeat(64))
            val verification = async(dispatcher) { f.pool.fetchLatestFollowLists(authors) }
            dispatcher.scheduler.runCurrent()
            f.until { f.requests.size == urls.size }
            dispatcher.scheduler.advanceTimeBy(18_001)
            dispatcher.scheduler.runCurrent()
            assertTrue(verification.isCompleted)
            assertFalse(verification.await())
            f.held.clear()
            assertTrue(f.pool.fetchLatestFollowLists(authors))
        }
    }

    private fun Fixture.followerPages() =
        requests.filter { it.second[1].jsonPrimitive.content.startsWith("connections-followers-") }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun withFollowerIndexes(
        test: suspend (Fixture, ConnectionsViewModel, ZapCryptoTestFixture, Map<String, String>) -> Unit,
    ) {
        Fixture(followerIndexes = true).use { f ->
            val indexes = FOLLOWER_INDEX_RELAY_URLS.take(2)
            f.pool.onBlockedRelaysChanged(FOLLOWER_INDEX_RELAY_URLS.toSet() - indexes.toSet())
            indexes.forEach { prepare(f, it) }
            val crypto = ZapCryptoTestFixture()
            val subject = crypto.recipient.pubkey
            f.store.updateFollows(subject, emptySet(), 1)
            f.store.cacheFollowerCount(subject, 100)
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val users = UserRepository(f.store, resolver)
            val pipeline = ProfilePipeline(f.pool, f.store, users, f.preferences, f.capabilities,
                f.monitor, PrimalCacheClient(f.transport.primal))
            Dispatchers.setMain(Dispatchers.Unconfined)
            val vm = ConnectionsViewModel(f.keys, f.store, f.pool, pipeline, users,
                WotHydrationCoalescer(f.store, f.scope) { _, _, _, _ -> true })
            try {
                vm.initialize(subject, ConnectionsTab.Followers)
                f.until { f.followerPages().size == 2 }
                val ids = f.followerPages().associate { (url, frame) -> url to frame[1].jsonPrimitive.content }
                test(f, vm, crypto, ids)
            } finally {
                vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
                (field(pipeline, "pipelineScope") as CoroutineScope).cancel()
                (field(resolver, "scope") as CoroutineScope).cancel()
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun `a deeper follower index resumes at its boundary without advancing its shallower peer`(): Unit = runBlocking {
        withFollowerIndexes { f, vm, crypto, ids ->
            val (deep, shallow) = FOLLOWER_INDEX_RELAY_URLS
            val tags = listOf(listOf("p", crypto.recipient.pubkey))
            suspend fun reply(url: String, start: Long, author: ZapCryptoTestFixture.Identity) {
                val id = ids.getValue(url)
                val frames = (1..FOLLOWERS_PAGE_SIZE).map { offset ->
                    val event = crypto.signedEvent(author, 3, tags, "", createdAt = start + offset)
                    """["EVENT","$id",${NostrJson.encodeToString(event)}]"""
                }
                throughListener(f, url, *frames.toTypedArray(), """["EOSE","$id"]""")
            }
            f.held.clear()
            reply(deep, 800L, crypto.sender)
            reply(shallow, 1_000L, crypto.zapper)
            withTimeout(5_000) { vm.uiState.first { !it.loading && it.rows.isNotEmpty() } }
            vm.loadMoreFollowers()
            f.until { f.followerPages().size == 4 }
            val next = f.followerPages().drop(2).associate { (url, frame) ->
                url to frame[2].jsonObject.getValue("until").jsonPrimitive.long
            }
            assertEquals(mapOf(deep to 801L, shallow to 1_000L), next)

            withTimeout(5_000) { vm.uiState.first { !it.loadingMore && !it.hasMoreFollowers } }
            val other = crypto.attacker.pubkey
            f.store.updateFollows(other, emptySet(), 1)
            f.store.cacheFollowerCount(other, 0)
            vm.initialize(other, ConnectionsTab.Followers)
            f.until { f.followerPages().size == 6 }
            for ((_, frame) in f.followerPages().takeLast(2)) {
                val filter = frame[2].jsonObject
                assertEquals(other, filter.getValue("#p").jsonArray.single().jsonPrimitive.content)
                assertFalse("A new subject starts at the top", "until" in filter)
            }
        }
    }

    @Test fun `a short follower page can retry only its interrupted peer and keep the signed rows`(): Unit = runBlocking {
        withFollowerIndexes { f, vm, crypto, ids ->
            val (short, missing) = FOLLOWER_INDEX_RELAY_URLS
            val tags = listOf(listOf("p", crypto.recipient.pubkey))
            val first = crypto.signedEvent(crypto.sender, 3, tags, "", createdAt = 900)
            val second = crypto.signedEvent(crypto.zapper, 3, tags, "", createdAt = 1_000)
            f.held.clear()
            throughListener(f, short, """["EVENT","${ids.getValue(short)}",${NostrJson.encodeToString(first)}]""",
                """["EOSE","${ids.getValue(short)}"]""")
            throughListener(f, missing, """["CLOSED","${ids.getValue(missing)}","error: temporarily unavailable"]""")
            val partial = withTimeout(5_000) { vm.uiState.first { !it.loading && it.rows.isNotEmpty() } }
            assertEquals(listOf(first.pubkey), partial.rows.map { it.pubkey })
            assertFalse(partial.hasMoreFollowers)
            assertEquals(FollowerPageAction.Retry(setOf(missing), unavailable = false), partial.followerAction)
            assertEquals(2, f.followerPages().size)

            f.held += missing
            vm.retry()
            vm.retry()
            f.until { f.followerPages().size >= 3 }
            val (url, frame) = f.followerPages().last()
            assertEquals(missing, url)
            assertFalse("The unfinished index must start at the top", "until" in frame[2].jsonObject)
            assertEquals(listOf(first.pubkey), vm.uiState.value.rows.map { it.pubkey })
            f.held.clear()
            throughListener(f, missing, """["EVENT",${frame[1]},${NostrJson.encodeToString(second)}]""",
                """["EOSE",${frame[1]}]""")
            val done = withTimeout(5_000) { vm.uiState.first { !it.loadingMore && it.rows.size == 2 } }
            assertEquals(setOf(first.pubkey, second.pubkey), done.rows.map { it.pubkey }.toSet())
            assertFalse(done.hasMoreFollowers)
            assertEquals(FollowerPageAction.End, done.followerAction)
            assertEquals(3, f.followerPages().size)
            val checks = f.requests.filter { (_, req) ->
                req[1].jsonPrimitive.content.startsWith("connections-verify-") &&
                    req[2].jsonObject.getValue("authors").jsonArray.any { it.jsonPrimitive.content == second.pubkey }
            }
            assertEquals("Freshness still checks both indexes", ids.keys, checks.map { it.first }.toSet())
        }
    }

    @Test fun `an empty short follower page waits for a manual retry and honors cooldown`(): Unit = runBlocking {
        withFollowerIndexes { f, vm, _, ids ->
            val (empty, missing) = FOLLOWER_INDEX_RELAY_URLS
            throughListener(f, empty, """["EOSE","${ids.getValue(empty)}"]""")
            throughListener(f, missing, """["CLOSED","${ids.getValue(missing)}","rate-limited: busy"]""")
            val retry = FollowerPageAction.Retry(setOf(missing), unavailable = false)
            val state = withTimeout(5_000) { vm.uiState.first { !it.loading && it.followerAction == retry } }
            assertTrue(state.rows.isEmpty())
            assertTrue(f.pool.isRateLimited(missing))
            vm.selectTab(ConnectionsTab.Following)
            vm.selectTab(ConnectionsTab.Followers)
            assertEquals(retry, vm.uiState.value.followerAction)
            vm.retry()
            withTimeout(5_000) { vm.uiState.first { !it.loading && it.followerAction == retry.copy(unavailable = true) } }
            assertEquals("No request during cooldown", 2, f.requests.size)
            (field(limiter(f, missing), "cooldownUntil") as java.util.concurrent.atomic.AtomicLong).set(Long.MIN_VALUE)
            f.held.clear()
            vm.retry()
            withTimeout(5_000) { vm.uiState.first { !it.loading && it.followerAction == FollowerPageAction.End } }
            assertEquals(listOf(missing), f.followerPages().drop(2).map { it.first })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a lone missing follower index still has a ten second page budget`() = runBlocking {
        Fixture(followerIndexes = true).use { f ->
            val url = FOLLOWER_INDEX_RELAY_URLS.first()
            prepare(f, url)
            val dispatcher = StandardTestDispatcher()
            val target = setOf(url)
            val page = async(dispatcher) {
                f.pool.fetchFollowerPage("a".repeat(64), mapOf(url to 850L), target)
            }
            try {
                dispatcher.scheduler.runCurrent()
                f.until { f.followerPages().isNotEmpty() }
                assertEquals(850L, f.followerPages().single().second[2].jsonObject.getValue("until").jsonPrimitive.long)
                dispatcher.scheduler.advanceTimeBy(10_001)
                dispatcher.scheduler.runCurrent()
                assertTrue(page.isCompleted)
                assertEquals(FollowerPageAction.Retry(target, unavailable = false), page.await().next)
                f.pool.onBlockedRelaysChanged(target)
                val blocked = f.pool.fetchFollowerPage("a".repeat(64), emptyMap(), target)
                assertEquals(FollowerPageAction.End, blocked.next)
                assertEquals(1, f.requests.size)
            } finally {
                page.cancel()
                dispatcher.scheduler.runCurrent()
            }
        }
    }

    @Test fun `a full incomplete follower index keeps load more available without skipping its next follower`(): Unit = runBlocking {
        withFollowerIndexes { f, vm, crypto, ids ->
            val (partial, healthy) = FOLLOWER_INDEX_RELAY_URLS
            val tags = listOf(listOf("p", crypto.recipient.pubkey))
            val completedEvent = crypto.signedEvent(crypto.zapper, 3, tags, "", createdAt = 900)
            val partialEvents = (1..FOLLOWERS_PAGE_SIZE).map { offset ->
                val event = crypto.signedEvent(crypto.sender, 3, tags, "", createdAt = 1_000L + offset)
                """["EVENT","${ids.getValue(partial)}",${NostrJson.encodeToString(event)}]"""
            }
            // The partial index supplies a full page but never sends EOSE. Verification REQs may finish.
            f.held.clear()
            throughListener(f, partial, *partialEvents.toTypedArray())
            throughListener(f, healthy, """["EVENT","${ids.getValue(healthy)}",${NostrJson.encodeToString(completedEvent)}]""",
                """["EOSE","${ids.getValue(healthy)}"]""")
            val settled = withTimeout(20_000) { vm.uiState.first { !it.loading && it.rows.isNotEmpty() } }
            assertTrue("100 received events still indicate another page may exist", settled.hasMoreFollowers)
            val nextFollower = crypto.signedEvent(crypto.attacker, 3, tags, "", createdAt = 950)
            f.remote[partial] = listOf(nextFollower)
            vm.loadMoreFollowers()
            f.until { f.followerPages().size == 4 }
            val next = f.followerPages().drop(2).map { it.second[2].jsonObject.getValue("until").jsonPrimitive.long }
            assertEquals("The deeper index must not skip the partial index's next follower", listOf(1_000L, 1_000L), next)
            withTimeout(5_000) { vm.uiState.first { state ->
                !state.loadingMore && !state.hasMoreFollowers && state.rows.any { it.pubkey == nextFollower.pubkey }
            } }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `overlapping connection rows request each missing contact list once per relay while pending`() = runBlocking {
        Fixture(followerIndexes = true).use { f ->
            val indexes = FOLLOWER_INDEX_RELAY_URLS.take(2)
            f.pool.onBlockedRelaysChanged(FOLLOWER_INDEX_RELAY_URLS.toSet() - indexes.toSet())
            indexes.forEach { prepare(f, it) }
            val (a, b, c, known) = (1..4).map { it.toString(16).padStart(64, '0') }
            f.store.updateFollows(known, emptySet(), 1)
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val users = UserRepository(f.store, resolver)
            val pipeline = ProfilePipeline(f.pool, f.store, users, f.preferences, f.capabilities,
                f.monitor, PrimalCacheClient(f.transport.primal))
            Dispatchers.setMain(Dispatchers.Unconfined)
            val vm = ConnectionsViewModel(f.keys, f.store, f.pool, pipeline, users,
                WotHydrationCoalescer(f.store, f.scope) { _, _, _, _ -> true })
            f.store.cacheFollowerCount(known, 0)
            vm.initialize(known, ConnectionsTab.Following)
            val owner = vm.viewModelScope.coroutineContext[Job]!!
            val existingJobs = owner.children.toSet()
            fun requests() = f.requests.filter { it.second[1].jsonPrimitive.content.startsWith("connections-verify-") }
            fun authors(frame: JsonArray) = frame[2].jsonObject.getValue("authors").jsonArray.map { it.jsonPrimitive.content }
            suspend fun finishRowRequests() {
                f.held.clear()
                for ((url, frame) in requests()) f.sockets.getValue(url).send("""["EOSE",${frame[1]}]""")
                withTimeout(3_000) { (owner.children.toList() - existingJobs).joinAll() }
            }
            try {
                vm.requestVisibleRows(setOf(a, b, known))
                f.until { requests().size == indexes.size }
                repeat(8) {
                    vm.requestVisibleRows(setOf(known))
                    vm.requestVisibleRows(setOf(b, a, known))
                }
                vm.requestVisibleRows(setOf(b, c))
                f.until { requests().count { c in authors(it.second) } == indexes.size }
                finishRowRequests()
                for (url in indexes) {
                    val pages = requests().filter { it.first == url }
                    val counts = pages.flatMap { authors(it.second) }.groupingBy { it }.eachCount()
                    assertEquals("Only entering, unresolved authors need another request at $url (${pages.size} REQs)",
                        mapOf(a to 1, b to 1, c to 1), counts)
                }
                // Retry refreshes the subject and the still-visible missing author once. B is already resident.
                f.store.updateFollows(b, emptySet(), 2)
                val beforeRetry = requests().size
                vm.retry()
                f.until { requests().size == beforeRetry + 2 * indexes.size }
                for (url in indexes) {
                    val retry = requests().drop(beforeRetry).filter { it.first == url }
                    assertEquals(listOf(listOf(known), listOf(c)), retry.map { authors(it.second) })
                }
            } finally {
                vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
                (field(pipeline, "pipelineScope") as CoroutineScope).cancel()
                (field(resolver, "scope") as CoroutineScope).cancel()
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun `cancelling pagination closes each sent page and releases both registrations`() = runBlocking {
        Fixture().use { f ->
            val urls = listOf("wss://page-a.test", "wss://page-b.test")
            for (url in urls) prepare(f, url)
            val filter = buildJsonObject { put("kinds", buildJsonArray { add(1) }) }
            val pages = launch {
                f.pool.fetchPaginatedEvents(urls, filter, "held-page") { _, _ ->
                    fail("A cancelled page must not report completion")
                }
            }
            f.until { f.requests.size == urls.size }
            val sent = f.requests.map { (url, frame) -> url to frame[1].jsonPrimitive.content }
            pages.cancelAndJoin()
            // WebSocket frames are ordered. A later REQ on each socket lets us
            // inspect every preceding CLOSE without a sleep or a negative timeout.
            for (url in urls) assertTrue(f.pool.sendToRelay(url, """["REQ","after-cancel",{"kinds":[1]}]"""))
            f.until { f.requests.size == 2 * urls.size }
            assertEquals(sent.sortedBy { it.first }, f.closes.sortedBy { it.first })
            for ((url, id) in sent) assertNull(connection(f, url).requests.request(id))
            assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
        }
    }

    @Test fun `monitor EOSE may finish an empty refresh but CLOSED never does`() = runBlocking {
        Fixture(monitorRelay = true).use { f ->
            val url = RelayPool.RELAY_MONITOR_URL
            assertTrue(f.pool.fetchRelayMonitors())
            f.closed += url
            assertFalse(f.pool.fetchRelayMonitors())
            assertEquals(listOf(url, url), f.requests.map { it.first })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `monitor timeout leaves the next launch eligible`() = runBlocking {
        Fixture(monitorRelay = true).use { f ->
            val url = RelayPool.RELAY_MONITOR_URL
            prepare(f, url)
            val dispatcher = StandardTestDispatcher()
            val refresh = async(dispatcher) { f.pool.fetchRelayMonitors() }
            dispatcher.scheduler.runCurrent()
            f.until { f.requests.size == 1 }
            dispatcher.scheduler.advanceTimeBy(30_001)
            dispatcher.scheduler.runCurrent()
            assertTrue(refresh.isCompleted)
            assertFalse(refresh.await())
            f.until { f.closes.size == 1 }
            assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
            f.held.clear()
            assertTrue(f.pool.fetchRelayMonitors())
        }
    }

    @Test fun `monitor partial EOSE frame followed by a closed socket cannot certify a refresh`() = runBlocking {
        Fixture(monitorRelay = true).use { f ->
            val url = RelayPool.RELAY_MONITOR_URL
            prepare(f, url)
            val refresh = async { f.pool.fetchRelayMonitors() }
            f.until { f.requests.size == 1 }
            val id = f.requests.single().second[1].jsonPrimitive.content
            throughListener(f, url, """["EOSE","$id"""")
            assertTrue(f.sockets.getValue(url).close(1000, "done"))
            assertEquals(false, withTimeoutOrNull(3_000) { refresh.await() })
        }
    }

    @Test fun `monitor full page EOSE cannot cover a skipped next request`() = runBlocking {
        Fixture(monitorRelay = true).use { f ->
            val url = RelayPool.RELAY_MONITOR_URL
            prepare(f, url)
            val refresh = async { f.pool.fetchRelayMonitors() }
            f.until { f.requests.size == 1 }
            val id = f.requests.single().second[1].jsonPrimitive.content
            // Model a full page without forging any events from the pinned monitor.
            val state = requireNotNull((field(f.pool, "_activePages") as Map<*, *>)[id])
            (field(state, "eventCount") as AtomicInteger).set(450)
            assertTrue(f.pool.sendToRelay(url, """["REQ","other",{"kinds":[1]}]"""))
            f.until { f.requests.size == 2 }
            throughListener(f, url, """["CLOSED","other","rate-limited: bandwidth budget"]""", """["EOSE","$id"]""")
            assertTrue(f.pool.isRateLimited(url))
            assertFalse(refresh.await())
            assertFalse(f.pool.fetchRelayMonitors())
            assertEquals(2, f.requests.size)
        }
    }

    private fun Fixture.useDirectory(monitor: String, vararg transports: String) {
        check(transports.all { it.endsWith(".test") })
        fun replace(name: String, value: Any) =
            pool.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(pool, value)
        replace("DIRECTORY_MONITOR_PUBKEYS", setOf(monitor))
        replace("DIRECTORY_TRANSPORT_RELAYS", transports.toList())
    }

    @Test fun `discovery empty results allow another entry and a useful complete transport earns freshness`() = runBlocking {
        Fixture().use { f ->
            val crypto = ZapCryptoTestFixture()
            val source = "wss://source.test"
            val known = "wss://known.test"
            f.useDirectory(crypto.sender.pubkey, source, "wss://other.test")
            val tags = listOf(listOf("d", known))
            val report = crypto.signedEvent(crypto.sender, 30166, tags, "")
            f.remote[source] = listOf(crypto.signedEvent(crypto.attacker, 30166, tags, ""),
                report.copy(sig = "00".repeat(64)), crypto.signedEvent(crypto.sender, 30166, emptyList(), ""))
            f.pool.ensureDirectoryFresh()
            assertTrue(f.pool.directoryFlow.value.isEmpty())
            assertEquals(0L, field(f.pool, "lastDirectoryBuildAt"))
            f.remote[source] = listOf(report)
            f.pool.ensureDirectoryFresh()
            assertEquals(setOf(known), f.pool.directoryFlow.value.keys)
            assertTrue(field(f.pool, "lastDirectoryBuildAt") as Long > 0L)
            val sent = f.requests.size
            f.pool.ensureDirectoryFresh()
            assertEquals(sent, f.requests.size)
            assertEquals(0, f.store.relayMonitorCount())
        }
    }

    @Test fun `discovery completed empty sibling cannot certify a partial source`() = runBlocking {
        Fixture().use { f ->
            val crypto = ZapCryptoTestFixture()
            val source = "wss://partial.test"
            val known = "wss://known.test"
            f.useDirectory(crypto.sender.pubkey, source, "wss://empty.test")
            f.held += source
            val build = async { f.pool.ensureDirectoryFresh() }
            f.until { f.requests.size == 2 }
            val id = f.requests.single { it.first == source }.second[1].jsonPrimitive.content
            val report = crypto.signedEvent(crypto.sender, 30166, listOf(listOf("d", known)), "")
            val peer = f.sockets.getValue(source)
            assertTrue(peer.send("""["EVENT","$id",${NostrJson.encodeToString(report)}]"""))
            assertTrue(peer.close(1000, "done"))
            withTimeout(3_000) { build.await() }
            assertEquals(setOf(known), f.pool.directoryFlow.value.keys)
            assertEquals(0L, field(f.pool, "lastDirectoryBuildAt"))
        }
    }

    @Test fun `discovery only a matching CLOSED ends the wait and a refused next page keeps partial rows`() = runBlocking {
        Fixture().use { f ->
            val crypto = ZapCryptoTestFixture()
            val source = "wss://refusal.test"
            val known = "wss://known.test"
            f.useDirectory(crypto.sender.pubkey, source)
            f.held += source
            val build = async { f.pool.ensureDirectoryFresh() }
            try {
                f.until { f.requests.size == 1 }
                val id = f.requests.single().second[1].jsonPrimitive.content
                val peer = f.sockets.getValue(source)
                val report = crypto.signedEvent(crypto.sender, 30166, listOf(listOf("d", known)), "")
                assertTrue(peer.send("""["CLOSED","unknown","restricted: other"]"""))
                assertTrue(peer.send("""["EVENT","$id",${NostrJson.encodeToString(report)}]"""))
                assertTrue(peer.send("""["EOSE","$id"]"""))
                f.until { f.requests.size == 2 }
                val next = f.requests.last().second[1].jsonPrimitive.content
                assertTrue(peer.send("""["CLOSED","$next","restricted: fixture"]"""))
                assertEquals(Unit, withTimeoutOrNull(3_000) { build.await() })
                assertFalse(f.pool.directoryBuilding.value)
                assertEquals(setOf(known), f.pool.directoryFlow.value.keys)
                assertEquals(0L, field(f.pool, "lastDirectoryBuildAt"))
            } finally { build.cancelAndJoin() }
        }
    }

    @Test fun `page diagnostics distinguish operations without printing identifiers`() {
        assertEquals("prof-gap", pageRequestFamily("prof-gap-0123abcd"))
        assertEquals("prof", pageRequestFamily("prof-deadbeef"))
        assertEquals("prof-fb", pageRequestFamily("prof-fb"))
        assertEquals("notif-poll-hist", pageRequestFamily("notif-poll-hist"))
        assertEquals("notif-hist", pageRequestFamily("notif-hist"))
        assertEquals("connections-verify", pageRequestFamily("connections-verify"))
        assertEquals("other", pageRequestFamily("arbitrary-identifier"))
    }

    @Test fun `page ends without EOSE when its connection is closed locally`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-close.test"
            prepare(f, url)
            val page = async { f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject {}, "prof") }
            f.until { f.requests.size == 1 }
            connection(f, url).close()
            assertEquals(PaginatedFetchResult(0, 1, 0, url, 0, false), withTimeoutOrNull(3_000) { page.await().single() })
            assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
        }
    }

    @Test fun `peer close ends an active page without EOSE and completes the handshake`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-remote.test"
            prepare(f, url)
            val page = async { f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject {}, "prof") }
            f.until { f.requests.size == 1 }
            assertTrue(f.sockets.getValue(url).close(1000, "server done"))
            assertEquals(PaginatedFetchResult(0, 1, 0, url, 0, false), withTimeoutOrNull(3_000) { page.await().single() })
            f.until { f.active.get() == 0 }
        }
    }

    @Test fun `socket failure preserves a partial page without EOSE credit`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-hangup.test"
            prepare(f, url)
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "partial")
            val page = async {
                f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject { put("kinds", buildJsonArray { add(1) }) }, "notif-hist")
            }
            f.until { f.requests.size == 1 }
            val id = f.requests.single().second[1].jsonPrimitive.content
            throughListener(f, url, """["EVENT","$id",${NostrJson.encodeToString(event)}]""")
            // Break the transport underneath the reader, without calling RelayConnection.close().
            (field(connection(f, url), "ws") as WebSocket).cancel()
            val result = withTimeoutOrNull(3_000) { page.await().single() }
            assertEquals(PaginatedFetchResult(1, 1, event.createdAt, url, 0, false), result)
            assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
        }
    }

    @Test fun `closing a replaced socket releases only its own page`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-replaced.test"
            prepare(f, url)
            val old = connection(f, url)
            val original = async { f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject {}, "old") }
            f.until { f.requests.size == 1 }
            // Model a new owner installed before the old reader finishes draining.
            val pooled = field(field(f.pool, "connectionRegistry"), "pooled") as MutableMap<*, *>
            assertSame(old, pooled.remove(url))
            try {
                prepare(f, url)
                f.until { f.opens[url]?.get() == 2 && connection(f, url).isConnected }
                val next = async { f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject {}, "new") }
                f.until { f.requests.size == 2 }
                val id = f.requests.last().second[1].jsonPrimitive.content
                old.close()
                assertEquals(0, withTimeoutOrNull(3_000) { original.await().single().completedPages })
                assertFalse(next.isCompleted)
                throughListener(f, url, """["EOSE","$id"]""")
                assertEquals(1, withTimeout(3_000) { next.await().single().completedPages })
            } finally {
                old.close()
            }
        }
    }

    @Test fun `late event after page cancellation cannot change the page or enter the store`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-late.test"
            prepare(f, url)
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "late")
            val page = launch {
                f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject { put("kinds", buildJsonArray { add(1) }) }, "held")
            }
            f.until { f.requests.size == 1 }
            val id = f.requests.single().second[1].jsonPrimitive.content
            val state = requireNotNull((field(f.pool, "_activePages") as Map<*, *>)[id])
            page.cancelAndJoin()
            throughListener(f, url, """["EVENT","$id",${NostrJson.encodeToString(event)}]""")
            assertEquals(0, (field(state, "eventCount") as AtomicInteger).get())
            assertNull(f.store.getNostrEvent(event.id))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `EOSE and deadline close the page after sampling received events`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-totals.test"
            prepare(f, url)
            val dispatcher = StandardTestDispatcher()
            val crypto = ZapCryptoTestFixture()
            for (end in listOf("eose", "deadline")) {
                val event = crypto.signedEvent(crypto.sender, 1, emptyList(), end)
                val counts = mutableListOf<Pair<Int, Int>>()
                val page = async(dispatcher) {
                    f.pool.fetchPaginatedEvents(listOf(url), buildJsonObject { put("kinds", buildJsonArray { add(1) }) },
                        end, timeoutMs = 10_000) { number, count -> counts += number to count }
                }
                dispatcher.scheduler.runCurrent()
                f.until { f.requests.any { it.second[1].jsonPrimitive.content.startsWith("$end-") } }
                val id = f.requests.last().second[1].jsonPrimitive.content
                throughListener(f, url, """["EVENT","$id",${NostrJson.encodeToString(event)}]""")
                if (end == "eose") throughListener(f, url, """["EOSE","$id"]""")
                else dispatcher.scheduler.advanceTimeBy(10_001)
                dispatcher.scheduler.runCurrent()
                assertTrue(page.isCompleted)
                val completed = if (end == "eose") 1 else 0
                assertEquals(PaginatedFetchResult(1, 1, event.createdAt, url, completed, end == "eose"), page.await().single())
                assertEquals(listOf(1 to 1), counts)
                f.until { (url to id) in f.closes }
                assertEquals(1, f.closes.count { it == url to id })
                assertNull(connection(f, url).requests.request(id))
                assertTrue((field(f.pool, "_activePages") as Map<*, *>).isEmpty())
            }
        }
    }

    @Test fun `leaving a shared profile load keeps its page for the remaining reader`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://page-profile.test"
            prepare(f, url)
            @Suppress("UNCHECKED_CAST")
            (field(f.monitor, "_state") as MutableStateFlow<NetworkState>).value = NetworkState.ONLINE
            val crypto = ZapCryptoTestFixture()
            val routes = crypto.signedEvent(crypto.sender, 10002, listOf(listOf("r", url, "write")), "")
            f.store.insert(routes.toNostrEvent(url))
            val resolver = ProfileResolver(f.store, Lazy { f.pool })
            val profile = ProfilePipeline(f.pool, f.store, UserRepository(f.store, resolver),
                f.preferences, f.capabilities, f.monitor, PrimalCacheClient(f.transport.primal))
            try {
                val leaving = launch { profile.loadProfile(routes.pubkey, false, AnchorPolicy.NONE) }
                f.until { f.requests.size == 1 }
                val id = f.requests.single().second[1].jsonPrimitive.content
                val remaining = async(start = CoroutineStart.UNDISPATCHED) {
                    profile.loadProfile(routes.pubkey, false, AnchorPolicy.NONE)
                }
                leaving.cancelAndJoin()
                assertTrue(remaining.isActive)
                assertNotNull(connection(f, url).requests.request(id))
                throughListener(f, url, """["EOSE","$id"]""")
                withTimeout(3_000) { remaining.await() }
                f.until { (url to id) in f.closes }
                assertEquals(1, f.requests.size)
                assertEquals(listOf(url to id), f.closes.toList())
            } finally {
                (field(profile, "pipelineScope") as CoroutineScope).cancel()
                resolver.clear()
            }
        }
    }

    @Test fun `persistent EOSE stays open and page EOSE remains owned by pagination`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-controls.test"
            prepare(f, url)
            val liveEose = CompletableDeferred<Unit>()
            val live = f.subscription.subscribe(listOf(url), NostrFilter(kinds = listOf(1)),
                onevent = {}, oneose = { if (it) liveEose.complete(Unit) })
            try {
                f.until { f.requests.size == 1 }
                val liveId = f.requests.single().second[1].jsonPrimitive.content
                assertTrue(f.sockets.getValue(url).send("""["EOSE","$liveId"]"""))
                withTimeout(2_000) { liveEose.await() }
                val page = async { f.pool.fetchPaginatedEvents(listOf(url),
                    buildJsonObject { put("kinds", buildJsonArray { add(10002) }) },
                    subIdPrefix = "profile-relays", maxPages = 1) }
                f.until { f.requests.size == 2 }
                val pageId = f.requests.last().second[1].jsonPrimitive.content
                assertTrue(f.sockets.getValue(url).send("""["EOSE","$pageId"]"""))
                assertEquals(1, withTimeout(2_000) { page.await() }.single().totalPages)
                f.until { (url to pageId) in f.closes }
                assertEquals(1, f.closes.count { it == url to pageId })
                assertFalse((url to liveId) in f.closes)
                assertTrue(liveId in f.subscription.activeSubIds())
            } finally { live.close() }
        }
    }

    @Test fun `overlapping reference hints reach a shared unpooled relay in one request`() = runBlocking {
        Fixture().use { f ->
            val shared = "wss://shared-ref.test"
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                f.pool.fetchEventById(a, listOf(shared, "wss://left-ref.test"))
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                f.pool.fetchEventById(b, listOf(shared, "wss://right-ref.test"))
            }
            try {
                f.until { f.requests.any { it.first == shared } }
                val req = f.requests.first { it.first == shared }.second
                assertEquals(setOf(a, b), req[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content }.toSet())
                withTimeout(3_000) { awaitAll(first, second) }
                val pairs = f.requests.flatMap { (url, frame) -> frame[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content to url } }
                assertEquals(setOf(a to shared, a to "wss://left-ref.test", b to shared, b to "wss://right-ref.test"), pairs.toSet())
                assertEquals(4, pairs.size)
                assertEquals(3, f.requests.size)
            } finally { first.cancel(); second.cancel() }
        }
    }

    @Test fun `ready reference finishes before an unrelated held relay completes`() = runBlocking {
        Fixture().use { f ->
            val slow = "wss://slow-ref.test"
            val ready = "wss://ready-ref.test"
            prepare(f, slow)
            prepare(f, ready)
            f.held.remove(ready)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                f.pool.fetchEventById("a".repeat(64), listOf(slow))
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                f.pool.fetchEventById("b".repeat(64), listOf(ready))
            }
            try {
                withTimeout(2_000) { second.await() }
                assertFalse("unrelated slow relay still has not completed", first.isCompleted)
                val slowReq = f.requests.single { it.first == slow }.second
                release(f, slow, slowReq[1].jsonPrimitive.content)
                withTimeout(2_000) { first.await() }
            } finally { first.cancel(); second.cancel() }
        }
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private suspend fun referenceWindow(f: Fixture, batches: List<EventIdFetchBatch>): Unit =
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn { continuation ->
            RelayPool::class.java.getDeclaredMethod(
                "fetchCoalescedEventReferences", List::class.java, kotlin.jvm.functions.Function2::class.java,
                kotlin.coroutines.Continuation::class.java,
            ).apply { isAccessible = true }.invoke(f.pool, batches, { _: Int, _: Throwable? -> Unit }, continuation)
        }

    @Test fun `reference group awaits every destination before completing`() = runBlocking {
        Fixture().use { f ->
            val ready = "wss://ready-all.test"
            val held = "wss://held-all.test"
            prepare(f, ready); prepare(f, held)
            f.held.remove(ready)
            val lookup = async { f.pool.fetchEventById("a".repeat(64), listOf(ready, held)) }
            try {
                f.until { f.requests.size == 2 }
                delay(350) // The ready relay has EOSE and the processor settle interval has elapsed.
                assertFalse("one relay's EOSE must not finish the original group", lookup.isCompleted)
                release(f, held, f.requests.single { it.first == held }.second[1].jsonPrimitive.content)
                withTimeout(2_000) { lookup.await() }
            } finally { lookup.cancel() }
        }
    }

    @Test fun `merged reference relay chunks stay bounded and use one unpooled socket`() = runBlocking {
        Fixture().use { f ->
            val shared = "wss://many-shared.test"
            val expected = (1..120).associate { n ->
                n.toString(16).padStart(64, '0') to listOf(shared, "wss://group-${(n - 1) / 40}.test")
            }
            val lookups = expected.map { (id, hints) ->
                async(start = CoroutineStart.UNDISPATCHED) { f.pool.fetchEventById(id, hints) }
            }
            try {
                withTimeout(5_000) { lookups.awaitAll() }
                val sharedRequests = f.requests.filter { it.first == shared }
                assertEquals(3, sharedRequests.size)
                assertEquals(1, f.opens[shared]?.get())
                val actual = f.requests.flatMap { (url, frame) ->
                    val filter = frame[2].jsonObject
                    assertEquals(EVENT_REFERENCE_FETCH_KINDS.toSet(), filter.getValue("kinds").jsonArray.map { it.jsonPrimitive.int }.toSet())
                    val ids = filter.getValue("ids").jsonArray
                    assertTrue(ids.size in 1..MAX_EVENT_IDS_PER_REQ)
                    ids.map { it.jsonPrimitive.content to url }
                }
                assertEquals(expected.flatMap { (id, urls) -> urls.map { id to it } }.toSet(), actual.toSet())
                assertEquals(240, actual.size)
                assertEquals(6, f.requests.size)
                assertTrue("existing four-connection budget", f.peak.get() <= 4)
            } finally { lookups.forEach { it.cancel() } }
        }
    }

    @Test fun `cancelled reference window removes every queued chunk before releasing a slot`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://reference-cancel.test"
            exhaust(f, url)
            tokens(f, url).set(1)
            val batches = (0..2).map { group ->
                val blocked = "wss://blocked-$group.test"
                f.pool.onBlockedRelaysChanged(f.pool.getBlockedUrls() + blocked)
                EventIdFetchBatch((1..40).map { (group * 40 + it).toString(16).padStart(64, '0') }, listOf(url, blocked))
            }
            val window = async { referenceWindow(f, batches) }
            f.until { f.requests.size == 6 && queued(f, url).size == 2 }
            send(f, url, "hint-batch-unrelated")
            tokens(f, url).set(1)
            window.cancelAndJoin()
            f.until { f.requests.size == 7 }
            assertEquals("hint-batch-unrelated", f.requests.last().second[1].jsonPrimitive.content)
            assertTrue(queued(f, url).isEmpty())
            assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
            assertEquals(6, count(f, url).get()) // Five held requests plus the unrelated request.
        }
    }

    @Test fun `filtered hints fall back once and await fallback EOSE without a second admission`() = runBlocking {
        Fixture().use { f ->
            val blocked = "wss://blocked-hint.test"
            val fallback = "wss://fallback-ref.test"
            val id = "a".repeat(64)
            prepare(f, fallback)
            f.pool.onBlockedRelaysChanged(setOf(blocked))
            val lookup = async { f.pool.fetchEventById(id, listOf(blocked)) }
            try {
                f.until { f.requests.size == 1 }
                val monitors = field(f.pool, "eventFetchInFlight") as Map<*, *>
                val originalMonitor = requireNotNull(monitors[id])
                assertEquals(fallback, f.requests.single().first)
                assertEquals(listOf(id), f.requests.single().second[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content })
                delay(350)
                assertFalse(lookup.isCompleted)
                release(f, fallback, f.requests.single().second[1].jsonPrimitive.content)
                withTimeout(2_000) { lookup.await() }
                assertSame(originalMonitor, monitors[id])
                assertEquals(1, f.requests.size)
                assertTrue((field(f.pool, "bridgeEventFetchAttempted") as Map<*, *>).isEmpty())
            } finally { lookup.cancel() }
        }
    }

    @Test fun `hinted IDs do not carry fallback only IDs onto the active feed relay`() = runBlocking {
        Fixture().use { f ->
            val feed = "wss://active-ref.test"
            val other = "wss://other-ref.test"
            val blocked = "wss://blocked-ref.test"
            prepare(f, feed); prepare(f, other)
            f.held.clear()
            f.pool.activeSingleRelayFeedUrl = feed
            f.pool.onBlockedRelaysChanged(setOf(blocked))
            val a = "a".repeat(64); val b = "b".repeat(64)
            val first = async(start = CoroutineStart.UNDISPATCHED) { f.pool.fetchEventById(a, listOf(feed)) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { f.pool.fetchEventById(b, listOf(blocked)) }
            withTimeout(3_000) { awaitAll(first, second) }
            val pairs = f.requests.flatMap { (url, frame) -> frame[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content to url } }
            assertEquals(setOf(a to feed, b to other), pairs.toSet())
            assertEquals(2, pairs.size)
        }
    }

    @Test fun `ordinary duplicate skips dispatch while explicit retry retains the existing monitor`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://dedup-ref.test"
            prepare(f, url); f.held.clear()
            val id = "a".repeat(64)
            f.pool.fetchEventById(id, listOf(url))
            val monitors = field(f.pool, "eventFetchInFlight") as Map<*, *>
            val originalMonitor = requireNotNull(monitors[id])
            f.pool.fetchEventById(id, listOf(url))
            assertEquals(1, f.requests.size)
            assertSame(originalMonitor, monitors[id])
            f.pool.fetchEventById(id, listOf(url), bypassDedup = true)
            assertEquals(2, f.requests.size)
            assertSame(originalMonitor, monitors[id])
        }
    }

    @Test fun `timeline repair delivers signed event with one request`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://repair-ref.test"
            f.processor.start()
            val crypto = ZapCryptoTestFixture()
            val event = crypto.signedEvent(crypto.sender, 1, emptyList(), "reference repair control")
            f.remote[url] = listOf(event)
            prepare(f, url); f.held.clear()
            withTimeout(3_000) { f.pool.fetchTimelineEventsByIds(listOf(event.id), listOf(url)) }
            assertEquals(event.content, f.store.getNostrEvent(event.id)?.content)
            assertEquals(1, f.requests.size)
        }
    }

    @Test fun `held ephemeral reference chunks are tracked until completion or cancellation`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://tracked-ephemeral.test"
            f.held += url
            for ((pass, cancel) in listOf(false, true).withIndex()) {
                val batches = (0..1).map { group ->
                    EventIdFetchBatch((1..35).map { (pass * 100 + group * 35 + it).toString(16).padStart(64, '0') }, listOf(url))
                }
                val baseline = f.pool.activeOneShotCount()
                val window = async { referenceWindow(f, batches) }
                try {
                    f.until { f.requests.size == (pass + 1) * 2 }
                    assertEquals(baseline + 2, f.pool.activeOneShotCount())
                    if (cancel) window.cancelAndJoin() else {
                        f.requests.takeLast(2).forEach { (_, frame) ->
                            f.sockets.getValue(url).send("""["EOSE",${frame[1]}]""")
                        }
                        withTimeout(2_000) { window.await() }
                    }
                    assertEquals(baseline, f.pool.activeOneShotCount())
                    assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
                } finally { window.cancelAndJoin() }
            }
        }
    }

    @Test fun `reference completion waits for all chunks on its relay`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://chunk-completion.test"
            prepare(f, url)
            val batches = (0..2).map { group ->
                EventIdFetchBatch((1..40).map { (group * 40 + it).toString(16).padStart(64, '0') }, listOf(url))
            }
            val window = async { referenceWindow(f, batches) }
            try {
                f.until { f.requests.size == 3 }
                val subIds = f.requests.map { it.second[1].jsonPrimitive.content }
                subIds.take(2).forEach { release(f, url, it) }
                delay(350)
                assertFalse(window.isCompleted)
                release(f, url, subIds.last())
                withTimeout(2_000) { window.await() }
                assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
            } finally { window.cancel() }
        }
    }

    @Test fun `empty hint miss keeps the scheduled single bridge attempt`() = runBlocking {
        Fixture(bridgeLoopback = true).use { f ->
            val url = "wss://broadcast-miss.test"
            prepare(f, url)
            val id = "a".repeat(64)
            withTimeout(1_000) { f.pool.fetchEventById(id, emptyList()) }
            f.until { f.requests.any { isBridgeFallbackRelay(it.first) } }
            val bridgeRequests = f.requests.filter { isBridgeFallbackRelay(it.first) }
            assertEquals(1, bridgeRequests.size)
            assertEquals(listOf(id), bridgeRequests.single().second[2].jsonObject.getValue("ids").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(setOf(id), (field(f.pool, "bridgeEventFetchAttempted") as Map<*, *>).keys)
            assertEquals(1, (field(f.pool, "eventFetchInFlight") as Map<*, *>).size)
        }
    }

    @Test fun `empty hints retain immediate broadcast completion without awaiting relay EOSE`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://empty-ref.test"
            prepare(f, url)
            withTimeout(1_000) { f.pool.fetchEventById("a".repeat(64), emptyList()) }
            f.until { f.requests.size == 1 }
            assertTrue(f.requests.single().second[1].jsonPrimitive.content.startsWith("batch-events-"))
            assertTrue(f.pool.oneShotEoseCallbacks.isEmpty())
            assertEquals(1, (field(f.pool, "eventFetchInFlight") as Map<*, *>).size)
        }
    }

    @Test fun `cancelling queued profile chunks spends available token only on unrelated work`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-cancel-token.test"
            exhaust(f, url)
            val phase = async { profilePhase(f, url, (1..201).map { it.toString(16).padStart(64, '0') }) }
            f.until { queued(f, url).size == 3 }
            send(f, url, "hint-batch-unrelated")
            tokens(f, url).set(1)
            phase.cancelAndJoin()
            f.until { f.requests.size == 6 }
            assertEquals("hint-batch-unrelated", f.requests.last().second[1].jsonPrimitive.content)
            assertTrue(queued(f, url).isEmpty())
            assertTrue(f.pool.oneShotEoseCallbacks.keys.none { it.startsWith("hint-profiles-") })
        }
    }

    @Test fun `cancelling inflight profile chunk cannot flush its queued siblings`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-cancel-mixed.test"
            exhaust(f, url)
            tokens(f, url).set(1)
            val phase = async { profilePhase(f, url, (1..201).map { it.toString(16).padStart(64, '0') }) }
            f.until { f.requests.size == 6 && queued(f, url).size == 2 }
            tokens(f, url).set(1)
            phase.cancelAndJoin()
            assertEquals("cancelled sibling must not spend a token", 1, tokens(f, url).get())
            assertTrue(queued(f, url).isEmpty())
            assertTrue(f.pool.oneShotEoseCallbacks.keys.none { it.startsWith("hint-profiles-") })
            assertEquals("only the original five plus one started chunk", 6, f.requests.size)
            assertEquals("started chunk releases its slot", 5, count(f, url).get())
        }
    }

    @Test fun `profile phase awaits every chunk and preserves metadata kinds`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-phase.test"
            prepare(f, url)
            val authors = (1..201).map { it.toString(16).padStart(64, '0') }
            val phase = async { profilePhase(f, url, authors) }
            f.until { f.requests.size == 3 }
            f.requests.forEach { (_, req) ->
                assertEquals(listOf(0, 10002), req[2].jsonObject.getValue("kinds").jsonArray.map { it.jsonPrimitive.int })
                assertTrue(req[2].jsonObject.getValue("authors").jsonArray.size <= 100)
            }
            val ids = f.requests.map { it.second[1].jsonPrimitive.content }
            release(f, url, ids[0]); release(f, url, ids[1])
            assertTrue("remaining chunk still owns the phase", phase.isActive)
            release(f, url, ids[2])
            withTimeout(2_000) { phase.await() }
            assertTrue(ids.none(f.pool.oneShotEoseCallbacks::containsKey))
        }
    }

    @Test fun `cancelled profile phase removes all queued chunks and callbacks`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://profile-cancel.test"
            exhaust(f, url)
            val phase = async { profilePhase(f, url, (1..201).map { it.toString(16).padStart(64, '0') }) }
            f.until { queued(f, url).size == 3 }
            phase.cancelAndJoin()
            assertTrue(queued(f, url).isEmpty())
            assertTrue(f.pool.oneShotEoseCallbacks.keys.none { it.startsWith("hint-profiles-") })
            assertEquals(5, f.requests.size)
        }
    }

    @Test fun `profile hints sharing an unpooled relay send all authors once on one socket`() = runBlocking {
        Fixture().use { f ->
            val shared = "wss://shared.test"
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            f.pool.fetchProfilesFromHints(mapOf(
                a to listOf(shared, "wss://a.test"),
                b to listOf(shared, "wss://b.test"),
            ))
            f.until { f.requests.any { it.first == shared } }
            val sharedReq = f.requests.first { it.first == shared }.second
            assertEquals(setOf(a, b), sharedReq[2].jsonObject.getValue("authors").jsonArray.map { it.jsonPrimitive.content }.toSet())
            f.until { f.requests.map { it.first }.toSet().size == 3 && f.active.get() == 0 }
            assertEquals(3, f.requests.size)
            assertEquals(listOf(0), sharedReq[2].jsonObject.getValue("kinds").jsonArray.map { it.jsonPrimitive.int })
            val pairs = f.requests.flatMap { (url, req) -> req[2].jsonObject.getValue("authors").jsonArray.map { it.jsonPrimitive.content to url } }
            assertEquals(setOf(a to shared, a to "wss://a.test", b to shared, b to "wss://b.test"), pairs.toSet())
            assertEquals(4, pairs.size)
        }
    }

    @Test fun `large hinted profile pass preserves every author in bounded requests on one ephemeral socket`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://large-profile.test"
            val authors = (1..201).map { it.toString(16).padStart(64, '0') }
            f.pool.fetchProfilesFromHints(authors.associateWith { listOf(url) })
            f.until { f.requests.isNotEmpty() }
            assertTrue("existing 100-author batch bound applies to each wire filter",
                f.requests.all { it.second[2].jsonObject.getValue("authors").jsonArray.size <= 100 })
            f.until { f.requests.size == 3 && f.active.get() == 0 }
            assertEquals(listOf(100, 100, 1), f.requests.map { it.second[2].jsonObject.getValue("authors").jsonArray.size })
            assertEquals(authors, f.requests.flatMap { it.second[2].jsonObject.getValue("authors").jsonArray.map { value -> value.jsonPrimitive.content } })
            assertEquals(3, f.requests.map { it.second[1].jsonPrimitive.content }.distinct().size)
            assertEquals(1, f.peak.get())
        }
    }

    @Test fun `EOSE drain cannot spend tokens that queued requests never acquired`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            send(f, url, "hint-batch-0")
            freezeRefill(f, url)
            repeat(7) { send(f, url, "hint-batch-${it + 1}") }
            f.until { f.requests.size >= 5 }
            assertEquals(5, f.requests.size)
            release(f, url, "hint-batch-0")
            delay(150) // Reader has time to observe any incorrectly drained requests.
            assertEquals("EOSE must not bypass the exhausted token bucket", 5, f.requests.size)
        }
    }

    @Test fun `token refill wakes queued work with no remaining in flight request`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            send(f, url, "hint-batch-0")
            freezeRefill(f, url)
            repeat(4) { send(f, url, "hint-batch-${it + 1}") }
            f.until { f.requests.size == 5 }
            repeat(5) { release(f, url, "hint-batch-$it") }
            (field(limiter(f, url), "lastRefill") as java.util.concurrent.atomic.AtomicLong).set((System.nanoTime() / 1_000_000))
            send(f, url, "hint-batch-later")
            withTimeout(2_500) { f.until { f.requests.size == 6 } }
            assertEquals("hint-batch-later", f.requests.last().second[1].jsonPrimitive.content)
        }
    }

    @Test fun `cooldown end wakes queued work without another EOSE`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            send(f, url, "hint-batch-first")
            f.until { f.requests.size == 1 }
            release(f, url, "hint-batch-first")
            (field(limiter(f, url), "cooldownUntil") as java.util.concurrent.atomic.AtomicLong).set((System.nanoTime() / 1_000_000) + 250)
            send(f, url, "hint-batch-after-cooldown")
            withTimeout(2_000) { f.until { f.requests.size == 2 } }
        }
    }

    private fun drain(f: Fixture, url: String) {
        RelayPool::class.java.getDeclaredMethod("flushRelayQueue", RelayConnection::class.java)
            .apply { isAccessible = true }.invoke(f.pool, connection(f, url))
    }
    private fun tokens(f: Fixture, url: String) = field(limiter(f, url), "tokens") as AtomicInteger
    private fun count(f: Fixture, url: String) = (field(f.pool, "relayOneShotCount") as Map<*, *>)[url] as AtomicInteger
    private fun queued(f: Fixture, url: String) =
        ((field(f.pool, "relayReqQueue") as Map<*, *>)[url] as? Collection<*>)?.toList().orEmpty()
    private fun wakes(f: Fixture) = field(f.pool, "relayQueueWakes") as Map<*, *>
    private suspend fun exhaust(f: Fixture, url: String) {
        prepare(f, url)
        send(f, url, "hint-batch-0")
        freezeRefill(f, url)
        repeat(4) { send(f, url, "hint-batch-${it + 1}") }
        f.until { f.requests.count { it.first == url } == 5 }
    }

    @Test fun `explicit inbox lookup gets the next token without displacing queued lookups`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://inbox-lists.test"
            exhaust(f, url)
            send(f, url, "hint-batch-older")
            send(f, url, "hint-batch-newer")
            val id = INBOX_SUB_PREFIX + "load"
            val request = threadRequest(id, NostrFilter(kinds = listOf(10050), authors = listOf("a".repeat(64)), limit = 1))
            val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url), request, 5_000) }
            try {
                f.until { queued(f, url).size == 3 }
                assertEquals(5, f.requests.size)
                tokens(f, url).set(1)
                drain(f, url)
                f.until { f.requests.size == 6 }
                assertEquals(id, f.requests.last().second[1].jsonPrimitive.content)
                release(f, url, id)
                assertEquals(OneShotOutcome.EOSE, lookup.await()[url])
                assertEquals(0, tokens(f, url).get())
                assertEquals(2, queued(f, url).size)
                tokens(f, url).set(2)
                drain(f, url)
                f.until { f.requests.size == 8 }
                assertEquals(listOf("hint-batch-older", "hint-batch-newer"),
                    f.requests.takeLast(2).map { it.second[1].jsonPrimitive.content })
            } finally { lookup.cancelAndJoin() }
        }
    }

    @Test fun `cancelled inbox lookup leaves the next token for existing work`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://inbox-lists.test"
            exhaust(f, url)
            send(f, url, "hint-batch-pending")
            val id = INBOX_SUB_PREFIX + "cancel"
            val request = threadRequest(id, NostrFilter(kinds = listOf(10050), authors = listOf("b".repeat(64)), limit = 1))
            val lookup = async { f.pool.fetchOneShotOutcomes(id, listOf(url), request, 5_000) }
            f.until { queued(f, url).size == 2 }
            lookup.cancelAndJoin()
            assertEquals(1, queued(f, url).size)
            tokens(f, url).set(1)
            drain(f, url)
            f.until { f.requests.size == 6 }
            assertEquals("hint-batch-pending", f.requests.last().second[1].jsonPrimitive.content)
            assertTrue(queued(f, url).isEmpty())
        }
    }

    @Test fun `refilled token goes to older eligible work before a new arrival`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            send(f, url, "hint-batch-older")
            tokens(f, url).set(1)
            send(f, url, "hint-batch-newer")
            f.until { f.requests.size == 6 }
            assertEquals("hint-batch-older", f.requests.last().second[1].jsonPrimitive.content)
            assertEquals(1, queued(f, url).size)
            tokens(f, url).set(1)
            drain(f, url)
            f.until { f.requests.size == 7 }
            assertEquals("hint-batch-newer", f.requests.last().second[1].jsonPrimitive.content)
            assertTrue(wakes(f).isEmpty())
        }
    }

    @Test fun `queued prefetch respects reserved slots without blocking foreground work`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            send(f, url, "hint-batch-seed")
            freezeRefill(f, url)
            f.until { f.requests.size == 1 }
            count(f, url).set(8) // Eight held one-shots already occupy the prefetch allowance.
            send(f, url, "prefetch-waiting")
            send(f, url, "hint-batch-foreground")
            f.until { f.requests.size == 2 }
            assertEquals("hint-batch-foreground", f.requests.last().second[1].jsonPrimitive.content)
            drain(f, url)
            assertEquals(1, queued(f, url).size)
            assertEquals(9, count(f, url).get())
            assertEquals(3, tokens(f, url).get()) // No debit for cap-blocked prefetch.
            count(f, url).set(7)
            drain(f, url)
            f.until { f.requests.size == 3 }
            assertEquals("prefetch-waiting", f.requests.last().second[1].jsonPrimitive.content)
            assertEquals(8, count(f, url).get())
        }
    }

    @Test fun `capability skip purges queued work without consuming a token`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            send(f, url, "hint-batch-skipped")
            f.capabilities.markStructurallyInvalid(url)
            tokens(f, url).set(1)
            drain(f, url)
            assertTrue(queued(f, url).isEmpty())
            assertTrue(wakes(f).isEmpty())
            assertEquals(1, tokens(f, url).get())
            assertEquals(5, f.requests.size)
        }
    }

    @Test fun `unowned queued lookup expires using existing lookup lifetime even at full cap`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            count(f, url).set(10)
            send(f, url, "hint-batch-expired")
            val entry = queued(f, url).single()!!
            entry.javaClass.getDeclaredField("queuedAtNanos").apply { isAccessible = true }
                .setLong(entry, System.nanoTime() - 31_000_000_000L)
            tokens(f, url).set(1)
            drain(f, url)
            assertTrue(queued(f, url).isEmpty())
            assertTrue(wakes(f).isEmpty())
            assertEquals(1, tokens(f, url).get())
            assertEquals(5, f.requests.size)
        }
    }

    @Test fun `owned cancellation removes queue and wake without spending token or slot`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            val id = "eng-cancelled"
            val pending = async { f.pool.fetchOneShotOutcomes(id, listOf(url), """["REQ","$id",{"kinds":[1]}]""", 5_000) }
            f.until { queued(f, url).size == 1 }
            val entry = queued(f, url).single()!!
            entry.javaClass.getDeclaredField("queuedAtNanos").apply { isAccessible = true }
                .setLong(entry, System.nanoTime() - 31_000_000_000L)
            drain(f, url)
            assertEquals("Owner cleanup, not the legacy age ceiling, controls its request", 1, queued(f, url).size)
            pending.cancelAndJoin()
            assertTrue(queued(f, url).isEmpty())
            assertTrue(wakes(f).isEmpty())
            assertEquals(5, count(f, url).get())
            assertEquals(0, tokens(f, url).get())
            tokens(f, url).set(1)
            drain(f, url)
            assertEquals(5, f.requests.size)
        }
    }

    @Test fun `one relay waiting for tokens does not delay another relay`() = runBlocking {
        Fixture().use { f ->
            val slow = "wss://pacing.test"
            val ready = "wss://other.test"
            exhaust(f, slow)
            send(f, slow, "hint-batch-waiting")
            prepare(f, ready)
            send(f, ready, "hint-batch-independent")
            f.until { f.requests.any { it.first == ready } }
            assertEquals(1, queued(f, slow).size)
            assertEquals(5, f.requests.count { it.first == slow })
        }
    }

    private fun sendDirect(f: Fixture, url: String, id: String) {
        RelayPool::class.java.getDeclaredMethod(
            "sendOneShotToRelay", RelayConnection::class.java, String::class.java,
            RelayRequestClass::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(
            f.pool, connection(f, url), """["REQ","$id",{"kinds":[1],"limit":1}]""",
            RelayRequestClass.GENERAL, false,
        )
    }

    /** Hold the real resume interval before reconnectAll's asynchronous replacements. */
    private fun <T> beforeReplacement(f: Fixture, action: () -> T): T = synchronized(field(f.pool, "socketLifecycleLock")) {
        f.pool.suspendSocketsForBackground()
        val suspended = field(f.pool, "socketTransportSuspended") as AtomicBoolean
        suspended.set(false)
        try { action() } finally { suspended.set(true) }
    }

    @Test fun `resumed closed mapped socket cannot spend queued tokens before replacement`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://resume-queue.test"
            exhaust(f, url)
            send(f, url, "hint-batch-stale")
            f.pool.addPurpose(url, ConnectionPurpose.PERSISTENT)
            val old = connection(f, url)
            beforeReplacement(f) {
                assertSame(old, connection(f, url))
                assertEquals(RelayState.DISCONNECTED, old.state.value)
                tokens(f, url).set(2)
                val originalQueue = queued(f, url)
                drain(f, url)
                assertEquals("closed transport must not consume a token", 2, tokens(f, url).get())
                assertEquals(originalQueue, queued(f, url))
                assertEquals(5, count(f, url).get())
                assertEquals(5, f.requests.size)
                assertTrue("legacy expiry still has a wake", wakes(f).containsKey(url))
            }
            f.pool.resumeSocketsForForeground()
            f.until { connection(f, url) !== old && connection(f, url).isConnected }
            assertTrue(queued(f, url).isEmpty())
            tokens(f, url).set(1)
            send(f, url, "hint-batch-replacement")
            f.until { f.requests.size == 6 }
            assertEquals("hint-batch-replacement", f.requests.last().second[1].jsonPrimitive.content)
            assertFalse(f.requests.any { it.second[1].jsonPrimitive.content == "hint-batch-stale" })
        }
    }

    @Test fun `terminal direct lookup is skipped without tokens slots or queue`() = runBlocking {
        for (terminal in listOf(RelayState.DISCONNECTED, RelayState.FAILED)) {
            Fixture().use { f ->
                val url = "wss://terminal-direct.test"
                exhaust(f, url)
                val id = "hint-batch-terminal"
                val outcomes = (field(f.pool, "oneShotOutcomes") as OneShotOutcomes).fetch(
                    id, listOf(url), 1_000,
                    dispatch = {
                        beforeReplacement(f) {
                            // The socket is really closed; only its terminal classification differs.
                            @Suppress("UNCHECKED_CAST")
                            (field(connection(f, url), "_state") as MutableStateFlow<RelayState>).value = terminal
                            tokens(f, url).set(2)
                            sendDirect(f, url, id)
                            assertEquals(2, tokens(f, url).get())
                            assertEquals(5, count(f, url).get())
                            assertTrue(queued(f, url).isEmpty())
                            assertNull(connection(f, url).requests.request(id))
                        }
                        setOf(url)
                    }, cleanup = {},
                )
                assertEquals(mapOf(url to OneShotOutcome.SKIPPED), outcomes)
                assertEquals(5, f.requests.size)
            }
        }
    }

    @Test fun `terminal queue still expires legacy requests without spending tokens`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://terminal-expiry.test"
            exhaust(f, url)
            send(f, url, "hint-batch-expired")
            val entry = queued(f, url).single()!!
            entry.javaClass.getDeclaredField("queuedAtNanos").apply { isAccessible = true }
                .setLong(entry, System.nanoTime() - 31_000_000_000L)
            beforeReplacement(f) {
                tokens(f, url).set(1)
                drain(f, url)
                assertTrue(queued(f, url).isEmpty())
                assertTrue(wakes(f).isEmpty())
                assertEquals(1, tokens(f, url).get())
            }
            assertEquals(5, f.requests.size)
        }
    }

    @Test fun `connecting transport preserves direct and drained pre handshake requests`() = runBlocking {
        val handshake = CountDownLatch(1)
        Fixture(handshakeGate = handshake).use { f ->
            val url = "wss://connecting-queue.test"
            f.held += url
            try {
                f.pool.connect(listOf(url))
                assertEquals(RelayState.CONNECTING, connection(f, url).state.value)
                sendDirect(f, url, "hint-batch-direct")
                freezeRefill(f, url)
                tokens(f, url).set(0)
                sendDirect(f, url, "hint-batch-queued")
                assertEquals(1, queued(f, url).size)
                tokens(f, url).set(1)
                drain(f, url)
                assertTrue(queued(f, url).isEmpty())
                assertEquals(2, count(f, url).get())
                assertEquals(0, tokens(f, url).get())
                assertNotNull(connection(f, url).requests.request("hint-batch-direct"))
                assertNotNull(connection(f, url).requests.request("hint-batch-queued"))
                assertTrue(f.requests.isEmpty())
                handshake.countDown()
                f.until { f.requests.size == 2 }
                assertEquals(listOf("hint-batch-direct", "hint-batch-queued"), f.requests.map { it.second[1].jsonPrimitive.content })
            } finally { handshake.countDown() }
        }
    }

    @Test fun `background cancels wake and resumed replacement drops old queued work`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            send(f, url, "hint-batch-stale")
            val old = connection(f, url)
            val wake = field(wakes(f)[url]!!, "job") as Job
            f.pool.suspendSocketsForBackground()
            assertTrue(wake.isCancelled)
            assertTrue(wakes(f).isEmpty())
            delay(1_100)
            assertEquals(5, f.requests.size)
            f.pool.resumeSocketsForForeground()
            f.until { connection(f, url) !== old && connection(f, url).isConnected }
            assertTrue(queued(f, url).isEmpty())
            tokens(f, url).set(1)
            send(f, url, "hint-batch-current")
            f.until { f.requests.size == 6 }
            assertEquals("hint-batch-current", f.requests.last().second[1].jsonPrimitive.content)
            assertFalse(f.requests.any { it.second[1].jsonPrimitive.content == "hint-batch-stale" })
        }
    }

    @Test fun `disconnect all releases pending wake and queue`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            send(f, url, "hint-batch-stale")
            val wake = field(wakes(f)[url]!!, "job") as Job
            f.pool.disconnectAll()
            assertTrue(wake.isCancelled)
            assertTrue(wakes(f).isEmpty())
            assertTrue((field(f.pool, "relayReqQueue") as Map<*, *>).isEmpty())
        }
    }

    @Test fun `failed queued send does not create a token retry loop`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            exhaust(f, url)
            send(f, url, "hint-batch-failing")
            val conn = connection(f, url)
            val wsField = conn.javaClass.getDeclaredField("ws").apply { isAccessible = true }
            val original = wsField.get(conn) as WebSocket
            val attempts = AtomicInteger()
            wsField.set(conn, object : WebSocket by original {
                override fun send(text: String): Boolean {
                    if (text.startsWith("[\"REQ\"")) { attempts.incrementAndGet(); return false }
                    return original.send(text)
                }
            })
            tokens(f, url).set(2)
            drain(f, url)
            assertEquals(1, attempts.get())
            assertEquals(5, count(f, url).get())
            assertEquals(1, queued(f, url).size)
            val due = field(wakes(f)[url]!!, "dueAtNanos") as Long
            assertTrue("Only the legacy expiry wake remains", due - System.nanoTime() > 20_000_000_000L)
            delay(1_100)
            assertEquals(1, attempts.get())
            assertEquals(1, tokens(f, url).get())
        }
    }

    @Test fun `cooldown wake does not wait for refill when tokens remain`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            send(f, url, "hint-batch-first")
            freezeRefill(f, url)
            (field(limiter(f, url), "cooldownUntil") as java.util.concurrent.atomic.AtomicLong).set((System.nanoTime() / 1_000_000) + 250)
            val wait = RelayPool::class.java.getDeclaredMethod("nextRelayTokenDelayMs", String::class.java)
                .apply { isAccessible = true }.invoke(f.pool, url) as Long
            assertTrue("Available tokens need only wait for cooldown", wait in 1..250)
        }
    }

    @Test fun `limiter refill and cooldown use elapsed time independent of wall clock`() = runBlocking {
        Fixture().use { f ->
            val url = "wss://pacing.test"
            prepare(f, url)
            val before = System.nanoTime() / 1_000_000
            send(f, url, "hint-batch-first")
            val refill = (field(limiter(f, url), "lastRefill") as java.util.concurrent.atomic.AtomicLong).get()
            assertTrue("Refill must use elapsed time, not adjustable wall time", refill in before..System.nanoTime() / 1_000_000)
            RelayPool::class.java.getDeclaredMethod("markRelayRateLimited", String::class.java)
                .apply { isAccessible = true }.invoke(f.pool, url)
            val cooldown = (field(limiter(f, url), "cooldownUntil") as java.util.concurrent.atomic.AtomicLong).get()
            assertTrue(cooldown in (before + 30_000)..(System.nanoTime() / 1_000_000 + 30_000))
            assertTrue(f.pool.isRateLimited(url))
        }
    }
}
