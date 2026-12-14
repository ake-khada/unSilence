package com.unsilence.app.data.relay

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
            val resolver = WotRelayDiscovery({ WotWriteRelays(listOf(moved)) }, { _, url ->
                probes += url
                if (!ready && url == interrupted) null else ready && url == moved
            }, { 10L })
            suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true) { true }
            assertNull(lookup())
            ready = true
            assertEquals(moved, lookup())
            assertEquals(moved, lookup())
            assertEquals(listOf(DEFAULT_WOT_RELAY, moved, DEFAULT_WOT_RELAY, moved), probes)
        }
    }

    @Test fun anInterruptedInventoryCanBeRetriedImmediatelyAndAConfirmedRouteStaysCached() = runTest {
        var calls = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _ -> if (++calls == 1) null else true }, { 10L })
        val relay = "wss://scores.test"
        suspend fun lookup() = resolver.resolve(null, "provider", relay, true) { true }
        assertNull(lookup())
        assertEquals(relay, lookup())
        assertEquals(relay, lookup())
        assertEquals(2, calls)
    }

    @Test fun simultaneousPassiveLookupsShareAnInconclusivePassWithoutBlockingTheNextRequest() = runTest {
        var probes = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _ ->
            delay(10)
            if (++probes == 1) null else true
        })
        suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true) { true }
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

    @Test fun completedFetchIsScopedToItsRelay() {
        assertNotEquals(wotTargetsHash(signer, listOf(target), "wss://old.example"),
            wotTargetsHash(signer, listOf(target), "wss://new.example"))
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
        }, { key, url ->
            assertEquals(signer, key)
            probes.add(url)
            url == available
        })
        suspend fun resolve(rejected: String? = null) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true, rejected) { true }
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
        val resolver = WotRelayDiscovery({ WotWriteRelays(candidates) }, { _, url ->
            probes += url
            url == candidates.last()
        }, { clock })
        suspend fun resolve() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true) { true }
        assertNull(resolve())
        assertEquals(candidates.take(4), probes.filter { it in candidates })
        clock += 60_000
        assertEquals(candidates.last(), resolve())
        assertEquals(candidates, probes.filter { it in candidates })
    }

    @Test fun failedDiscoveryHasABoundedCooldownAndCustomRelaysStayPinned() = runTest {
        var clock = 0L
        var attempts = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _ -> attempts++; false }, { clock })
        suspend fun resolve(discover: Boolean) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, discover) { true }
        assertNull(resolve(true))
        assertNull(resolve(true))
        assertEquals(1, attempts)
        clock += 60_000
        assertNull(resolve(true))
        assertEquals(DEFAULT_WOT_RELAY, resolve(false))
        assertEquals(2, attempts)
    }

    @Test fun consecutiveInterruptionsLimitBackgroundWorkUntilTheExistingRetryWindowExpires() = runTest {
        var clock = 0L
        var attempts = 0
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _ -> attempts++; null }, { clock })
        suspend fun lookup() = resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true) { true }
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
        val resolver = WotRelayDiscovery({ WotWriteRelays(emptyList()) }, { _, _ -> ++probes > 1 }, { 0L })
        suspend fun lookup(refresh: WotRefresh = WotRefresh.Automatic) =
            resolver.resolve(target, signer, DEFAULT_WOT_RELAY, true, refresh = refresh) { true }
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
