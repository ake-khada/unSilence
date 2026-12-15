package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.DEFAULT_WOT_MIRROR
import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.data.WOT_REGISTRY_LOOKUP_RELAYS
import com.unsilence.app.data.refreshBootstrapWot
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.WotScoreSnapshot
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.unsilence.app.ui.feed.TrustedScoreSweep
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WotRelaySocketTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun withDiscovery(
        test: suspend (EngagementCoverageSocketTest.Fixture, RelayPreferencesStore) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val data = PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("relay.preferences_pb") }
        val prefs = RelayPreferencesStore(data, scope)
        try {
            EngagementCoverageSocketTest.Fixture(
                fixtureRelays = WOT_REGISTRY_LOOKUP_RELAYS.toSet(), preferences = Lazy { prefs },
                closedReason = "error: interrupted",
            ).use { test(it, prefs) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun trustedRetryCanRecoverBeforeTheMissExpires() = trustedRetry(mirror = false)

    @Test fun defaultProbesRecentMirrorBeforeIndexersWithoutSharingSubjects() = withDiscovery { f, _ ->
        val start = System.currentTimeMillis() / 1000L
        val mirror = "wss://nip85.brainstorm.world"
        assertFalse(f.pool.fetchWotAssertions(DEFAULT_WOT_PROVIDER_PUBKEY, DEFAULT_WOT_RELAY, listOf("b".repeat(64))))
        val probes = f.requests.map { it.first to it.second[2].jsonObject }
        assertEquals(listOf(DEFAULT_WOT_RELAY, mirror), probes.take(2).map { it.first })
        val primary = probes[0].second
        val backup = probes[1].second
        assertEquals("30382", primary.getValue("kinds").jsonArray.single().jsonPrimitive.content)
        assertFalse("since" in primary)
        assertEquals(primary, kotlinx.serialization.json.JsonObject(backup - "since"))
        val since = backup.getValue("since").jsonPrimitive.content.toLong()
        val month = 30L * 24 * 60 * 60
        assertTrue(since in (start - month)..(System.currentTimeMillis() / 1000L - month))
        assertTrue(probes.none { "#d" in it.second })
        assertTrue(mirror in f.pool.connectedRelayUrls())
        assertFalse(DEFAULT_WOT_RELAY in f.pool.connectedRelayUrls())
    }

    @Test fun freshHouseScoresDoNotRefetchWhenTheMirrorIsActiveAtBootstrap() = withDiscovery { f, prefs ->
        val owner = "b".repeat(64)
        val signer = DEFAULT_WOT_PROVIDER_PUBKEY
        val now = System.currentTimeMillis()
        f.store.ownPubkey = owner
        prefs.ensureWotPrefsOwner(owner)
        f.store.restoreWotScores(WotScoreSnapshot(owner, signer, listOf(
            WotAssertionEntity(owner, signer, 72, confirmedAt = now),
        )))
        assertTrue(f.store.hasFreshWotCoverage(listOf(owner)))
        assertTrue(prefs.setLastWotFetch(owner, now, wotTargetsHash(signer, listOf(owner), DEFAULT_WOT_RELAY)))
        assertTrue(f.store.useWotQueryRelay(owner, signer, DEFAULT_WOT_RELAY, DEFAULT_WOT_MIRROR, WotProviderSource.DEFAULT))
        assertNull(refreshBootstrapWot(owner, prefs, f.store, f.pool))
        assertTrue(f.requests.isEmpty())
        assertEquals(DEFAULT_WOT_MIRROR, f.store.wotQueryRelay)
    }

    @Test fun trustedRetryLeavesAnUnconfirmedMirrorWhenThePrimaryRecovers() = trustedRetry(mirror = true)

    private fun trustedRetry(mirror: Boolean) = withDiscovery { f, _ ->
        val keys = ZapCryptoTestFixture()
        val signer = keys.sender.pubkey
        val author = keys.attacker.pubkey
        val hint = "wss://primary.test"
        val alternate = "wss://alternate.test"
        f.store.ownPubkey = keys.recipient.pubkey
        f.store.setActiveWotProvider(signer, hint)
        f.remote["wss://nos.lol"] = listOf(keys.signedEvent(keys.sender, 10002,
            listOf(listOf("r", alternate, "write")), ""))
        if (mirror) {
            f.remote[alternate] = listOf(keys.signedEvent(keys.sender, 30382,
                listOf(listOf("d", keys.recipient.pubkey), listOf("rank", "65")), ""))
        }
        val queue = WotHydrationCoalescer(f.store, f.pool)
        val feed = TrustedScoreSweep(f.store, queue, f.scope) {}
        val cause = if (mirror) WotSyncIssue.Unconfirmed else WotSyncIssue.NoRelay
        feed.update(listOf(author))
        f.until { feed.issue.value != null }
        assertEquals(cause, feed.issue.value)
        assertEquals(WotLookup.Pending, f.store.wotFor(author))
        assertEquals(if (mirror) alternate else hint, f.store.wotQueryRelay)
        f.remote[hint] = listOf(keys.signedEvent(keys.sender, 30382,
            listOf(listOf("d", author), listOf("rank", "72")), ""))
        val before = f.requests.size
        feed.retry(explicit = false)
        f.until { feed.issue.value != null }
        assertEquals(cause, feed.issue.value)
        assertTrue(f.requests.drop(before).none { it.first == hint })
        val afterPassive = f.requests.size
        feed.retry(explicit = true)
        feed.retry(explicit = true)
        withTimeoutOrNull(3_000) { f.until { f.store.wotFor(author) is WotLookup.Scored } }
        assertTrue("Retry must recheck the recovered primary", f.store.wotFor(author) is WotLookup.Scored)
        assertNull(feed.issue.value)
        assertEquals(listOf(hint), f.requests.drop(afterPassive).filter { "#d" in it.second[2].jsonObject }.map { it.first })
    }

    @Test fun unresolvedWriteListDoesNotSuppressRecovery() = withDiscovery { f, _ ->
        val keys = ZapCryptoTestFixture()
        val hint = "wss://old.test"
        val moved = "wss://new.test"
        val signer = keys.sender.pubkey
        val subject = keys.recipient.pubkey
        f.store.ownPubkey = subject
        f.store.setActiveWotProvider(signer, hint)
        suspend fun fetch() = f.pool.fetchWotAssertions(signer, hint, listOf(subject))
        val indexer = "wss://nos.lol"
        f.closed.add(indexer)
        assertFalse(fetch())
        assertTrue(f.requests.any { it.first == indexer })
        assertTrue(f.requests.none { "#d" in it.second[2].jsonObject })
        f.closed.clear()
        f.remote[indexer] = listOf(keys.signedEvent(keys.sender, 10002, listOf(listOf("r", moved)), ""))
        f.remote[moved] = listOf(keys.signedEvent(keys.sender, 30382,
            listOf(listOf("d", subject), listOf("rank", "65")), ""))
        // Avoid conflating the pool's independent open spacing with discovery's cooldown.
        delay(100)
        assertTrue(fetch())
        assertEquals(listOf(moved), f.requests.filter { "#d" in it.second[2].jsonObject }.map { it.first })
    }

    @Test fun manualRetryAfterUnconfirmedFallbackRechecksTheDeclaredService() = withDiscovery { f, prefs ->
        val keys = ZapCryptoTestFixture()
        val owner = keys.recipient.pubkey
        val signer = keys.sender.pubkey
        val hint = "wss://primary.test"
        val alternate = "wss://alternate.test"
        f.store.ownPubkey = owner
        prefs.ensureWotPrefsOwner(owner)
        prefs.setWotProvider(signer, hint, WotProviderSource.OWN_10040)
        f.store.setActiveWotProvider(signer, hint)
        f.pool.connect(listOf(hint))
        f.until { hint in f.pool.connectedRelayUrls() }
        f.remote["wss://nos.lol"] = listOf(keys.signedEvent(keys.sender, 10002,
            listOf(listOf("r", alternate, "write")), ""))
        f.remote[alternate] = listOf(keys.signedEvent(keys.sender, 30382,
            listOf(listOf("d", keys.attacker.pubkey), listOf("rank", "65")), ""))
        val provider = f.store.activeWotProvider()
        suspend fun refresh(retry: Boolean) = refreshFollowScores(owner, provider, setOf(owner), prefs, f.store, f.pool, retry)
        assertFalse(refresh(false))
        assertEquals(WotSyncIssue.Unconfirmed, prefs.wotSync.value?.issue)
        assertEquals(alternate, f.store.wotQueryRelay)
        f.remote[hint] = listOf(keys.signedEvent(keys.sender, 30382,
            listOf(listOf("d", owner), listOf("rank", "0")), ""))
        val before = f.requests.size
        assertTrue(refresh(true))
        assertEquals(listOf(hint, hint), f.requests.drop(before).map { it.first })
        assertEquals(hint, f.store.wotQueryRelay)
        assertNull(prefs.wotSync.value)
    }

    @Test fun skippedPageKeepsWorkingRouteWithoutRediscovery() = withDiscovery { f, _ ->
        val keys = ZapCryptoTestFixture()
        val relay = "wss://scores.test"
        val signer = keys.sender.pubkey
        val subject = keys.recipient.pubkey
        f.store.ownPubkey = subject
        f.store.setActiveWotProvider(signer, relay)
        f.remote[relay] = listOf(keys.signedEvent(keys.sender, 30382,
            listOf(listOf("d", subject), listOf("rank", "65")), ""))
        suspend fun fetch() = f.pool.fetchWotAssertions(signer, relay, listOf(subject))
        assertTrue(fetch())
        val before = f.requests.size
        f.pool.onBlockedRelaysChanged(setOf(relay))
        assertFalse(fetch())
        assertEquals(before, f.requests.size)
        f.pool.onBlockedRelaysChanged(emptySet())
        assertTrue(fetch())
        assertEquals(1, f.requests.size - before)
        assertTrue("#d" in f.requests.last().second[2].jsonObject)
    }

    @Test fun unrelatedInventoryOnAnAlternateCannotCertifyEmptyPagesOrWithdrawARank() =
        withDiscovery { f, prefs ->
            val keys = ZapCryptoTestFixture()
            val owner = keys.recipient.pubkey
            val signer = keys.sender.pubkey
            val hint = "wss://primary.test"
            val alternate = "wss://alternate.test"
            val targets = (1..256).map { it.toString(16).padStart(64, '0') }.toSet() + owner
            f.store.ownPubkey = owner
            prefs.ensureWotPrefsOwner(owner)
            prefs.setWotProvider(signer, hint, WotProviderSource.OWN_10040)
            f.store.setActiveWotProvider(signer, hint)
            suspend fun score(subject: String) = keys.signedEvent(keys.sender, 30382,
                listOf(listOf("d", subject), listOf("rank", "0")), "")
            f.store.insertWotAssertionChunk(signer, listOf(score(owner).toNostrEvent(hint)), listOf(owner))
            val old = f.store.wotFor(owner) as WotLookup.Scored
            f.remote["wss://nos.lol"] = listOf(keys.signedEvent(keys.sender, 10002,
                listOf(listOf("r", alternate, "write")), ""))
            f.remote[alternate] = listOf(score(keys.attacker.pubkey))
            suspend fun sync() = refreshFollowScores(owner, f.store.activeWotProvider(), targets, prefs, f.store, f.pool)
            assertFalse(sync())
            assertEquals(WotSyncIssue.Unconfirmed, prefs.wotSync.value?.issue)
            val pages = f.requests.filter { "#d" in it.second[2].jsonObject }
            assertEquals(listOf(alternate, alternate), pages.map { it.first })
            assertEquals(listOf(200, 57), pages.map { it.second[2].jsonObject.getValue("#d").jsonArray.size })
            assertEquals(3, f.requests.count { it.first == alternate })
            assertEquals(old, f.store.wotFor(owner))
            assertEquals(WotLookup.Pending, f.store.wotFor(targets.first()))
            assertFalse(f.store.hasFreshWotCoverage(targets))
            assertEquals(0L, prefs.lastWotFetchAt())
            assertEquals("", prefs.lastWotTargetsHash())
            f.remote[alternate] = listOf(score(owner))
            assertTrue(sync())
            assertEquals(0, (f.store.wotFor(owner) as WotLookup.Scored).assertion.rank)
            assertEquals(WotLookup.Absent, f.store.wotFor(targets.first()))
            assertTrue(prefs.lastWotFetchAt() > 0L)

            // A match in the second page also confirms the first page's real EOSE.
            delay(5)
            val last = 256.toString(16).padStart(64, '0')
            f.remote[alternate] = listOf(score(last))
            assertTrue(sync())
            assertEquals(WotLookup.Absent, f.store.wotFor(owner))
            assertEquals(0, (f.store.wotFor(last) as WotLookup.Scored).assertion.rank)
        }

    @Test fun cancellingBootstrapReleasesTheHeldRequestBeforeTheNextOwnerRefreshes() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val data = PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("relay.preferences_pb") }
        val preferences = RelayPreferencesStore(data, scope)
        try {
            EngagementCoverageSocketTest.Fixture(preferences = Lazy { preferences }).use { f ->
                val keys = ZapCryptoTestFixture()
                val a = keys.recipient.pubkey
                val b = keys.attacker.pubkey
                val signer = keys.sender.pubkey
                val relay = "wss://scores.test"
                val lock = Mutex()
                suspend fun select(owner: String) {
                    f.store.ownPubkey = owner
                    preferences.ensureWotPrefsOwner(owner)
                    preferences.setWotProvider(signer, relay, WotProviderSource.CUSTOM)
                }
                select(a)
                f.held.add(relay)
                f.pool.connect(listOf(relay))
                f.until { relay in f.pool.connectedRelayUrls() }
                val outgoing = async(Dispatchers.IO) {
                    lock.withLock { refreshBootstrapWot(a, preferences, f.store, f.pool) }
                }
                f.until { f.requests.any { (_, req) -> "#d" in req[2].jsonObject } }
                val oldRequest = f.requests.first { (_, req) -> "#d" in req[2].jsonObject }.second[1].jsonPrimitive.content
                val incoming = async(Dispatchers.IO) { lock.withLock { select(b) } }

                withTimeout(1_000) {
                    outgoing.cancelAndJoin()
                    incoming.await()
                }
                f.until { (relay to oldRequest) in f.closes }
                assertEquals(0, f.pool.connectionDebugSnapshot().getValue(relay).oneShotCount)
                assertEquals(0L, preferences.lastWotFetchAt())
                assertEquals("", preferences.lastWotTargetsHash())

                f.held.remove(relay)
                f.sockets.getValue(relay).send("""["EOSE","$oldRequest"]""")
                f.remote[relay] = listOf(keys.signedEvent(keys.sender, 30382,
                    listOf(listOf("d", b), listOf("rank", "65")), ""))
                assertNotNull(refreshBootstrapWot(b, preferences, f.store, f.pool))
                assertEquals(65, (f.store.wotFor(b) as WotLookup.Scored).assertion.rank)
                assertTrue(preferences.lastWotFetchAt() > 0L)
                assertEquals(wotTargetsHash(signer, listOf(b), relay), preferences.lastWotTargetsHash())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun movedSignerIsFoundBeforeSubjectsAreSentAndEmptyServiceCannotWithdrawScores() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val data = PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("relay.preferences_pb") }
        try {
            EngagementCoverageSocketTest.Fixture(maxSubjects = 1, fixtureRelays = WOT_REGISTRY_LOOKUP_RELAYS.toSet(),
                preferences = Lazy { RelayPreferencesStore(data, scope) }).use { f ->
                val keys = ZapCryptoTestFixture()
                val signer = keys.sender.pubkey
                val subject = keys.recipient.pubkey
                val readOnly = "wss://inbox.test"
                val wrong = "wss://other.test"
                val moved = "wss://future.test"
                val indexer = "wss://nos.lol"
                val hint = "wss://previous.test"
                val tags = listOf(listOf("d", subject), listOf("rank", "0"))
                val score = keys.signedEvent(keys.sender, 30382, tags, "")
                f.remote[wrong] = listOf(keys.signedEvent(keys.attacker, 30382, tags, ""))
                f.remote[indexer] = listOf(keys.signedEvent(keys.sender, 10002, listOf(
                    listOf("r", readOnly, "read"), listOf("r", wrong), listOf("r", moved, "write")
                ), ""))
                f.remote[moved] = listOf(score)
                f.store.ownPubkey = subject
                f.store.setActiveWotProvider(signer, hint)
                suspend fun fetch(target: String = subject) = f.pool.fetchWotAssertions(signer, hint, listOf(target))

                assertTrue(fetch())
                assertEquals(moved, f.store.wotQueryRelay)
                assertEquals(hint, f.store.activeWotProvider().relayHint)
                assertEquals(hint, f.store.activeWotProvider().relayHint)
                assertEquals(0, (f.store.wotFor(subject) as WotLookup.Scored).assertion.rank)
                assertFalse(f.requests.any { it.first == readOnly })
                assertTrue(f.requests.any { (url, req) -> url == hint && "#d" !in req[2].jsonObject })
                assertEquals(setOf(moved), f.requests.filter { "#d" in it.second[2].jsonObject }.map { it.first }.toSet())

                assertTrue(f.pool.fetchWotAssertions(signer, hint, listOf(subject, keys.attacker.pubkey)))
                assertEquals(moved, f.store.wotQueryRelay)
                assertEquals(WotLookup.Absent, f.store.wotFor(keys.attacker.pubkey))

                f.remote[moved] = emptyList()
                assertFalse(fetch())
                assertTrue(f.store.wotFor(subject) is WotLookup.Scored)
            }
        } finally {
            scope.cancel()
        }
    }
}
