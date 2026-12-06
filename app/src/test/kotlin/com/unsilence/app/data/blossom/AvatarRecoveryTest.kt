package com.unsilence.app.data.blossom

import com.unsilence.app.data.network.transport.withTransportPolicies
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.relay.stubTimelineServiceProvider
import dagger.Lazy
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class AvatarRecoveryTest {
    private val author = "ab".repeat(32)
    private val bytes = "synthetic avatar body".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val url = "https://original.example/$hash.gif"
    private val blob = AvatarFallbackPolicy.blob(url)!!

    private val mirror = "http://mirror.onion/copy"

    private fun profile(tags: List<List<String>>, timestamp: Long = 1, picture: String = url) =
        event("profile-$timestamp", 0, """{"picture":"$picture"}""", tags).copy(createdAt = timestamp)

    @Test fun `profile mirror is tried before the author server`() = fixture { f ->
        f.store.insert(profile(listOf(listOf("imeta", "url $url", "x ${hash.uppercase()}", "fallback $mirror"))))
        f.store.insert(event("servers", 10063, tags = listOf(listOf("server", "http://declared.onion"))))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        assertArrayEquals(bytes, f.recovery.recover(author, url, blob)?.bytes)
        assertEquals(mirror, f.server.takeRequest().path)
        assertEquals(1, f.server.requestCount)
    }

    @Test fun `new signed mirror can recover after a miss and wrong bytes cannot win`() = fixture { f ->
        f.store.insert(event("servers", 10063, tags = listOf(listOf("server", "http://old.onion"))))
        f.server.enqueue(MockResponse().setResponseCode(404))
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals("http://old.onion/$hash.gif", f.server.takeRequest().path)
        val other = "http://other.onion/picture"
        f.store.insert(profile(listOf(listOf("imeta", "url $url", "x $hash", "fallback $mirror", "fallback $other"))))
        f.server.enqueue(MockResponse().setBody("incorrect bytes"))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        assertArrayEquals(bytes, f.recovery.recover(author, url, blob)?.bytes)
        assertEquals(mirror, f.server.takeRequest().path)
        assertEquals(other, f.server.takeRequest().path)
    }

    @Test fun `unrelated ambiguous and incomplete image hints yield no requests`() = fixture { f ->
        val tags = listOf(
            listOf("imeta", "url $url", "fallback $mirror"),
            listOf("imeta", "url $url", "x ${"0".repeat(64)}", "fallback $mirror"),
            listOf("imeta", "url $url/other", "x $hash", "fallback $mirror"),
            listOf("imeta", "url $url", "url $url/other", "x $hash", "fallback $mirror"),
            listOf("imeta", "url $url", "x $hash", "x different", "fallback $mirror"),
        )
        f.store.insert(profile(tags))
        assertNull(f.recovery.recover(author, url, blob))
        f.store.insert(profile(listOf(listOf("imeta", "url $url", "x $hash", "fallback $mirror")), 2, "$url/new"))
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals(0, f.server.requestCount)
    }

    @Test fun `mirror selection skips unsafe original and duplicate locations before counting the cap`() = fixture { f ->
        val mirrorWithQuery = "$mirror?version=2"
        val fields = listOf(url, "https://127.0.0.1/image", "https://user:pass@bad.example/image",
            "https://bad.example/image#fragment", "http://clear.example/a", mirrorWithQuery, mirrorWithQuery,
            "http://two.onion/image", "http://three.onion/image", "http://four.onion/image")
        f.store.insert(profile(listOf(listOf("imeta", "url $url", "x $hash") + fields.map { "fallback $it" })))
        repeat(3) { f.server.enqueue(MockResponse().setResponseCode(404)) }
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals(3, f.server.requestCount)
        assertEquals(listOf(mirrorWithQuery, "http://two.onion/image", "http://three.onion/image"),
            List(3) { f.server.takeRequest().path })
    }

    @Test fun `failed attempt is not repeated and a later declared list can recover`() = fixture { f ->
        f.store.insert(event("list", 10063, tags = listOf(listOf("server", "http://dead.onion"))))
        f.server.enqueue(MockResponse().setResponseCode(404))
        assertNull(f.recovery.recover(author, url, blob))
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals(1, f.server.requestCount)
        f.store.insert(event("new-list", 10063, tags = listOf(listOf("server", "http://good.onion"))).copy(createdAt = 2))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        assertArrayEquals(bytes, f.recovery.recover(author, url, blob)!!.bytes)
        assertEquals(2, f.server.requestCount)
    }

    @Test fun `simultaneous cards coalesce while account teardown cancels old work`() = fixture { f ->
        f.store.insert(event("list", 10063, tags = listOf(listOf("server", "http://declared.onion"))))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)).setBodyDelay(250, TimeUnit.MILLISECONDS))
        coroutineScope {
            val first = async { f.recovery.recover(author, url, blob) }
            val second = async { f.recovery.recover(author, url, blob) }
            assertArrayEquals(first.await()!!.bytes, second.await()!!.bytes)
        }
        assertEquals(1, f.server.requestCount)
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)).setBodyDelay(3, TimeUnit.SECONDS))
        coroutineScope {
            val old = async { f.recovery.recover(author, url, blob) }
            withContext(Dispatchers.IO) { while (f.server.requestCount < 2) Thread.sleep(5) }
            f.gate.invalidateSession(); f.recovery.clear()
            try { old.await(); fail("old account work must cancel") } catch (_: CancellationException) { }
        }
    }

    @Test fun `disposing the first card does not cancel a visible card sharing recovery`() = fixture { f ->
        f.store.insert(event("list", 10063, tags = listOf(listOf("server", "http://declared.onion"))))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)).setBodyDelay(1, TimeUnit.SECONDS))
        f.server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        coroutineScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) { f.recovery.recover(author, url, blob) }
            withContext(Dispatchers.IO) { assertNotNull(f.server.takeRequest(3, TimeUnit.SECONDS)) }
            // UNDISPATCHED reaches the existing deferred before cancellation, without a timing guess.
            val visible = async(start = CoroutineStart.UNDISPATCHED) { f.recovery.recover(author, url, blob) }
            first.cancelAndJoin()
            assertArrayEquals(bytes, visible.await()!!.bytes)
        }
        assertEquals(2, f.server.requestCount)
    }

    @Test fun `many broken avatar hashes back off the same unreachable host`() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        fixture(configure = { addInterceptor {
            calls.incrementAndGet()
            throw java.net.UnknownHostException("synthetic unavailable host")
        } }) { f ->
            repeat(20) { i ->
                val differentAuthor = i.toString(16).padStart(64, 'a')
                f.store.insert(event("list-$i", 10063, tags = listOf(listOf("server", "http://dead.onion"))).copy(pubkey = differentAuthor))
                val original = "https://original.example/${i.toString(16).padStart(64, '0')}.gif"
                assertNull(f.recovery.recover(differentAuthor, original, AvatarFallbackPolicy.blob(original)!!))
            }
            assertEquals(1, calls.get())
            assertEquals(0, f.server.requestCount)
        }
    }

    @Test fun `fast failures cannot exceed six candidate attempts`() = fixture { f ->
        f.store.insert(event("list", 10063, tags = (1..5).map { listOf("server", "http://declared$it.onion") }))
        f.store.insert(profile(listOf(listOf("imeta", "url $url", "x $hash") +
            (1..5).map { "fallback http://mirror$it.onion/image" })))
        repeat(7) { f.server.enqueue(MockResponse().setResponseCode(404)) }
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals(6, f.server.requestCount)
        assertEquals((1..3).map { "http://mirror$it.onion/image" } + (1..3).map { "http://declared$it.onion/$hash.gif" },
            List(6) { f.server.takeRequest().path })
    }

    @Test fun `loaded media and imeta without the digest do not supply recovery hints`() = fixture { f ->
        f.store.insert(event("media", 1, "https://inferred.example/$hash.gif"))
        f.store.insert(event("profile", 0, """{"picture":"$url"}""",
            listOf(listOf("imeta", "url $url", "fallback http://explicit.onion/$hash.gif"))))
        assertNull(f.recovery.recover(author, url, blob))
        assertEquals(0, f.server.requestCount)
    }

    private fun event(id: String, kind: Int, content: String = "", tags: List<List<String>> = emptyList()) = NostrEvent(
        id, author, kind, content, 1L, tags, "", "wss://relay.example", null, null, false, null, 1L, mutableSetOf())
    private data class Fixture(val server: MockWebServer, val store: MemoryEventStore,
        val gate: InitGate, val recovery: AvatarRecovery)
    private fun fixture(configure: OkHttpClient.Builder.() -> Unit = {}, block: suspend (Fixture) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
            val gate = InitGate().apply { beginSession("test") }
            val client = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port)))
                .dns { error("No external network") }.apply(configure).build()
            val recovery = AvatarRecovery(Lazy { store }, gate, client.withTransportPolicies().avatar)
            try { withTimeout(10_000) { block(Fixture(server, store, gate, recovery)) } }
            finally { recovery.clear(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow() }
        }
    }
}
