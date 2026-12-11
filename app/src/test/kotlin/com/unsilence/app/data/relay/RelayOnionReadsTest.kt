package com.unsilence.app.data.relay

import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.RouteLane
import com.unsilence.app.data.network.transport.RoutedWebSocket
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayOnionReadsTest {
    private val req = """["REQ","live",{"kinds":[1],"limit":100}]"""
    private val bounded = """["REQ","onion-check",{"kinds":[1],"limit":1}]"""
    private val eose = """["EOSE","onion-check"]"""
    private val url = "wss://relay.example"
    private val alias = "ws://" + "a".repeat(54) + "ad.onion"

    private inner class Fixture(scope: TestScope) {
        val exit = AdmissionSocket()
        val remote = AdmissionSocket()
        val origin = exit.connection(url)
        val onion = RelayConnection(url, okhttp3.WebSocket.Factory { _, listener ->
            remote.listener = listener
            remote
        }, dialUrl = alias)
        var active = true
        val discovery = RelayOnionDiscovery(scope, {}, { 0L }).apply {
            restore("""{"$url":{"endpoint":"$alias","expires":86400000}}""")
        }
        val trials = RelayOnionReads(Any(), scope, { _, _ -> false }, { _, _ -> active }, discovery, 1_000)
        fun begin() {
            assertTrue(origin.send(req))
            trials.start(origin, alias, req) { onion }
            remote.listener.onOpen(remote, Response.Builder().request(remote.request())
                .protocol(Protocol.HTTP_1_1).code(101).message("").build())
        }
    }

    @Test fun onlyCorrelatedEvidenceSelectsAnAliasAndTheTemporarySocketCloses() = runTest {
        val f = Fixture(this)
        f.begin()
        f.remote.listener.onMessage(f.remote, """["EOSE","other"]""")
        f.remote.listener.onMessage(f.remote, """["EVENT","onion-check",{}]""")
        runCurrent()
        assertNull(f.discovery.verified(url))
        f.remote.listener.onMessage(f.remote, eose)
        runCurrent()
        assertEquals(alias, f.discovery.verified(url))
        assertEquals(RelayState.DISCONNECTED, f.onion.state.value)
        assertEquals(listOf(req), f.exit.sent)
        assertEquals(listOf(bounded), f.remote.sent)
    }

    @Test fun selectedDuringVerificationTakesOverEvenAfterFifteenSeconds() = runTest {
        val f = Fixture(this)
        var selected = false
        var promoted = false
        val trial = RelayOnionReads(Any(), this, { _, _ -> false }, { _, _ -> true }, f.discovery,
            isSelected = { selected }, promote = { _, _ -> promoted = true; true })
        f.origin.send(req)
        trial.start(f.origin, alias, req) { f.onion }
        advanceTimeBy(15_000)
        selected = true
        f.remote.listener.onMessage(f.remote, eose)
        runCurrent()
        assertTrue(promoted)
        trial.cancel(url, "live")
        assertFalse(f.onion.state.value == RelayState.DISCONNECTED)
        f.onion.close()
    }

    @Test fun silentOrAuthRequiringAliasCannotDelayTheReadOrReceiveWrites() = runTest {
        for (challenge in listOf(null, """["AUTH","challenge"]""", """["CLOSED","onion-check","auth-required: sign"]""")) {
            val f = Fixture(this)
            f.begin()
            assertEquals(listOf(req), f.exit.sent)
            assertNotNull(f.origin.requests.request("live"))
            val write = """["EVENT",{"id":"signed"}]"""
            assertTrue(f.origin.send(write))
            challenge?.let { f.remote.listener.onMessage(f.remote, it) }
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(listOf(req, write), f.exit.sent)
            assertEquals(listOf(bounded), f.remote.sent)
            assertNull(f.discovery.verified(url))
            assertEquals(RelayState.DISCONNECTED, f.onion.state.value)
            assertFalse(f.onion.send("""["AUTH",{}]"""))
        }
    }

    @Test fun transportTimeoutDuringProofRetainsTheAdvertisedEndpoint() = runTest {
        val f = Fixture(this)
        f.begin()
        f.remote.listener.onFailure(f.remote, java.net.SocketTimeoutException(), null)
        runCurrent()
        val entry = NostrJson.parseToJsonElement(f.discovery.encode()).jsonObject.getValue(url).jsonObject
        assertEquals(alias, entry["endpoint"]?.jsonPrimitive?.content)
        assertEquals(3_600_000L, entry.getValue("retryAt").jsonPrimitive.long)
        assertNotNull(f.origin.requests.request("live"))
    }

    @Test fun pooledOnionTimeoutKeepsTheAddressForDemandAfterCooldown() = runTest {
        val context = object : android.content.ContextWrapper(null) {}
        val store = RelayCapabilitiesStore(context, NetworkMonitor(context)) { TorRelayCooldowns() }
        val writer = store.javaClass.getDeclaredField("persistenceScope").apply { isAccessible = true }
        (writer.get(store) as kotlinx.coroutines.CoroutineScope).cancel()
        val now = System.currentTimeMillis()
        store.onionDiscovery.restore("""{"$url":{"endpoint":"$alias","expires":${now + 86_400_000},"verified":true}}""")
        val fake = AdmissionSocket()
        val lane = RouteLane(1, 0, false, {}).apply { open(NetworkRoute.Tor) }
        val socket = object : RoutedWebSocket, okhttp3.WebSocket by fake {
            override val lane = lane
            override val usesTorTimeouts = true
        }
        val conn = RelayConnection(url, okhttp3.WebSocket.Factory { _, listener ->
            fake.listener = listener
            socket
        }, store, dialUrl = alias)
        conn.connect()
        fake.listener.onFailure(socket, java.net.SocketTimeoutException(), null)
        val restored = RelayOnionDiscovery(this, {}, { now + 3_601_000 })
        restored.restore(store.onionDiscovery.encode())
        assertNull(store.onionDiscovery.verified(url))
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { error("Repeated header lookup") }.build()
        assertEquals(alias, restored.endpoint(url, http) { true })
    }

    @Test fun cancelledBlockedOrRetiredReadCannotInstallAnAlias() = runTest {
        for (reason in listOf("close", "blocked", "retired")) {
            val f = Fixture(this)
            f.begin()
            when (reason) {
                "close" -> f.trials.cancel(url, "live")
                "blocked" -> f.trials.blocked(setOf(url, alias))
                else -> f.active = false
            }
            f.remote.listener.onMessage(f.remote, eose)
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(listOf(req), f.exit.sent)
            assertNull(f.discovery.verified(url))
        }
    }

    @Test fun onionIndicatorFollowsAdmittedLiveReadsOnOnlyItsSocket() {
        assertNull(RelayRequestAdmission().hasLiveRead)
        val admission = RelayRequestAdmission(observeLiveReads = true)
        val shown = requireNotNull(admission.hasLiveRead)
        assertFalse(shown.value)
        assertFalse(admission.send(req, liveRead = true) { false })
        admission.send(req) { true }
        assertFalse(shown.value)
        admission.send(req, liveRead = true) { true }
        val original = admission.request("live")!!
        assertTrue(shown.value)
        admission.send(req, liveRead = true) { true }
        admission.close(original)
        assertTrue(shown.value)
        admission.close(admission.request("live")!!)
        assertFalse(shown.value)
        admission.send(req, liveRead = true) { true }
        admission.send("""["CLOSE","live"]""") { false }
        assertFalse(shown.value)
        admission.send(req, liveRead = true) { true }
        admission.clear()
        assertFalse(shown.value)
    }

    private fun AdmissionSocket.open() {
        listener.onOpen(this, Response.Builder().request(request()).protocol(Protocol.HTTP_1_1).code(101).message("").build())
    }

    @Test fun verifiedOnionOnAPinnedOriginDoesNotChurnTrialSockets() = runTest {
        val f = Fixture(this)
        f.discovery.confirm(url, alias)
        f.origin.requests.keepOrigin()
        val trial = RelayOnionReads(Any(), this, { _, _ -> false }, { _, _ -> true }, f.discovery,
            isSelected = { true }, canTryVerified = { it.requests.canReplayAll { true } })
        repeat(3) {
            assertTrue(f.origin.send(req))
            trial.start(f.origin, alias, req) { error("Opened a redundant trial on a pinned origin") }
        }
        assertEquals(3, f.exit.sent.size)
    }

    @Test fun finishingPinnedWorkWakesOnlyTheCurrentSelectedReadOnce() = runTest {
        for (cancel in listOf(false, true)) {
            val f = Fixture(this)
            f.discovery.confirm(url, alias)
            var eligible = false
            var starts = 0
            val reads = RelayOnionReads(Any(), this, { _, _ -> false }, { _, _ -> true }, f.discovery,
                isSelected = { true }, canTryVerified = { eligible })
            f.origin.send(req)
            reads.start(f.origin, alias, req) { starts++; f.onion }
            reads.ownerFinished(f.origin)
            assertEquals(0, starts)
            if (cancel) reads.cancel(url, "live")
            eligible = true
            reads.ownerFinished(f.onion)
            assertEquals(0, starts)
            repeat(2) { reads.ownerFinished(f.origin) }
            assertEquals(if (cancel) 0 else 1, starts)
            reads.cancel(url)
            runCurrent()
        }
    }

    @Test fun verifiedSocketWaitsForBusyReadsAndTransfersOnlyTheLiveFeed() = runTest {
        val f = Fixture(this)
        val oneshot = """["REQ","cards",{"limit":1}]"""
        val count = """["COUNT","count",{"kinds":[1]}]"""
        val trial = RelayOnionReads(Any(), this, { _, _ -> false }, { _, _ -> true }, f.discovery,
            isSelected = { true }, canTryVerified = { it.requests.canReplayAll(waitForCount = true) { true } },
            hasOutstandingReads = { it.requests.request("cards") != null || it.requests.hasPendingCount() },
            promote = { origin, onion ->
                origin.requests.retireAfterReplay { ids -> ids == setOf("live") && onion.send(req, liveRead = true) }
            })
        f.origin.send(req)
        f.origin.send(oneshot)
        f.origin.send(count)
        trial.start(f.origin, alias, req) { f.onion }
        f.remote.listener.onMessage(f.remote, eose)
        runCurrent()
        assertTrue(trial.holdsNewOneShots(f.origin))
        assertFalse(trial.holdsNewOneShots(f.onion))
        assertFalse(req in f.remote.sent)
        f.origin.send("""["CLOSE","cards"]""")
        f.origin.requests.finishCount("count")
        trial.drained(f.origin)
        runCurrent()
        assertFalse(trial.holdsNewOneShots(f.origin))
        assertEquals(listOf(bounded, """["CLOSE","onion-check"]""", req), f.remote.sent)
        trial.cancel(url)
        assertNotNull(f.onion.requests.request("live"))
    }

    @Test fun timeoutOrCancellationOfDrainResumesThePreviousQueueOnce() = runTest {
        for (cancel in listOf(false, true)) {
            val f = Fixture(this)
            var released = 0
            val trial = RelayOnionReads(Any(), this, { _, _ -> false }, { _, _ -> true }, f.discovery,
                isSelected = { true }, canTryVerified = { true }, hasOutstandingReads = { true },
                resumeQueued = { released++ })
            f.origin.send(req)
            trial.start(f.origin, alias, req) { f.onion }
            f.remote.listener.onMessage(f.remote, eose)
            runCurrent()
            assertTrue(trial.holdsNewOneShots(f.origin))
            if (cancel) trial.cancel(url) else advanceTimeBy(5_001)
            runCurrent()
            assertFalse(trial.holdsNewOneShots(f.origin))
            assertEquals(1, released)
            assertNotNull(f.origin.requests.request("live"))
            assertEquals(RelayState.DISCONNECTED, f.onion.state.value)
        }
    }

    @Test fun aWarmVerifiedSocketTakesOverTheSameOpenRead() {
        val exit = AdmissionSocket()
        val remote = AdmissionSocket()
        val registry = RelayConnectionRegistry(Any()) { exit.connection(url) }
        val origin = registry.acquire(url, { true }, { true })!!.connection
        val onion = remote.connection(url)
        exit.open()
        remote.open()
        check(origin.send(req))
        val progress = """["REQ","live",{"kinds":[1],"since":123}]"""
        assertTrue(registry.promote(origin, onion) { id -> progress.takeIf { id == "live" } })
        assertSame(onion, registry.connections.getValue(url))
        assertEquals(listOf(progress), remote.sent)
        assertFalse(origin.isConnected)
        assertNotNull(onion.requests.request("live"))
    }

    @Test fun aPendingPublicationCountOrFiniteReadKeepsItsOrigin() {
        val exit = AdmissionSocket()
        val remote = AdmissionSocket()
        val registry = RelayConnectionRegistry(Any()) { exit.connection(url) }
        val origin = registry.acquire(url, { true }, { true })!!.connection
        val onion = remote.connection(url)
        exit.open()
        remote.open()
        val eventId = "a".repeat(64)
        origin.send(req)
        origin.send("""["EVENT",{"id":"$eventId"}]""")
        fun move() = registry.promote(origin, onion) { id -> if (id == "live") req else null }
        assertFalse(move())
        origin.requests.consumePublication(eventId)
        origin.send("""["COUNT","count",{}]""")
        assertFalse(move())
        origin.requests.finishCount("count")
        origin.send("""["REQ","one-shot",{}]""")
        assertFalse(move())
        assertSame(origin, registry.connections.getValue(url))
        origin.send("""["CLOSE","one-shot"]""")
        assertTrue(move())
        assertFalse(remote.sent.any { it.startsWith("[\"COUNT\"") || it.startsWith("[\"EVENT\"") })
    }

    @Test fun aVerifiedAlternativeReplacesOnlyAnIdleOrigin() {
        val exit = AdmissionSocket()
        val remote = AdmissionSocket()
        var verified = false
        val registry = RelayConnectionRegistry(Any()) { if (verified) remote.connection(url) else exit.connection(url) }
        fun acquire() = registry.acquire(url, { true }, { true }, preferReplacement = { verified })!!.connection
        val origin = acquire()
        origin.send(req)
        verified = true
        assertSame(origin, acquire())
        origin.send("""["CLOSE","live"]""")
        assertNotSame(origin, acquire())
        assertEquals(setOf(url), registry.connections.keys)
        assertEquals(RelayState.DISCONNECTED, origin.state.value)
    }
}
