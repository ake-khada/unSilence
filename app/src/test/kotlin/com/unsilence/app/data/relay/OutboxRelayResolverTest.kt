package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.RelayMonitorEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OutboxRelayResolverTest {

    private lateinit var metadata: FakeMetadata
    private lateinit var resolver: OutboxRelayResolver

    @Before
    fun setUp() {
        metadata = FakeMetadata()
        resolver = OutboxRelayResolver(metadata)
    }

    private val defaultConfig = OutboxRelayResolver.Config(
        kinds = listOf(1, 6, 20, 21, 30023),
        limit = 300,
    )

    private fun hexPubkey(i: Int): String = "%064x".format(i)

    // ── resolveFollowing ─────────────────────────────────────────────────

    @Test fun `a selected onion gets exactly one single relay subscription`() {
        val url = "ws://" + "a".repeat(54) + "ad.onion"
        assertEquals(listOf(url), resolver.resolveSingleRelay(url, defaultConfig).single().urls)
    }

    @Test
    fun `resolveFollowing returns empty for empty authors`() {
        val result = resolver.resolveFollowing(
            authors = emptySet(),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )
        assertEquals(0, result.size)
    }

    @Test
    fun `resolveFollowing produces per-relay SubRequests`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://shared.example", "wss://r1.example"))
        metadata.setWriteRelays("b".repeat(64), listOf("wss://shared.example", "wss://r2.example"))
        metadata.setWriteRelays("c".repeat(64), listOf("wss://shared.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64), "b".repeat(64), "c".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // 1 fallback + 3 write relays = 4 SubRequests
        assertEquals(4, result.size)

        // Each SubRequest has exactly 1 URL
        assertTrue(result.all { it.urls.size == 1 })

        // Fallback relay has all 3 authors
        val fallback = result.first { it.urls[0] == "wss://global.example" }
        assertEquals(3, fallback.filter.authors?.size)

        // shared.example has all 3 authors
        val shared = result.first { it.urls[0] == "wss://shared.example" }
        assertEquals(3, shared.filter.authors?.size)

        // r1 has only "a"
        val r1 = result.first { it.urls[0] == "wss://r1.example" }
        assertEquals(1, r1.filter.authors?.size)
        assertTrue(r1.filter.authors!!.contains("a".repeat(64)))

        // r2 has only "b"
        val r2 = result.first { it.urls[0] == "wss://r2.example" }
        assertEquals(1, r2.filter.authors?.size)
        assertTrue(r2.filter.authors!!.contains("b".repeat(64)))
    }

    @Test
    fun `resolveFollowing takes top 4 write relays per author`() {
        val relays = (1..8).map { "wss://r$it.example" }
        metadata.setWriteRelays("a".repeat(64), relays)

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // 1 fallback + 4 write = 5 SubRequests
        assertEquals(5, result.size)
        assertTrue(result.all { it.urls.size == 1 })
    }

    @Test
    fun `resolveFollowing skips blocked relays`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://blocked.example", "wss://ok.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = setOf("wss://blocked.example"),
            config = defaultConfig,
        )

        val allUrls = result.flatMap { it.urls }.toSet()
        assertTrue(allUrls.contains("wss://ok.example"))
        assertTrue(allUrls.contains("wss://global.example"))
        assertFalse(allUrls.contains("wss://blocked.example"))
    }

    @Test
    fun `resolveFollowing does not exclude slow relays`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://slow.example", "wss://ok.example"))
        metadata.setRtt("wss://slow.example", 2000)
        metadata.setRtt("wss://ok.example", 80)

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        val allUrls = result.flatMap { it.urls }.toSet()
        assertTrue(allUrls.contains("wss://ok.example"))
        assertTrue(allUrls.contains("wss://slow.example"))
    }

    @Test
    fun `resolveFollowing keeps unmonitored relays`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://unknown.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        val allUrls = result.flatMap { it.urls }.toSet()
        assertTrue(allUrls.contains("wss://unknown.example"))
    }

    @Test
    fun `resolveFollowing falls back when no authors have write relays`() {
        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64), "b".repeat(64)),
            fallbackRelays = listOf("wss://fallback.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // Only 1 fallback SubRequest, no write relays
        assertEquals(1, result.size)
        assertEquals(listOf("wss://fallback.example"), result[0].urls)
        assertEquals(2, result[0].filter.authors?.size)
    }

    @Test
    fun `resolveFollowing fallback has all authors and write has subset`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://known.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64), "b".repeat(64)),
            fallbackRelays = listOf("wss://fallback.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // 1 fallback + 1 write = 2 SubRequests
        assertEquals(2, result.size)

        // Fallback has ALL authors
        val fallback = result.first { it.urls[0] == "wss://fallback.example" }
        assertEquals(2, fallback.filter.authors?.size)

        // Write relay has only its covered author
        val write = result.first { it.urls[0] == "wss://known.example" }
        assertEquals(1, write.filter.authors?.size)
        assertTrue(write.filter.authors!!.contains("a".repeat(64)))
    }

    @Test
    fun `resolveFollowing deduplicates write relay that matches fallback`() {
        metadata.setWriteRelays("a".repeat(64), listOf("wss://global.example", "wss://other.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("a".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // Fallback already covers global.example — only 1 fallback + 1 other = 2
        assertEquals(2, result.size)
        val urls = result.map { it.urls[0] }.toSet()
        assertEquals(setOf("wss://global.example", "wss://other.example"), urls)
    }

    @Test
    fun `resolveFollowing prunes write relays beyond 10 by coverage`() {
        // 15 unique relays. r0 covers 5 authors, r1-r14 each cover 1 unique author.
        for (i in 0 until 5) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://r0.example", "wss://r${i + 1}.example"))
        }
        for (i in 5 until 15) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://r${i + 1}.example"))
        }
        val authors = (0 until 15).map { hexPubkey(it) }.toSet()

        val result = resolver.resolveFollowing(
            authors = authors,
            fallbackRelays = listOf("wss://fallback.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // 1 fallback + max 10 write = 11 SubRequests
        val fallbackCount = result.count { it.urls[0] == "wss://fallback.example" }
        val writeCount = result.size - fallbackCount
        assertEquals(1, fallbackCount)
        assertTrue("write relays should be capped at 10, got $writeCount", writeCount <= 10)

        // r0 should be selected (covers 5 authors — highest coverage)
        val writeUrls = result.filter { it.urls[0] != "wss://fallback.example" }.map { it.urls[0] }
        assertTrue("highest-coverage relay should be selected", writeUrls.contains("wss://r0.example"))
    }

    @Test
    fun `resolveFollowing authors are sorted in each SubRequest`() {
        metadata.setWriteRelays("c".repeat(64), listOf("wss://shared.example"))
        metadata.setWriteRelays("a".repeat(64), listOf("wss://shared.example"))
        metadata.setWriteRelays("b".repeat(64), listOf("wss://shared.example"))

        val result = resolver.resolveFollowing(
            authors = setOf("c".repeat(64), "a".repeat(64), "b".repeat(64)),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        for (sr in result) {
            val authors = sr.filter.authors!!
            assertEquals("authors should be sorted in SubRequest for ${sr.urls}", authors.sorted(), authors)
        }
    }

    @Test
    fun `resolveFollowing no pruning when 10 or fewer write relays`() {
        for (i in 0 until 10) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://r$i.example"))
        }
        val authors = (0 until 10).map { hexPubkey(it) }.toSet()

        val result = resolver.resolveFollowing(
            authors = authors,
            fallbackRelays = listOf("wss://fallback.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        // 1 fallback + 10 write = 11 (no pruning needed)
        assertEquals(11, result.size)
    }

    // ── resolveGlobal ────────────────────────────────────────────────────

    @Test
    fun `following caps and fast tiers use stable latency ordering`() {
        val urls = listOf("wss://slow.example", "wss://b.example", "wss://a.example",
            "wss://fast.example", "wss://invalid-rtt.example", "wss://z.example")
        metadata.setRtt("wss://slow.example", 1000)
        metadata.setRtt("wss://fast.example", 20)
        metadata.setRtt("wss://invalid-rtt.example", -1)
        fun resolve(order: List<String>): List<SubRequest> {
            metadata.setWriteRelays("author", order)
            return resolver.resolveFollowing(setOf("author"), emptyList(), emptySet(), defaultConfig)
        }
        val result = resolve(urls)
        assertEquals(result, resolve(urls.reversed()))
        // Selection/tiering uses latency; emitted requests retain their stable URL ordering.
        assertEquals(listOf("wss://a.example", "wss://b.example", "wss://fast.example", "wss://invalid-rtt.example"),
            result.flatMap { it.urls })
        assertEquals(listOf(SubTier.FAST, SubTier.FAST, SubTier.FAST, SubTier.SLOW), result.map { it.tier })
    }

    @Test
    fun `coverage wins over latency and blocked fallbacks stay excluded`() {
        metadata.setWriteRelays("a", listOf("wss://shared.example", "wss://fast.example"))
        metadata.setWriteRelays("b", listOf("wss://shared.example"))
        metadata.setRtt("wss://shared.example", 2000)
        metadata.setRtt("wss://fast.example", 10)
        assertEquals(setOf("wss://shared.example"), resolver.selectOutboxRelays(
            setOf("b", "a"), emptySet(), maxRelays = 1))
        assertTrue(resolver.resolveEngagementRelays("missing", emptyList(), GLOBAL_RELAY_URLS.toSet()).isEmpty())
    }

    @Test
    fun `resolveGlobal returns single SubRequest with read relays`() {
        val result = resolver.resolveGlobal(
            readRelays = listOf("wss://a.example", "wss://b.example"),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        assertEquals(1, result.size)
        assertEquals(2, result[0].urls.size)
        assertEquals(null, result[0].filter.authors)
    }

    @Test
    fun `resolveGlobal falls back when no read relays configured`() {
        val result = resolver.resolveGlobal(
            readRelays = emptyList(),
            fallbackRelays = listOf("wss://global.example"),
            blockedRelays = emptySet(),
            config = defaultConfig,
        )

        assertEquals(1, result.size)
        assertEquals(listOf("wss://global.example"), result[0].urls)
    }

    @Test
    fun `resolveGlobal filters blocked relays`() {
        val result = resolver.resolveGlobal(
            readRelays = listOf("wss://blocked.example", "wss://ok.example"),
            fallbackRelays = listOf("wss://fallback.example"),
            blockedRelays = setOf("wss://blocked.example"),
            config = defaultConfig,
        )

        assertEquals(1, result.size)
        assertEquals(listOf("wss://ok.example"), result[0].urls)
    }

    @Test
    fun `resolveSingleRelay returns single SubRequest`() {
        val result = resolver.resolveSingleRelay(
            url = "wss://r.example",
            config = defaultConfig,
        )

        assertEquals(1, result.size)
        assertEquals(listOf("wss://r.example"), result[0].urls)
    }

    // ── selectOutboxRelays ──────────────────────────────────────────────

    @Test
    fun `selectOutboxRelays caps at maxRelays`() {
        // 100 follows, each with a unique write relay → 100 candidates
        for (i in 0 until 100) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://relay-$i.example"))
        }
        val result = resolver.selectOutboxRelays(
            follows = (0 until 100).map { hexPubkey(it) }.toSet(),
            blockedRelays = emptySet(),
            maxRelays = 40,
        )
        assertTrue("should be capped at 40, was ${result.size}", result.size <= 40)
    }

    @Test
    fun `selectOutboxRelays achieves 95 percent coverage`() {
        // 20 follows, 5 relays — each relay covers 4 unique follows
        for (i in 0 until 20) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://relay-${i / 4}.example"))
        }
        val result = resolver.selectOutboxRelays(
            follows = (0 until 20).map { hexPubkey(it) }.toSet(),
            blockedRelays = emptySet(),
            maxRelays = 40,
        )
        // 5 relays cover all 20 follows → should select all 5
        assertEquals(5, result.size)
    }

    @Test
    fun `selectOutboxRelays prefers high-coverage relays`() {
        // relay-big covers 10 follows, relay-small covers 1
        for (i in 0 until 10) {
            metadata.setWriteRelays(hexPubkey(i), listOf("wss://relay-big.example"))
        }
        metadata.setWriteRelays(hexPubkey(10), listOf("wss://relay-small.example"))

        val result = resolver.selectOutboxRelays(
            follows = (0 until 11).map { hexPubkey(it) }.toSet(),
            blockedRelays = emptySet(),
            maxRelays = 2,
        )
        assertTrue("relay-big should be selected", "wss://relay-big.example" in result)
    }

    @Test
    fun `selectOutboxRelays empty follows returns empty`() {
        val result = resolver.selectOutboxRelays(
            follows = emptySet(),
            blockedRelays = emptySet(),
        )
        assertTrue(result.isEmpty())
    }
}

class FakeMetadata : RelayMetadataSource {
    private val writeRelays = HashMap<String, List<String>>()
    private val monitors = HashMap<String, RelayMonitorEntity>()

    fun setWriteRelays(pubkey: String, relays: List<String>) {
        writeRelays[pubkey] = relays
    }

    fun setRtt(url: String, rtt: Int) {
        monitors[url] = RelayMonitorEntity(
            relayUrl = url,
            rttRead = rtt,
            monitorPubkey = "monitor",
            createdAt = 1L,
        )
    }

    override fun writeRelaysFor(pubkey: String): List<String> =
        writeRelays[pubkey] ?: emptyList()

    override fun getRelayMonitors(): Map<String, RelayMonitorEntity> = monitors.toMap()
}
