package com.unsilence.app.data.relay

import com.unsilence.app.data.DEFAULT_WOT_MIRROR
import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WotRelayDiscoveryTest {
    private val signer = "a".repeat(64)
    private val target = "b".repeat(64)

    @Test fun anEmptyAnswerAndAnInterruptedProbeCannotCertifyAMiss() = runTest {
        val moved = "wss://moved.test"
        for (interrupted in listOf(DEFAULT_WOT_RELAY, moved)) {
            val probes = mutableListOf<String>()
            var ready = false
            val resolver = WotRelayDiscovery({ WotWriteRelays(listOf(moved)) }, { _, url, _ ->
                probes += url
                if (!ready && url == interrupted) null else ready && url == moved
            }, { 10L })
            suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040) { true }
            assertNull(lookup())
            ready = true
            assertEquals(moved, lookup())
            assertEquals(moved, lookup())
            assertEquals(listOf(DEFAULT_WOT_RELAY, moved, DEFAULT_WOT_RELAY, moved), probes)
        }
    }

    @Test fun anInterruptedInventoryCanBeRetriedImmediatelyAndAConfirmedRouteStaysCached() = runTest {
        var calls = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _, _ -> if (++calls == 1) null else true }, { 10L })
        val relay = "wss://scores.test"
        suspend fun lookup() = resolver.resolve(null, "provider", relay, WotProviderSource.OWN_10040) { true }
        assertNull(lookup())
        assertEquals(relay, lookup())
        assertEquals(relay, lookup())
        assertEquals(2, calls)
    }

    @Test fun simultaneousPassiveLookupsShareAnInconclusivePassWithoutBlockingTheNextRequest() = runTest {
        var probes = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _, _ ->
            delay(10)
            if (++probes == 1) null else true
        })
        suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040) { true }
        val joining = async { lookup() }
        assertNull(lookup())
        assertNull(joining.await())
        assertEquals(1, probes)
        assertEquals(DEFAULT_WOT_RELAY, lookup())
        assertEquals(2, probes)
    }

    @Test fun sameSignerOnNewRelayRetriesAnOldMiss() {
        val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        store.setActiveWotProvider(signer, "wss://old.example")
        store.insertWotAssertionChunk(signer, emptyList(), listOf(target))
        assertEquals(WotLookup.Absent, store.wotFor(target))
        store.setActiveWotProvider(signer, "wss://new.example")
        assertEquals(WotLookup.Pending, store.wotFor(target))
    }

    @Test fun installedDefaultCanReachTheMovedService() {
        assertEquals("wss://scores.brainstorm.world", DEFAULT_WOT_RELAY)
    }

    @Test fun houseMirrorIsReusedButCannotFollowTheSameKeyIntoAnExplicitSelection() = runTest {
        val probes = mutableListOf<Pair<String, Boolean>>()
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { key, url, recent ->
            assertEquals(DEFAULT_WOT_PROVIDER_PUBKEY, key)
            probes += url to recent
            if (url == DEFAULT_WOT_RELAY) null else url == DEFAULT_WOT_MIRROR
        })
        suspend fun lookup(source: WotProviderSource) =
            resolver.resolve(target, DEFAULT_WOT_PROVIDER_PUBKEY, DEFAULT_WOT_RELAY, source) { true }
        repeat(3) { assertEquals(DEFAULT_WOT_MIRROR, lookup(WotProviderSource.DEFAULT)) }
        assertEquals(listOf(DEFAULT_WOT_RELAY to false, DEFAULT_WOT_MIRROR to true), probes)
        assertNull(lookup(WotProviderSource.OWN_10040))
        assertEquals(DEFAULT_WOT_RELAY, lookup(WotProviderSource.CUSTOM))
        assertEquals(3, probes.size)
        assertEquals(DEFAULT_WOT_RELAY to false, probes.last())
    }

    @Test fun mirrorSharesTheBackupBudgetAndOnlyBuiltInBackupsRequireRecentActivity() = runTest {
        val writes = (1..4).map { "wss://write-$it.test" }
        val probes = mutableListOf<Pair<String, Boolean>>()
        val resolver = WotRelayDiscovery({ WotWriteRelays(writes) }, { _, url, recent ->
            probes += url to recent
            url in writes && !recent
        })
        suspend fun lookup(source: WotProviderSource) =
            resolver.resolve(target, DEFAULT_WOT_PROVIDER_PUBKEY, DEFAULT_WOT_RELAY, source) { true }
        assertNull(lookup(WotProviderSource.DEFAULT))
        assertEquals(listOf(DEFAULT_WOT_RELAY to false, DEFAULT_WOT_MIRROR to true) +
            writes.take(3).map { it to true }, probes)
        probes.clear()
        assertEquals(writes.first(), lookup(WotProviderSource.OWN_10040))
        assertEquals(listOf(DEFAULT_WOT_RELAY to false, writes.first() to false), probes)
    }

    @Test fun completedFetchIsScopedToItsRelay() {
        assertNotEquals(wotTargetsHash(signer, listOf(target), "wss://old.example"),
            wotTargetsHash(signer, listOf(target), "wss://new.example"))
    }

    @Test fun onlyTheBuiltInMirrorSharesThePrimaryRefreshStamp() {
        val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        val key = DEFAULT_WOT_PROVIDER_PUBKEY
        val targets = listOf(target)
        val primary = wotTargetsHash(key, targets, DEFAULT_WOT_RELAY)
        for (source in WotProviderSource.entries) {
            store.setActiveWotProvider(key, DEFAULT_WOT_RELAY, source)
            for (url in listOf(DEFAULT_WOT_MIRROR, "wss://other.example")) {
                assertTrue(store.useWotQueryRelay(null, key, DEFAULT_WOT_RELAY, url, source))
                val expected = if (url == DEFAULT_WOT_MIRROR && source == WotProviderSource.DEFAULT) primary
                    else wotTargetsHash(key, targets, url)
                assertEquals(expected, store.wotSyncHash(store.activeWotProvider(), targets))
            }
        }
    }

    @Test fun simultaneousRequestsShareDiscoveryAndARejectedRelayIsRediscovered() = runTest {
        val first = "wss://one.example"
        val second = "wss://two.example"
        var available = first
        var discoveries = 0
        val probes = mutableListOf<String>()
        val resolver = WotRelayDiscovery({
            discoveries++
            delay(10)
            WotWriteRelays(listOf(first, second))
        }, { key, url, _ ->
            assertEquals(signer, key)
            probes.add(url)
            url == available
        })
        suspend fun resolve(rejected: String? = null) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040, rejected) { true }
        val concurrent = async { resolve() }
        assertEquals(first, resolve())
        assertEquals(first, concurrent.await())
        assertEquals(1, discoveries)
        available = second
        assertEquals(second, resolve(first))
        assertEquals(2, discoveries)
        assertEquals(1, probes.count { it == first })
    }

    @Test fun laterWriteRelaysAreTriedAcrossBoundedRetries() = runTest {
        var clock = 0L
        val candidates = (1..6).map { "wss://relay$it.test" }
        val probes = mutableListOf<String>()
        val resolver = WotRelayDiscovery({ WotWriteRelays(candidates) }, { _, url, _ ->
            probes += url
            url == candidates.last()
        }, { clock })
        suspend fun resolve() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040) { true }
        assertNull(resolve())
        assertEquals(candidates.take(4), probes.filter { it in candidates })
        clock += 60_000
        assertEquals(candidates.last(), resolve())
        assertEquals(candidates, probes.filter { it in candidates })
    }

    @Test fun failedDiscoveryHasABoundedCooldownAndCustomRelaysStayPinned() = runTest {
        var clock = 0L
        var attempts = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _, _ -> attempts++; false }, { clock })
        suspend fun resolve(source: WotProviderSource) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, source) { true }
        assertNull(resolve(WotProviderSource.OWN_10040))
        assertNull(resolve(WotProviderSource.OWN_10040))
        assertEquals(1, attempts)
        clock += 60_000
        assertNull(resolve(WotProviderSource.OWN_10040))
        assertEquals(DEFAULT_WOT_RELAY, resolve(WotProviderSource.CUSTOM))
        assertEquals(2, attempts)
    }

    @Test fun consecutiveInterruptionsLimitBackgroundWorkUntilTheExistingRetryWindowExpires() = runTest {
        var clock = 0L
        var attempts = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _, _ -> attempts++; null }, { clock })
        suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040) { true }
        repeat(8) { assertNull(lookup()) }
        assertEquals(2, attempts)
        clock += 59_999
        assertNull(lookup())
        assertEquals(2, attempts)
        clock++
        assertNull(lookup())
        assertEquals(3, attempts)
    }

    @Test fun explicitRetryBypassesOnlyTheNegativeEntry() = runTest {
        var probes = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _, _ -> ++probes > 1 }, { 0L })
        suspend fun lookup(refresh: WotRefresh = WotRefresh.Automatic) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, WotProviderSource.OWN_10040, refresh = refresh) { true }
        assertNull(lookup())
        assertNull(lookup())
        assertEquals(1, probes)
        assertEquals(DEFAULT_WOT_RELAY, lookup(WotRefresh.Manual))
        assertEquals(DEFAULT_WOT_RELAY, lookup(WotRefresh.Manual))
        assertEquals(2, probes)
    }

    @Test fun lateEmptyFromOldRelayCannotReinstateAMiss() {
        val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
        store.setActiveWotProvider(signer, "wss://old.example")
        store.setActiveWotProvider(signer, "wss://new.example")
        store.insertWotAssertionChunk(signer, emptyList(), listOf(target), queryRelay = "wss://old.example")
        assertEquals(WotLookup.Pending, store.wotFor(target))
    }
}
