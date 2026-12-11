package com.unsilence.app.data.repository

import com.unsilence.app.data.relay.GLOBAL_RELAY_URLS
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.data.relay.normalizeRelayUrl
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Registers before dispatch, accepts only callbacks from the intended targets,
 * and completes on the first OK or once every target explicitly rejects.
 */
internal suspend fun awaitRelayAcceptance(
    targetRelays: Set<String>,
    timeoutMs: Long,
    register: (callback: (relayUrl: String, accepted: Boolean, message: String) -> Unit) -> Unit,
    unregister: () -> Unit,
    dispatch: suspend () -> Unit,
): Boolean = awaitPublishOutcome(targetRelays, timeoutMs, register, unregister) {
    dispatch()
    targetRelays
} == RelayPublishOutcome.Accepted

internal enum class RelayPublishOutcome { Accepted, Rejected, NotSent, Unconfirmed }

/** A socket can deliver an OK while dispatch is still queuing the other sends. */
internal suspend fun awaitPublishOutcome(
    targetRelays: Set<String>,
    timeoutMs: Long,
    register: ((String, Boolean, String) -> Unit) -> Unit,
    unregister: () -> Unit,
    dispatch: suspend () -> Set<String>,
): RelayPublishOutcome {
    if (targetRelays.isEmpty()) return RelayPublishOutcome.NotSent
    val replies = Channel<Pair<String, Boolean>>(targetRelays.size)
    val observed = ConcurrentHashMap.newKeySet<String>()
    register { relay, accepted, _ ->
        val target = if (relay in targetRelays) relay else normalizeRelayEndpoint(relay)
        if (target != null && target in targetRelays && observed.add(target)) replies.trySend(target to accepted)
    }
    try {
        val pending = dispatch().intersect(targetRelays).toMutableSet()
        if (pending.isEmpty()) return RelayPublishOutcome.NotSent
        return withTimeoutOrNull(timeoutMs) {
            while (pending.isNotEmpty()) {
                val (relay, accepted) = replies.receive()
                if (pending.remove(relay) && accepted) return@withTimeoutOrNull RelayPublishOutcome.Accepted
            }
            RelayPublishOutcome.Rejected
        } ?: RelayPublishOutcome.Unconfirmed
    } finally {
        unregister()
        replies.close()
    }
}

/**
 * Normalizes an author's write relays, falling back to the global bootstrap
 * set only when that write set resolves empty. Additional indexers are always
 * retained, but cannot accidentally suppress the write-relay fallback.
 */
internal fun publishTargetsWithGlobalFallback(
    writeRelays: Iterable<String>,
    additionalRelays: Iterable<String> = emptyList(),
): Set<String> {
    val targets = writeRelays.mapNotNullTo(linkedSetOf(), ::normalizeRelayEndpoint)
    if (targets.isEmpty()) {
        GLOBAL_RELAY_URLS.mapNotNullTo(targets, ::normalizeRelayUrl)
    }
    additionalRelays.mapNotNullTo(targets, ::normalizeRelayUrl)
    return targets
}
