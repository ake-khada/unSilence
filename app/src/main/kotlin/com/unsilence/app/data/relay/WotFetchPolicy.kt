package com.unsilence.app.data.relay

import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.WotProviderDescriptor
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val WOT_ASSERTION_CHUNK_SIZE = 200
internal const val WOT_FETCH_TIMEOUT_MS = 15_000L
internal const val WOT_HYDRATION_WINDOW_MS = 500L
internal const val WOT_STALENESS_MS = 12L * 60L * 60L * 1000L
internal const val WOT_STALENESS_SECONDS = WOT_STALENESS_MS / 1000L

internal fun WotProviderSource.isBuiltInProvider(signer: String, hint: String): Boolean =
    this == WotProviderSource.DEFAULT && signer == DEFAULT_WOT_PROVIDER_PUBKEY && hint == DEFAULT_WOT_RELAY

internal fun normalizeWotPubkey(pubkey: String?): String? {
    val normalized = pubkey?.trim()?.lowercase() ?: return null
    if (normalized.length != 64) return null
    return normalized.takeIf { value -> value.all { it in '0'..'9' || it in 'a'..'f' } }
}

internal fun wotSubjectChunks(
    subjects: Collection<String>,
    chunkSize: Int = WOT_ASSERTION_CHUNK_SIZE,
    prioritySubjects: Collection<String> = emptyList(),
): List<List<String>> {
    val normalizedSubjects = subjects
        .mapNotNull(::normalizeWotPubkey)
        .distinct()
        .toSet()
    val priority = prioritySubjects
        .mapNotNull(::normalizeWotPubkey)
        .distinct()
        .filter { it in normalizedSubjects }
    val prioritySet = priority.toSet()

    return (priority + normalizedSubjects.filterNot { it in prioritySet }.sorted()).chunked(chunkSize)
}

/** Run every page sequentially; one failed page must not hide later coverage. */
internal suspend fun <T> runWotChunkBatch(
    chunks: List<T>,
    fetchChunk: suspend (chunk: T, page: Int, totalPages: Int) -> Boolean,
): Boolean {
    var allSucceeded = true
    chunks.forEachIndexed { index, chunk ->
        if (!fetchChunk(chunk, index + 1, chunks.size)) allSucceeded = false
    }
    return allSucceeded
}

internal fun markWotChunkIfEosed(
    chunk: List<String>,
    eosed: Boolean,
    markQueried: (List<String>) -> Unit,
): Boolean {
    if (eosed) markQueried(chunk)
    return eosed
}

internal fun wotAssertionFilter(providerPubkey: String, subjects: Collection<String>): JsonObject? {
    val provider = normalizeWotPubkey(providerPubkey) ?: return null
    val normalizedSubjects = subjects.mapNotNull(::normalizeWotPubkey).distinct().sorted()
    if (normalizedSubjects.isEmpty()) return null

    return buildJsonObject {
        put("kinds", buildJsonArray { add(JsonPrimitive(30382)) })
        put("authors", buildJsonArray { add(JsonPrimitive(provider)) })
        put("#d", buildJsonArray { normalizedSubjects.forEach { add(JsonPrimitive(it)) } })
    }
}

internal data class WotRegistryLookupTargets(
    val relayUrls: List<String>,
    val capabilityBypassRelays: Set<String>,
)

internal fun wotRegistryLookupTargets(
    readRelays: Collection<String>,
    registryRelays: Collection<String>,
): WotRegistryLookupTargets {
    val normalizedReadRelays = readRelays.mapNotNull(::normalizeRelayUrl).distinct()
    val normalizedRegistryRelays = registryRelays.mapNotNull(::normalizeRelayUrl).distinct()
    return WotRegistryLookupTargets(
        relayUrls = (normalizedReadRelays + normalizedRegistryRelays).distinct(),
        capabilityBypassRelays = normalizedRegistryRelays.toSet(),
    )
}

internal fun wotProviderDescriptorFromPrefs(prefs: WotProviderPrefs): WotProviderDescriptor {
    if (prefs.source == WotProviderSource.DEFAULT) {
        return WotProviderDescriptor(
            providerPubkey = DEFAULT_WOT_PROVIDER_PUBKEY,
            relayHint = DEFAULT_WOT_RELAY,
            updatedAt = 0L,
        )
    }
    return WotProviderDescriptor(
        providerPubkey = normalizeWotPubkey(prefs.pubkey) ?: DEFAULT_WOT_PROVIDER_PUBKEY,
        relayHint = normalizeRelayUrl(prefs.relay) ?: DEFAULT_WOT_RELAY,
        updatedAt = 0L,
    )
}

internal fun wotTargetsHash(providerPubkey: String, targets: Collection<String>, relay: String): String {
    val normalizedProvider = normalizeWotPubkey(providerPubkey).orEmpty()
    val body = buildString {
        append(relay)
        append('\n')
        append(normalizedProvider)
        append('\n')
        wotSubjectChunks(targets).flatten().forEach { target ->
            append(target)
            append('\n')
        }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun shouldSkipBootstrapWotFetch(
    hasWotData: Boolean,
    ageMs: Long,
    lastTargetsHash: String,
    currentTargetsHash: String,
    stalenessMs: Long = WOT_STALENESS_MS,
): Boolean =
    hasWotData && ageMs < stalenessMs && lastTargetsHash == currentTargetsHash

internal fun selectWotHydrationCandidates(
    pubkeys: Collection<String>,
    lookup: (String) -> WotLookup,
    nowSeconds: Long,
    refreshStaleScored: Boolean,
    staleAfterSeconds: Long = WOT_STALENESS_SECONDS,
): List<String> {
    val selected = LinkedHashSet<String>()
    for (pubkey in pubkeys.mapNotNull(::normalizeWotPubkey).distinct()) {
        when (val state = lookup(pubkey)) {
            WotLookup.Pending -> selected.add(pubkey)
            is WotLookup.Scored -> {
                if (refreshStaleScored && nowSeconds - state.assertion.lastConfirmationSeconds >= staleAfterSeconds) {
                    selected.add(pubkey)
                }
            }
            WotLookup.Absent -> Unit
        }
    }
    return selected.toList()
}
