package com.unsilence.app.ui.feed

import com.fasterxml.jackson.core.JsonFactory
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.data.relay.normalizeRelayUrl
import com.unsilence.app.domain.model.GlobalFeedLens
import java.io.IOException
import java.util.LinkedHashMap
import kotlin.math.abs

internal const val GLOBAL_BURST_WINDOW_SECONDS = 10L * 60L
internal const val GLOBAL_BURST_TRACKER_CAP = 2_000
internal const val MAX_ARTIFACT_LENGTH = 64 * 1024
private const val MIN_BASE64_NOTE_LENGTH = 256
internal const val LEGACY_POPULAR_RELAY_URL = "wss://antiprimal.net/hot"

internal enum class GlobalFeedVerdict {
    PASS,
    JSON_ARTIFACT,
    TAG_ONLY_PROTOCOL_ARTIFACT,
    BURST_DUPLICATE,
}

internal enum class TrustedGateVerdict {
    PASS,
    HOLD,
    DROP,
}

internal enum class FeedPolicyMode {
    NONE,
    RAW,
    HEURISTICS,
    TRUSTED,
}

internal data class GlobalFeedDropCounters(
    val jsonArtifacts: Int = 0,
    val base64Artifacts: Int = 0,
    val tagOnlyProtocolArtifacts: Int = 0,
    val burstDuplicates: Int = 0,
    val unscoredAuthors: Int = 0,
    val pendingAuthors: Int = 0,
) {
    val total: Int
        get() = jsonArtifacts + base64Artifacts + tagOnlyProtocolArtifacts + burstDuplicates + unscoredAuthors
}

internal data class GlobalFeedProjection(
    val accepted: List<NostrEvent>,
    val pendingAuthorPubkeys: List<String>,
    val counters: GlobalFeedDropCounters,
)

// Read tokens without retaining arbitrary field names or building a tree for every feed projection.
private val artifactReader by lazy { JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).build() }

private fun String.artifactBody(): String = if (length <= MAX_ARTIFACT_LENGTH) trim() else ""

internal fun isJsonArtifact(content: String): Boolean = isJsonBody(content.artifactBody())

private fun isJsonBody(trimmed: String): Boolean {
    if (trimmed.isEmpty()) return false
    if (!(trimmed.first() == '{' && trimmed.last() == '}' || trimmed.first() == '[' && trimmed.last() == ']')) return false
    return try {
        artifactReader.createParser(trimmed).use { parser ->
            parser.nextToken()?.isStructStart == true && parser.skipChildren().nextToken() == null
        }
    } catch (_: IOException) {
        false
    }
}

// Only whole standard Base64 bodies. Require + or / so URL-safe tokens and bech32 stay visible.
private fun isLongBase64Body(body: String): Boolean {
    val size = body.length
    if (size < MIN_BASE64_NOTE_LENGTH || size % 4 == 1) return false
    val padding = when {
        body.last() != '=' -> 0
        size % 4 != 0 -> return false
        body[size - 2] == '=' -> 2
        else -> 1
    }
    var upper = false
    var lower = false
    var digit = false
    var symbol = false
    for (i in 0 until size - padding) {
        when (body[i]) {
            in 'A'..'Z' -> upper = true
            in 'a'..'z' -> lower = true
            in '0'..'9' -> digit = true
            '+', '/' -> symbol = true
            else -> return false
        }
    }
    return upper && lower && digit && symbol
}

internal fun contentFingerprint64(content: String): Long {
    var hash = -3750763034362895579L
    for (character in content) {
        hash = hash xor character.code.toLong()
        hash *= 1099511628211L
    }
    return hash
}

internal fun isTagOnlyProtocolArtifact(event: NostrEvent): Boolean {
    if (event.kind != 1 || event.content.isNotBlank()) return false
    var hasMiasmaPeerTag = false
    var hasMultiaddrTag = false
    for (tag in event.tags) {
        when {
            tag.getOrNull(0) == "t" && tag.getOrNull(1).equals("miasma-peer", ignoreCase = true) -> {
                hasMiasmaPeerTag = true
            }
            tag.getOrNull(0) == "multiaddr" && !tag.getOrNull(1).isNullOrBlank() -> {
                hasMultiaddrTag = true
            }
        }
    }
    return hasMiasmaPeerTag && hasMultiaddrTag
}

internal class BurstDuplicateTracker(
    private val windowSeconds: Long = GLOBAL_BURST_WINDOW_SECONDS,
    maxEntries: Int = GLOBAL_BURST_TRACKER_CAP,
) {
    private data class Key(val pubkey: String, val contentHash: Long)

    private val timestamps = object : LinkedHashMap<Key, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Long>?): Boolean =
            size > maxEntries
    }

    init {
        require(windowSeconds > 0L)
        require(maxEntries > 0)
    }

    fun isBurstDuplicate(pubkey: String, contentHash: Long, createdAtSeconds: Long): Boolean {
        val key = Key(pubkey, contentHash)
        val keptAt = timestamps[key]
        if (keptAt != null && abs(createdAtSeconds - keptAt) < windowSeconds) return true
        timestamps[key] = createdAtSeconds
        return false
    }

    internal val trackedEntryCount: Int
        get() = timestamps.size
}

internal fun trustedGateVerdict(lookup: WotLookup): TrustedGateVerdict = when (lookup) {
    is WotLookup.Scored -> if (lookup.cached) TrustedGateVerdict.HOLD else TrustedGateVerdict.PASS
    WotLookup.Pending -> TrustedGateVerdict.HOLD
    WotLookup.Absent -> TrustedGateVerdict.DROP
}

internal fun feedPolicyMode(type: FeedType, lens: GlobalFeedLens): FeedPolicyMode = when {
    type is FeedType.Global && lens == GlobalFeedLens.TRUSTED -> FeedPolicyMode.TRUSTED
    type is FeedType.Global -> FeedPolicyMode.RAW
    type is FeedType.SingleRelay || type is FeedType.RelaySet -> FeedPolicyMode.HEURISTICS
    else -> FeedPolicyMode.NONE
}

/**
 * Deterministic snapshot policy. Each projection owns a fresh burst tracker so
 * flow recomposition cannot turn a previously accepted event into a duplicate.
 */
internal class GlobalFeedPolicy {
    @Volatile
    var latestCounters: GlobalFeedDropCounters = GlobalFeedDropCounters()
        private set

    fun project(
        candidates: List<NostrEvent>,
        mode: FeedPolicyMode,
        scoreFilter: WotScoreFilter = WotScoreFilter(),
        trustLookup: ((String) -> WotLookup)? = null,
    ): GlobalFeedProjection {
        if (mode == FeedPolicyMode.NONE || mode == FeedPolicyMode.RAW) {
            // Only hide machine payloads in text notes. Reposts carry their original event as JSON.
            var json = 0
            var base64 = 0
            val visible = if (mode == FeedPolicyMode.RAW) {
                candidates.filterNot { event ->
                    if (event.kind != 1) return@filterNot false
                    val body = event.content.artifactBody()
                    when {
                        isJsonBody(body) -> json++
                        isLongBase64Body(body) -> base64++
                        else -> return@filterNot false
                    }
                    true
                }
            } else candidates
            return GlobalFeedProjection(
                accepted = visible,
                pendingAuthorPubkeys = emptyList(),
                counters = GlobalFeedDropCounters(jsonArtifacts = json, base64Artifacts = base64),
            ).also { latestCounters = it.counters }
        }

        val duplicateTracker = BurstDuplicateTracker()
        val accepted = ArrayList<NostrEvent>(candidates.size)
        val pendingAuthors = LinkedHashSet<String>()
        var jsonArtifacts = 0
        var tagOnlyProtocolArtifacts = 0
        var burstDuplicates = 0
        var unscoredAuthors = 0
        var pendingAuthorRows = 0

        for (event in candidates) {
            when (heuristicVerdict(event, duplicateTracker)) {
                GlobalFeedVerdict.JSON_ARTIFACT -> {
                    jsonArtifacts++
                    continue
                }
                GlobalFeedVerdict.TAG_ONLY_PROTOCOL_ARTIFACT -> {
                    tagOnlyProtocolArtifacts++
                    continue
                }
                GlobalFeedVerdict.BURST_DUPLICATE -> {
                    burstDuplicates++
                    continue
                }
                GlobalFeedVerdict.PASS -> Unit
            }

            when (trustLookup?.invoke(event.pubkey)?.let { lookup ->
                when (val verdict = trustedGateVerdict(lookup)) {
                    TrustedGateVerdict.PASS -> if (scoreFilter.admits(lookup)) verdict else TrustedGateVerdict.DROP
                    else -> verdict
                }
            }) {
                TrustedGateVerdict.DROP -> unscoredAuthors++
                TrustedGateVerdict.HOLD -> {
                    pendingAuthorRows++
                    pendingAuthors += event.pubkey
                }
                TrustedGateVerdict.PASS, null -> accepted += event
            }
        }

        val counters = GlobalFeedDropCounters(
            jsonArtifacts = jsonArtifacts,
            tagOnlyProtocolArtifacts = tagOnlyProtocolArtifacts,
            burstDuplicates = burstDuplicates,
            unscoredAuthors = unscoredAuthors,
            pendingAuthors = pendingAuthorRows,
        )
        latestCounters = counters
        return GlobalFeedProjection(
            accepted = accepted,
            pendingAuthorPubkeys = pendingAuthors.toList(),
            counters = counters,
        )
    }

    private fun heuristicVerdict(
        event: NostrEvent,
        duplicateTracker: BurstDuplicateTracker,
    ): GlobalFeedVerdict {
        if (isTagOnlyProtocolArtifact(event)) {
            return GlobalFeedVerdict.TAG_ONLY_PROTOCOL_ARTIFACT
        }
        // Kinds 6 and 16 may carry a JSON event envelope as protocol data.
        if (event.kind != 6 && event.kind != 16 && isJsonArtifact(event.content)) {
            return GlobalFeedVerdict.JSON_ARTIFACT
        }
        // Empty content is valid for media events and e-tag reposts; tags make
        // those events distinct, so content-only dedup must not collapse them.
        if (event.content.isNotBlank() && duplicateTracker.isBurstDuplicate(
                pubkey = event.pubkey,
                contentHash = contentFingerprint64(event.content),
                createdAtSeconds = event.createdAt,
            )
        ) {
            return GlobalFeedVerdict.BURST_DUPLICATE
        }
        return GlobalFeedVerdict.PASS
    }
}

internal fun isLegacyPopularRelay(url: String): Boolean =
    normalizeRelayUrl(url) == normalizeRelayUrl(LEGACY_POPULAR_RELAY_URL)

internal fun restoreFeedTypeOrGlobal(type: FeedType): FeedType =
    if (type is FeedType.SingleRelay && isLegacyPopularRelay(type.url)) FeedType.Global else type
