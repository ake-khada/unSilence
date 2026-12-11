package com.unsilence.app.data.relay

import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.ui.relays.status
import org.junit.Assert.*
import org.junit.Test

class RelayRouteHistoryTest {
    private val url = "wss://relay.example"

    @Test fun readAndWriteExpireIndependentlyAndFrequentReadsCoalesce() {
        var now = 5L
        val history = RelayRouteHistory(NetworkRoute.Tor) { now }
        history.record(url, publish = false)
        now += 1
        history.record(url, publish = false)
        now += 9
        history.record(url, publish = true)
        assertEquals(RelayActivity(5L, 15L), history.snapshot().entries[url])
        now = 5L + RelayRouteHistory.MAX_AGE_MS
        assertEquals("Published through Tor", history.snapshot().status(url))
        now += 10
        assertEquals("Untested through Tor", history.snapshot().status(url))
    }

    @Test fun changingReadPathWithinTheSameMinuteUpdatesTheDetail() {
        var time = 0L
        val history = RelayRouteHistory(NetworkRoute.Tor) { time }
        val exit = history.record(url, publish = false)
        time++
        val onion = history.record(url, publish = false, viaOnion = true)
        assertTrue(exit != onion && history.snapshot().entries.getValue(url).readViaOnion)
        assertEquals(onion, history.record(url, publish = true))
        time++
        assertTrue(onion != history.record(url, publish = false))
        assertEquals(RelayActivity(2L, 1L), history.snapshot().entries[url])
    }

    @Test fun activeRelaysSurviveBoundedEviction() {
        var now = 0L
        val history = RelayRouteHistory(NetworkRoute.Direct) { now }
        repeat(256) { history.record("relay-$it", publish = false) }
        now += RelayRouteHistory.UPDATE_MS
        history.record("relay-0", publish = false)
        history.record("new", publish = false)
        val snapshot = history.snapshot()
        assertEquals(256, snapshot.entries.size)
        assertEquals("Read directly", snapshot.status("relay-0"))
        assertNull(snapshot.entries["relay-1"])
    }

    @Test fun onionRequirementUsesTheDestinationHost() {
        val history = RelayRouteHistory(NetworkRoute.Direct) { 0L }.snapshot()
        assertEquals("Requires Tor", history.status("wss://example.onion:443/relay"))
        assertEquals("Untested on Direct", history.status("wss://relay.example/example.onion"))
    }

    @Test fun completeEoseRequiresTheExactSubscription() {
        assertTrue(isCompleteEose("""["EOSE", "a"]""", "a"))
        for (frame in listOf("""["CLOSED","a"]""", """["EOSE","b"]""", """["EOSE","a",1]""", """["EOSE","a"""")) {
            assertFalse(isCompleteEose(frame, "a"))
        }
    }

    @Test fun onlyEnqueuedPublicationsOnThisSocketCanMatchAnOk() {
        val id = "a".repeat(64)
        val event = """{"id":"$id"}"""
        val sent = RelayRequestAdmission()
        val other = RelayRequestAdmission()
        sent.send("""["AUTH",$event]""") { true }
        assertFalse(sent.consumePublication(id))
        sent.send("""["EVENT",$event]""") { false }
        assertFalse(sent.consumePublication(id))
        sent.send("""["EVENT",$event]""") { true }
        assertFalse(other.consumePublication(id))
        assertTrue(sent.consumePublication(id))
        assertFalse(sent.consumePublication(id))
    }
}
