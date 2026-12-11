package com.unsilence.app.data.relay

import android.util.Log
import com.unsilence.app.data.network.transport.isOnion
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RelayUrlUtil"
private const val MAX_INVALID_URL_WARNINGS = 64
private val ENCODED_CONTROL_OR_SPACE = Regex("%(?:0[0-9a-f]|1[0-9a-f]|20|7f)", RegexOption.IGNORE_CASE)
private val warnedInvalidUrls = ConcurrentHashMap.newKeySet<String>()

private fun warnInvalidUrl(reason: String, url: String) {
    val key = "$reason:$url"
    if (warnedInvalidUrls.size < MAX_INVALID_URL_WARNINGS && warnedInvalidUrls.add(key)) {
        Log.w(TAG, "Rejecting $reason: ${url.take(80)}")
    }
}

/** Remote hints and other authors' lists never opt a device into onion circuits. */
fun normalizeRelayUrl(raw: String): String? = normalizeRelayUrl(raw, allowOnion = false)

/** For an explicitly supplied endpoint, or an endpoint already selected for transport. */
internal fun normalizeRelayEndpoint(raw: String): String? = normalizeRelayUrl(raw, allowOnion = true)

// 35 bytes encoded as base32, ending in the v3 version byte. Arti verifies the checksum.
internal val V3_ONION_HOST = Regex("[a-z2-7]{54}[aiqy]d\\.onion", RegexOption.IGNORE_CASE)

internal fun isOnionRelay(url: String): Boolean =
    url.contains("onion", ignoreCase = true) && runCatching { URI(url).host?.isOnion() == true }.getOrDefault(false)

internal fun normalizeRelayUrl(raw: String, allowOnion: Boolean): String? {
    var url = raw.trim().removeSuffix("/")
    if (url.isBlank()) return null
    // Reject internal whitespace or control chars — "nostr.wine\twss" must never
    // reach okhttp's URL builder (crash: IllegalArgumentException on invalid host).
    if (url.any { it.isWhitespace() || it.isISOControl() }) {
        warnInvalidUrl("URL with internal whitespace/control chars", url)
        return null
    }
    val explicitWs = allowOnion && url.startsWith("ws://", ignoreCase = true)
    if (!explicitWs) {
        url = url.removePrefix("https://").removePrefix("http://")
        if (url.startsWith("ws://", ignoreCase = true)) return null
        if (!url.startsWith("wss://")) url = "wss://$url"
    }
    // URI parsers preserve encoded whitespace, so reject it explicitly before
    // structural validation. A polluted NIP-65 value such as
    // "wss://nos.lol/%20wss://relay.damus.io" otherwise becomes one expensive,
    // guaranteed-useless WebSocket connection.
    if (ENCODED_CONTROL_OR_SPACE.containsMatchIn(url)) {
        warnInvalidUrl("URL with encoded whitespace/control chars", url)
        return null
    }
    val parsed = runCatching { URI(url) }.getOrNull() ?: return null
    val host = parsed.host ?: return null
    if (parsed.rawUserInfo != null || parsed.rawFragment != null) return null
    if (explicitWs) {
        if (!V3_ONION_HOST.matches(host) || parsed.rawAuthority.endsWith(':') ||
            (parsed.port != -1 && parsed.port !in 1..65535)
        ) return null
        return "ws://" + host.lowercase() + url.substring(5 + host.length)
    }
    if (parsed.scheme != "wss") return null
    if (!host.contains(".") || host.startsWith(".") || host.endsWith(".")) return null
    return url
}

/** Independent COUNT indexes. Results are approximate; callers take the maximum. */
val FOLLOWER_COUNT_RELAY_URLS = listOf(
    "wss://nos.lol",
    "wss://relay.damus.io",
)

/**
 * Redundant kind-3 discovery set: specialist indexes plus broad general relays.
 * Unhealthy members remain cheap because the capability breaker skips them, while
 * retaining the full set lets recovered relays contribute again automatically.
 */
val FOLLOWER_INDEX_RELAY_URLS = listOf(
    "wss://purplepag.es",
    "wss://user.kindpag.es",
    "wss://nos.lol",
    "wss://relay.damus.io",
)

/** NIP-50 defaults used when an account has no published search-relay list. */
val DEFAULT_SEARCH_RELAY_URLS = listOf(
    "wss://nostr.wine",
    "wss://relay.noswhere.com",
    "wss://search.nos.today",
)

/** Hardcoded global relay defaults — single source of truth for fallbacks. */
val GLOBAL_RELAY_URLS = listOf(
    "wss://relay.damus.io",
    "wss://nos.lol",
    "wss://nostr.mom",
    "wss://relay.nostr.net",
    "wss://relay.primal.net",
)

/**
 * Lookup-only bridge relays. These are deliberately separate from
 * [GLOBAL_RELAY_URLS]: they are consulted only after ordinary resolution
 * targets miss and must never become default feed subscriptions.
 */
val BRIDGE_FALLBACK_RELAY_URLS = listOf(
    "wss://relay.ditto.pub",
)
