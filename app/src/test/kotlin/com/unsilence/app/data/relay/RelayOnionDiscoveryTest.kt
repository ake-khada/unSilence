package com.unsilence.app.data.relay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RelayOnionDiscoveryTest {
    private val relay = "wss://relay.example:7443/notes"
    private val host = "a".repeat(54) + "ad.onion"
    private val origin = requireNotNull(discoveryOrigin(relay))

    @Test fun leavingDuringHeadKeepsTheAdvertisementForReselection() = runBlocking {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val selected = java.util.concurrent.atomic.AtomicBoolean(true)
        val trials = AtomicInteger()
        val heads = AtomicInteger()
        val cache = RelayOnionDiscovery(this, {})
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            heads.incrementAndGet()
            started.countDown()
            check(finish.await(3, TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Onion-Location", "http://$host/notes").body("".toResponseBody()).build()
        }.build()
        assertNull(cache.endpoint(relay, client, learned = { trials.incrementAndGet() }, eligible = selected::get) { true })
        assertTrue(started.await(3, TimeUnit.SECONDS))
        selected.set(false)
        finish.countDown()
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
        assertEquals(0, trials.get())
        assertNull(cache.verified(relay))
        selected.set(true)
        assertEquals("ws://$host/notes", cache.endpoint(relay, client, eligible = selected::get) { true })
        assertEquals(1, heads.get())
    }

    @Test fun aLiveReadCanJoinDiscoveryAlreadyStartedOnItsSocket() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val learned = CompletableDeferred<String>()
        val calls = AtomicInteger()
        val cache = RelayOnionDiscovery(this, {})
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Onion-Location", "http://$host/notes").body("".toResponseBody()).build()
        }.build()
        cache.endpoint(relay, client) { true }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        cache.endpoint(relay, client, learned = { learned.complete(it) }) { true }
        release.countDown()
        assertEquals("ws://$host/notes", withTimeout(3_000) { learned.await() })
        assertEquals(1, calls.get())
    }

    @Test fun aSilentTrialRetriesTheKnownAddressAfterAnHourIncludingAfterRestart() {
        var time = 0L
        val alias = "ws://$host/notes"
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpired advertisement fetched again") }.build()
        runBlocking {
            val cache = RelayOnionDiscovery(this, {}, { time })
            cache.restore("""{"$relay":{"endpoint":"$alias","expires":86400000,"verified":true}}""")
            cache.failed(relay, alias, transient = true)
            val restored = RelayOnionDiscovery(this, {}, { time })
            restored.restore(cache.encode())
            assertNull(restored.verified(relay))
            time = 3_599_999L
            assertNull(restored.endpoint(relay, client) { true })
            time++
            assertEquals(alias, restored.endpoint(relay, client) { true })
        }
    }

    @Test fun exactServiceAndV3HostAreRequiredForEitherScheme() {
        assertEquals("ws://$host/notes", advertisedOnion(origin, "http://$host/notes"))
        assertEquals("wss://$host:8443/notes", advertisedOnion(origin, "https://$host:8443/notes"))
        for (invalid in listOf("https://$host/other", "https://relay.example/notes", "https://bad.onion/notes",
            "https://user@$host/notes", "http://$host/notes?a", "http://$host/notes#frag",
            "http://$host:65536/notes", "http://$host:/notes", "ws://$host/notes")) {
            assertNull(invalid, advertisedOnion(origin, invalid))
        }
        for (invalid in listOf("ws://relay.example", "wss://$host", "$relay?q", "$relay#f",
            "wss://user@relay.example", "wss://relay.local", "wss://relay.example/../notes")) {
            assertNull(invalid, discoveryOrigin(invalid))
        }
    }

    @Test fun staleLaneAndMultipleHeadersCannotInstallAnAlias() = runBlocking {
        for (retire in listOf(false, true)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val active = java.util.concurrent.atomic.AtomicBoolean(true)
            val worker = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job())
            val cache = RelayOnionDiscovery(worker, {})
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                started.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .addHeader("Onion-Location", "http://$host/notes").apply {
                        if (!retire) addHeader("Onion-Location", "https://$host/notes")
                    }.body("".toResponseBody()).build()
            }.build()
            assertNull(cache.endpoint(relay, client, active = active::get))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            if (retire) active.set(false)
            release.countDown()
            worker.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
            val saved = cache.encode()
            assertEquals(!retire, saved.contains(relay))
            assertFalse(saved.contains(host))
        }
    }

    @Test fun oneHeadPerOriginPersistsHitsAndMissesWithDistinctExpiries() = runBlocking {
        var time = 1_000L
        for (advertised in listOf(true, false)) {
            val calls = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val changed = CompletableDeferred<Unit>()
            val cache = RelayOnionDiscovery(this, { changed.complete(Unit) }, { time })
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                assertEquals(origin, chain.request().url)
                assertEquals("HEAD", chain.request().method)
                assertEquals("text/html", chain.request().header("Accept"))
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .apply { if (advertised) header("Onion-Location", "http://$host/notes") }
                    .body("".toResponseBody()).build()
            }.build()
            assertNull(cache.endpoint(relay, client) { true })
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            repeat(10) { assertNull(cache.endpoint(relay, client) { true }) }
            release.countDown()
            withTimeout(3000) { changed.await() }
            val alias = if (advertised) "ws://$host/notes" else null
            assertEquals(alias, cache.endpoint(relay, client) { true })
            assertNull(cache.verified(relay))
            if (alias != null) cache.confirm(relay, alias)
            val restored = RelayOnionDiscovery(this, {}, { time })
            restored.restore(cache.encode())
            assertEquals(alias, restored.verified(relay))
            assertEquals(alias, restored.endpoint(relay, client) { true })
            assertEquals(1, calls.get())
            time += (if (advertised) 1 else 7) * 86_400_000L
            val refreshed = CompletableDeferred<Unit>()
            val expired = RelayOnionDiscovery(this, { refreshed.complete(Unit) }, { time })
            expired.restore(cache.encode())
            assertNull(expired.endpoint(relay, client) { true })
            withTimeout(3000) { refreshed.await() }
            assertEquals(2, calls.get())
        }
    }
}
