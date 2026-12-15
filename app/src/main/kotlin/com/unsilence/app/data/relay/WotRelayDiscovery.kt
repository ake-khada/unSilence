package com.unsilence.app.data.relay

import com.unsilence.app.data.DEFAULT_WOT_MIRROR
import com.unsilence.app.data.memory.NostrEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_WOT_WRITE_RELAY_PROBES = 4
private const val WOT_DISCOVERY_RETRY_MS = 60_000L

internal const val WOT_DISCOVERY_SUB_PREFIX = "wot-discovery-"
internal const val WOT_ASSERTION_SUB_PREFIX = "wot-30382-"

internal fun isWotFetchRequest(id: String) =
    id.startsWith(WOT_DISCOVERY_SUB_PREFIX) || id.startsWith(WOT_ASSERTION_SUB_PREFIX)

internal data class WotWriteRelays(val urls: List<String>, val complete: Boolean = true)
internal enum class WotRefresh { Automatic, Manual, Rediscover }

/** Only the relay address is discovered. Every probe and score request uses the selected signer. */
internal class WotRelayDiscovery(
    private val writeRelays: suspend (String) -> WotWriteRelays,
    // null means no matching terminal answer; only false establishes an empty inventory.
    private val servesScores: suspend (signer: String, url: String, recentOnly: Boolean) -> Boolean?,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Route(
        val owner: String?,
        val signer: String,
        val hint: String,
        val source: WotProviderSource,
        val url: String?,
        val expires: Long,
        val nextCandidate: Int,
    )
    private val mutex = Mutex()
    @Volatile private var cached: Route? = null

    suspend fun resolve(
        owner: String?, signer: String, hint: String, source: WotProviderSource, rejected: String? = null,
        refresh: WotRefresh = WotRefresh.Automatic,
        activate: (String) -> Boolean,
    ): String? {
        if (source == WotProviderSource.CUSTOM) return hint.takeIf(activate)
        val builtIn = source.isBuiltInProvider(signer, hint)
        val observed = cached
        return mutex.withLock {
            // Only explicit Retry after an unconfirmed mirror starts again at the declared hint.
            val previous = cached?.takeIf {
                it.owner == owner && it.signer == signer && it.hint == hint && it.source == source &&
                    refresh != WotRefresh.Rediscover
            }
            if (previous != null && (rejected == null || previous.url != rejected)) {
                // Passive callers already waiting on this pass share even an interrupted result.
                val joined = refresh == WotRefresh.Automatic && previous !== observed
                val reusable = previous.url != null || refresh == WotRefresh.Automatic
                if (joined || (reusable && nowMs() < previous.expires)) {
                    return@withLock previous.url?.takeIf(activate)
                }
            }

            var conclusive = rejected == null
            suspend fun foundScores(url: String): Boolean {
                val result = servesScores(signer, url, builtIn && url != hint)
                if (result == null) conclusive = false
                return result == true
            }
            val mirror = DEFAULT_WOT_MIRROR.takeIf { builtIn }
            val preferred = listOfNotNull(previous?.url, hint, mirror).distinct().filter { it != rejected }
            var selected = preferred.firstOrNull { foundScores(it) }
            var nextCandidate = 0
            if (selected == null) {
                val writes = writeRelays(signer)
                if (!writes.complete) conclusive = false
                val candidates = writes.urls.mapNotNull(::normalizeRelayUrl)
                    .filter { it != rejected && it !in preferred }.distinct()
                // Bound each retry, and give longer signed lists a turn after the cooldown.
                if (candidates.isNotEmpty()) {
                    var index = (previous?.nextCandidate ?: 0) % candidates.size
                    // The known mirror takes one of the existing fallback slots.
                    val budget = MAX_WOT_WRITE_RELAY_PROBES - (if (mirror in preferred) 1 else 0)
                    for (attempt in 0 until minOf(budget, candidates.size)) {
                        val candidate = candidates[index]
                        index = (index + 1) % candidates.size
                        if (foundScores(candidate)) {
                            selected = candidate
                            break
                        }
                    }
                    if (selected == null) nextCandidate = index
                }
            }
            // Allow one immediate recovery after interruption. Repeated failures must also
            // pace lookups on healthy indexers while the unreachable relay is cooling down.
            val ttl = when {
                selected != null -> WOT_STALENESS_MS
                conclusive || (previous != null && previous.url == null) -> WOT_DISCOVERY_RETRY_MS
                else -> 0L
            }
            cached = Route(owner, signer, hint, source, selected, nowMs() + ttl, nextCandidate)
            selected?.takeIf(activate)
        }
    }
}

internal fun NostrEvent.hasWotRank(): Boolean {
    val subject = tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1)
    val rank = tags.firstOrNull { it.firstOrNull() == "rank" }?.getOrNull(1)?.toIntOrNull()
    return normalizeWotPubkey(subject) != null && rank != null && rank in 0..100
}
