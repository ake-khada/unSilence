package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.ProfileRelayFacts
import com.unsilence.app.data.memory.RelayConfig

internal const val RELAY_IDENTITY_REFRESH_MS = 7L * 24 * 60 * 60 * 1_000
internal const val RELAY_IDENTITY_PREFETCH_CAP = 100

internal enum class ProfileRelaySection(val keyPrefix: String) {
    RELAYS("relays"),
    SEARCH("search"),
    BLOCKED("blocked"),
}

internal data class ProfileRelaySectionEntry(
    val section: ProfileRelaySection,
    val url: String,
    val marker: String? = null,
) {
    val key: String = "${section.keyPrefix}:$url"
}

private data class RelayAccess(
    val read: Boolean,
    val write: Boolean,
)

internal fun parseNip65RelayTags(tags: List<List<String>>, allowOnion: Boolean = false): List<RelayConfig> {
    val accessByUrl = linkedMapOf<String, RelayAccess>()
    tags.forEach { tag ->
        if (tag.size < 2 || tag[0] != "r") return@forEach
        val url = normalizeRelayUrl(tag[1], allowOnion) ?: return@forEach
        val incoming = when (tag.getOrNull(2)?.lowercase()) {
            "read" -> RelayAccess(read = true, write = false)
            "write" -> RelayAccess(read = false, write = true)
            else -> RelayAccess(read = true, write = true)
        }
        val existing = accessByUrl[url]
        accessByUrl[url] = if (existing == null) {
            incoming
        } else {
            RelayAccess(
                read = existing.read || incoming.read,
                write = existing.write || incoming.write,
            )
        }
    }
    return accessByUrl.map { (url, access) ->
        RelayConfig(
            url = url,
            marker = when {
                access.read && access.write -> null
                access.read -> "read"
                else -> "write"
            },
        )
    }
}

internal fun parseNip51RelayTags(tags: List<List<String>>, allowOnion: Boolean = false): List<String> =
    tags.asSequence()
        .filter { it.size >= 2 && it[0] == "relay" }
        .mapNotNull { normalizeRelayUrl(it[1], allowOnion) }
        .distinct()
        .toList()

internal fun shouldAcceptProfileRelayEvent(
    storedCreatedAt: Long?,
    incomingCreatedAt: Long,
    storedId: String? = null,
    incomingId: String? = null,
): Boolean = storedCreatedAt == null || incomingCreatedAt > storedCreatedAt ||
    (incomingCreatedAt == storedCreatedAt && storedId != null && incomingId != null && incomingId < storedId)

internal fun deriveProfileRelayCount(
    relayListPublished: Boolean,
    relays: Collection<RelayConfig>,
): Int? = if (relayListPublished) {
    relays.mapNotNull { normalizeRelayEndpoint(it.url) }.distinct().size
} else {
    null
}

internal fun shouldRefreshRelayIdentity(fetchedAt: Long?, now: Long): Boolean =
    fetchedAt == null || now - fetchedAt >= RELAY_IDENTITY_REFRESH_MS

/** Eagerly cover ordinary lists; oversized/untrusted lists continue hydrating by viewport. */
internal fun relayIdentityPrefetchUrls(facts: ProfileRelayFacts): List<String> =
    sequence {
        facts.relays.forEach { yield(it.url) }
        facts.searchRelays.forEach { yield(it) }
        facts.blockedRelays.forEach { yield(it) }
    }
        .mapNotNull(::normalizeRelayEndpoint)
        .distinct()
        .take(RELAY_IDENTITY_PREFETCH_CAP)
        .toList()

/** Preserve cross-section overlap while making every section internally collision-free. */
internal fun profileRelaySectionEntries(facts: ProfileRelayFacts): List<ProfileRelaySectionEntry> =
    buildList {
        val seen = mutableSetOf<Pair<ProfileRelaySection, String>>()

        fun append(section: ProfileRelaySection, url: String, marker: String? = null) {
            val normalized = normalizeRelayEndpoint(url) ?: return
            if (seen.add(section to normalized)) {
                this@buildList.add(ProfileRelaySectionEntry(section, normalized, marker))
            }
        }

        facts.relays.forEach { append(ProfileRelaySection.RELAYS, it.url, it.marker) }
        facts.searchRelays.forEach { append(ProfileRelaySection.SEARCH, it) }
        facts.blockedRelays.forEach { append(ProfileRelaySection.BLOCKED, it) }
    }
