package com.unsilence.app.data.relay

import android.content.ContentResolver
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.WOT_REGISTRY_LOOKUP_RELAYS
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.refreshBootstrapWot
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.data.storage.FakeSecretRecordStore
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.unsilence.app.ui.profile.ScoreSyncStatus
import com.unsilence.app.ui.profile.SocialGraphViewModel
import dagger.Lazy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FullWotSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun socialGraphRetryRechecksAConfirmedMissOnceAndClearsTheFailure() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val data = PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("relay.preferences_pb") }
        val prefs = RelayPreferencesStore(data, scope)
        try {
            EngagementCoverageSocketTest.Fixture(
                fixtureRelays = WOT_REGISTRY_LOOKUP_RELAYS.toSet(), preferences = Lazy { prefs },
            ).use { f ->
                val keys = ZapCryptoTestFixture()
                val owner = keys.recipient.pubkey
                val signer = keys.sender.pubkey
                val hint = "wss://scores.test"
                val account = KeyManager(FakeSecretRecordStore())
                assertTrue(account.saveAmberLogin(owner))
                f.store.ownPubkey = owner
                prefs.ensureWotPrefsOwner(owner)
                prefs.setWotProvider(signer, hint, WotProviderSource.OWN_10040)
                f.store.setActiveWotProvider(signer, hint)
                f.store.insert(keys.signedEvent(keys.recipient, 10040,
                    listOf(listOf("30382:rank", signer, hint)), "").toNostrEvent(hint))
                f.store.insert(keys.signedEvent(keys.sender, 0, emptyList(), """{"name":"Scoring fixture"}""").toNostrEvent(hint))
                f.pool.connect(listOf(hint))
                f.until { hint in f.pool.connectedRelayUrls() }
                assertFalse(refreshFollowScores(owner, f.store.activeWotProvider(), setOf(owner), prefs, f.store, f.pool))
                val before = f.requests.count { it.first == hint }
                assertEquals(1, before)
                assertFalse(f.pool.fetchWotAssertions(signer, hint, listOf(owner)))
                assertEquals(before, f.requests.count { it.first == hint })
                val resolver = ProfileResolver(f.store, Lazy { f.pool })
                val vm = SocialGraphViewModel(account, f.store, prefs, f.pool, UserRepository(f.store, resolver),
                    SigningManager(account, object : ContentResolver(f.context) {}))
                try {
                    val failed = withTimeout(5_000) { vm.uiState.first { it.scoreSync == ScoreSyncStatus.Incomplete } }
                    assertEquals("Couldn’t find a scoring relay. Try again.", failed.statusMessage)
                    f.remote[hint] = listOf(keys.signedEvent(keys.sender, 30382,
                        listOf(listOf("d", owner), listOf("rank", "55")), ""))
                    vm.refresh()
                    val recovered = withTimeout(5_000) { vm.uiState.first { it.scoreSync == ScoreSyncStatus.Idle && it.lastWotFetchAt > 0L } }
                    assertNull(recovered.statusMessage)
                    assertEquals(before + 2, f.requests.count { it.first == hint })
                    assertEquals(1, f.requests.count { "#d" in it.second[2].jsonObject })
                } finally {
                    vm.viewModelScope.coroutineContext.job.cancelAndJoin()
                    resolver.clear()
                }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test fun socialGraphObservesBootstrapAndRepeatedTapsUseOneRankRequest() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val data = PreferenceDataStoreFactory.create(scope = scope) { tmp.root.resolve("relay.preferences_pb") }
        val preferences = RelayPreferencesStore(data, scope)
        try {
            EngagementCoverageSocketTest.Fixture(preferences = Lazy { preferences }).use { f ->
                val keys = ZapCryptoTestFixture()
                val owner = keys.recipient.pubkey
                val subject = keys.attacker.pubkey
                val signer = keys.sender.pubkey
                val relay = "wss://scores.test"
                val score = keys.signedEvent(keys.sender, 30382, listOf(listOf("d", subject), listOf("rank", "65")), "")
                val signed = NostrJson.encodeToString(score)
                val keyManager = KeyManager(FakeSecretRecordStore())
                assertTrue(keyManager.saveAmberLogin(owner))
                f.store.ownPubkey = owner
                f.store.updateFollows(owner, setOf(subject, owner), System.currentTimeMillis() / 1000)
                preferences.ensureWotPrefsOwner(owner)
                preferences.setWotProvider(signer, relay, WotProviderSource.CUSTOM)
                val registry = keys.signedEvent(keys.recipient, 10040, listOf(listOf("30382:rank", signer, relay)), "")
                f.store.insert(registry.toNostrEvent(relay))
                val profile = keys.signedEvent(keys.sender, 0, emptyList(), """{"name":"Scoring fixture"}""")
                f.store.insert(profile.toNostrEvent(relay))
                f.held.add(relay)
                f.pool.connect(listOf(relay))
                f.until { relay in f.pool.connectedRelayUrls() }

                val run = async(Dispatchers.IO) { refreshBootstrapWot(owner, preferences, f.store, f.pool) }
                fun rankRequests() = f.requests.map { it.second }.filter { "#d" in it[2].jsonObject }
                f.until { rankRequests().size == 1 }
                val resolver = ProfileResolver(f.store, Lazy { f.pool })
                val vm = SocialGraphViewModel(
                    keyManager, f.store, preferences, f.pool, UserRepository(f.store, resolver),
                    SigningManager(keyManager, object : ContentResolver(f.context) {}),
                )
                val observer = scope.launch { vm.uiState.collect() }
                try {
                    val before = withTimeout(5_000) { vm.uiState.first { it.ownPubkey == owner && it.coverage.total == 2 } }
                    assertTrue("An open Social graph should see the held bootstrap request", before.refreshing)
                    assertEquals(0L, before.lastWotFetchAt)
                    repeat(2) { vm.refresh() }
                    f.held.remove(relay)
                    f.remote[relay] = listOf(score)
                    val id = rankRequests().single()[1].jsonPrimitive.content
                    check(f.sockets.getValue(relay).send("""["EVENT","$id",$signed]"""))
                    check(f.sockets.getValue(relay).send("""["EOSE","$id"]"""))
                    assertNotNull(withTimeout(5_000) { run.await() })
                    val after = withTimeout(5_000) {
                        vm.uiState.first { !it.refreshing && it.lastWotFetchAt > 0L }
                    }
                    assertEquals(1, rankRequests().size)
                    assertEquals(WotCoverage(1, 2), after.coverage)

                    f.remote.remove(relay)
                    vm.refresh()
                    val interrupted = withTimeout(10_000) {
                        vm.uiState.first { it.scoreSync == ScoreSyncStatus.Incomplete }
                    }
                    assertEquals(after.lastWotFetchAt, interrupted.lastWotFetchAt)

                    f.remote[relay] = listOf(score)
                    vm.refresh()
                    val retried = withTimeout(10_000) {
                        vm.uiState.first { it.scoreSync == ScoreSyncStatus.Idle && it.lastWotFetchAt > after.lastWotFetchAt }
                    }
                    assertEquals(after.coverage, retried.coverage)
                } finally {
                    observer.cancelAndJoin()
                    vm.viewModelScope.coroutineContext.job.cancelAndJoin()
                    resolver.clear()
                }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }
}
