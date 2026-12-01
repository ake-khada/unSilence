package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.WOT_REGISTRY_LOOKUP_RELAYS
import com.unsilence.app.data.refreshBootstrapWot
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WotRelaySocketTest {
    @get:Rule val tmp = TemporaryFolder()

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
                assertEquals(moved, f.store.effectiveWotProvider().relayHint)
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
