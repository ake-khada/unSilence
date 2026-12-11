package com.unsilence.app.data.relay

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Guard tests for [normalizeRelayUrl]. The tab-crash input is the exact
 * regression lock for the FATAL EXCEPTION on profile open (malformed
 * relay URL "nostr.wine\twss" reached okhttp's URL builder).
 */
class NormalizeRelayUrlTest {

    @Test
    fun `remote hints and other authors relay lists exclude local destinations`() {
        val privateUrls = listOf(
            "wss://node.LOCAL", "wss://node.localhost", "wss://node.internal",
            "wss://node.lan", "wss://office.home.arpa", "wss://home.arpa",
            "wss://127.1", "wss://0177.0.0.1", "wss://0x7f.1", "wss://127.0x0.1",
            "wss://2130706433", "wss://0x7f.0.0.1", "wss://127.0.0.1", "wss://10.1.1.1", "wss://169.254.1.2",
            "wss://100.64.0.2", "wss://192.168.10.2", "wss://[::ffff:127.0.0.1]",
        )
        val public = "wss://relay.example:443/room"
        val hints = privateUrls + public
        org.junit.Assert.assertEquals(listOf(public), normalizedRelayTargets(hints))
        val tags = hints.map { listOf("r", it) }
        org.junit.Assert.assertEquals(listOf(public), parseNip65RelayTags(tags).map { it.url })
        assertNotNull(normalizeRelayEndpoint("wss://relay.lan"))
        assertNotNull(normalizeRelayUrl("wss://8.8.8.8:443"))
        assertNotNull(normalizeRelayUrl("wss://foo.internal.example"))
    }

    // ── Crash regression: embedded tab ────────────────────────────────

    @Test
    fun `only an explicitly supplied v3 onion may use ws`() {
        val label = "a".repeat(54) + "ad"
        val host = "$label.onion"
        org.junit.Assert.assertEquals("ws://$host:443/A?x=B", normalizeRelayEndpoint("WS://${host.uppercase()}:443/A?x=B"))
        assertNull(normalizeRelayUrl("ws://$host"))
        for (invalid in listOf(
            "ws://relay.example", "ws://$host.example", "ws://relay.$host", "ws://short.onion",
            "ws://$host:0", "ws://$host:65536", "ws://$host:", "ws://user@$host",
            "ws://$host/#fragment", "ws://$host/%0a", "ws://${label.drop(1)}9.onion",
            "ws://${label.dropLast(1)}a.onion", "https://ws://$host",
        )) assertNull(invalid, normalizeRelayEndpoint(invalid))
    }

    @Test
    fun `rejects url with embedded tab - the crash input`() {
        assertNull(normalizeRelayUrl("wss://nostr.wine\twss"))
    }

    @Test
    fun `rejects bare host with embedded tab`() {
        assertNull(normalizeRelayUrl("nostr.wine\twss"))
    }

    // ── Internal whitespace and control chars ─────────────────────────

    @Test
    fun `rejects url with internal space`() {
        assertNull(normalizeRelayUrl("wss://nostr .wine"))
    }

    @Test
    fun `rejects url with internal newline`() {
        assertNull(normalizeRelayUrl("wss://nostr\nwine"))
    }

    @Test
    fun `rejects url with internal carriage return`() {
        assertNull(normalizeRelayUrl("wss://relay\r.damus.io"))
    }

    @Test
    fun `rejects url with null byte`() {
        assertNull(normalizeRelayUrl("wss://relay.damus.io\u0000"))
    }

    @Test
    fun `rejects percent encoded space joining multiple relay urls`() {
        assertNull(normalizeRelayUrl("wss://nos.lol/%20wss://relay.damus.io/%20wss://nostr.wine"))
    }

    @Test
    fun `rejects percent encoded control character`() {
        assertNull(normalizeRelayUrl("wss://relay.damus.io/%0a"))
    }

    @Test
    fun `rejects empty user info before host`() {
        assertNull(normalizeRelayUrl("wss://@nos.lol"))
    }

    // ── Valid URLs still pass ─────────────────────────────────────────

    @Test
    fun `accepts valid wss relay`() {
        assertNotNull(normalizeRelayUrl("wss://nostr.wine"))
    }

    @Test
    fun `accepts valid relay with trailing slash`() {
        assertNotNull(normalizeRelayUrl("wss://relay.damus.io/"))
    }

    @Test
    fun `accepts valid relay subpath`() {
        assertNotNull(normalizeRelayUrl("wss://relay.example.com/tenant"))
    }

    @Test
    fun `accepts bare host and prepends wss`() {
        val result = normalizeRelayUrl("relay.damus.io")
        assertNotNull(result)
        assert(result!!.startsWith("wss://"))
    }

    @Test
    fun `trims surrounding whitespace before validation`() {
        // Leading/trailing whitespace is trimmed — not internal, so it passes
        assertNotNull(normalizeRelayUrl("  wss://nostr.wine  "))
    }

    // ── Existing rejections still work ────────────────────────────────

    @Test
    fun `rejects blank input`() {
        assertNull(normalizeRelayUrl(""))
        assertNull(normalizeRelayUrl("   "))
    }

    @Test
    fun `rejects cleartext ws`() {
        assertNull(normalizeRelayUrl("ws://nostr.wine"))
    }

    @Test
    fun `rejects host without dot`() {
        assertNull(normalizeRelayUrl("wss://localhost"))
    }
}
