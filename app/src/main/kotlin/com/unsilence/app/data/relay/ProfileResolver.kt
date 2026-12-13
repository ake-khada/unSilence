package com.unsilence.app.data.relay

import android.util.Log
import com.unsilence.app.data.blossom.FeedAvatarFailures
import com.unsilence.app.data.memory.MemoryEventStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ProfileResolver"

/**
 * Centralized profile-fetch coordinator.
 *
 * All call sites that need kind-0 profiles should call [request] instead of going
 * directly to RelayPool. This class provides:
 *
 *  1. **In-flight guard** (30 s TTL) — prevents duplicate REQs for the same pubkey.
 *  2. **MES staleness check** (6 h) — skips fetch for recently-updated profiles.
 *  3. **300 ms deadline-anchored batching** — first arrival starts a 300ms window;
 *     all pubkeys arriving within the window merge into one REQ.
 *
 * Actual relay send is delegated to [RelayPool.fetchProfiles], which keeps its own
 * 5-min TTL dedup as a last-resort safety net.
 */
@Singleton
class ProfileResolver @Inject constructor(
    private val memoryEventStore: MemoryEventStore,
    private val relayPool: dagger.Lazy<RelayPool>,
    private val avatarFailures: FeedAvatarFailures = FeedAvatarFailures(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** In-flight guard: pubkey → timestamp of last request dispatch. */
    private val inFlight = ConcurrentHashMap<String, Long>()
    /** Pubkeys already waiting in the batch channel. Prevents repeated card
     *  recompositions from filling the queue with duplicate work. */
    private val queued: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingAvatarRepairs = ConcurrentHashMap<String, FeedAvatarFailures.Window>()
    private val pendingRelayHints = ConcurrentHashMap<String, List<String>>()

    private var requestChannel = Channel<String>(capacity = Channel.UNLIMITED)

    /** Active drain + eviction jobs — cancelled on [clear]. */
    private var drainJob: Job? = null
    private var evictJob: Job? = null

    companion object {
        private const val IN_FLIGHT_TTL_MS = 15_000L
        private const val STALE_THRESHOLD_SECONDS = 6 * 3600L
        private const val BATCH_WINDOW_MS = 300L
        private const val DEFAULT_SCROLL_RELAYS = 3
    }

    init {
        startInternal()
    }

    @Synchronized
    private fun startInternal() {
        if (drainJob?.isActive == true) return
        drainJob = scope.launch { drainLoop() }
        evictJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000)
                val cutoff = System.currentTimeMillis() - IN_FLIGHT_TTL_MS
                inFlight.entries.removeIf { it.value < cutoff }
            }
        }
    }

    /**
     * Request profile fetch for [pubkeys]. Non-blocking — pubkeys are enqueued
     * and batched before hitting the relay. Auto-starts the drain loop if stopped.
     */
    fun request(
        pubkeys: List<String>,
        relayHintsByPubkey: Map<String, List<String>> = emptyMap(),
    ) {
        if (pubkeys.isEmpty()) return
        startInternal()
        for (pk in pubkeys) {
            val hints = relayHintsByPubkey[pk].orEmpty()
            if (hints.isNotEmpty()) {
                pendingRelayHints.compute(pk) { _, existing ->
                    boundedSeenRelayHints(existing.orEmpty() + hints)
                }
            }
            if (!queued.add(pk)) continue
            if (requestChannel.trySend(pk).isFailure) queued.remove(pk)
        }
    }

    /**
     * Profile-screen fetch: bypasses [processBatch] staleness checks because the
     * user explicitly navigated to this profile. Only [RelayPool.fetchProfiles]'s
     * 2-minute attempt TTL gates redundant requests. Hits [maxRelays] indexer relays
     * for better coverage than the default scroll mode.
     */
    fun requestWithFanout(
        pubkeys: List<String>,
        maxRelays: Int = 4,
        relayHintsByPubkey: Map<String, List<String>> = emptyMap(),
    ) {
        relayPool.get().fetchProfiles(pubkeys, maxRelays, relayHintsByPubkey)
    }

    /**
     * Returns the subset of [pubkeys] that do NOT have a fresh, complete profile
     * in MemoryEventStore.
     *
     * "Fresh" = profile exists AND was cached locally within STALE_THRESHOLD_SECONDS (6h).
     * "Complete" = profile has a non-blank picture. Profiles without a picture get a
     * shorter 1h retry window — matches the same logic in [processBatch].
     *
     * Uses profileUpdatedAt (local cache time), NOT event createdAt.
     * Used by CardHydrator to skip orchestration for already-resolved pubkeys.
     */
    fun filterUnresolved(pubkeys: Set<String>): Set<String> {
        if (pubkeys.isEmpty()) return emptySet()
        val now = System.currentTimeMillis()
        val freshnessThreshold = now - STALE_THRESHOLD_SECONDS * 1000
        val noPictureThreshold = now - 3600_000L
        return pubkeys.filterTo(mutableSetOf()) { pk ->
            val lastUpdated = memoryEventStore.getProfileLastUpdated(pk)
            if (lastUpdated < freshnessThreshold) return@filterTo true
            // Profile looks fresh by timestamp but may lack actual data.
            // Re-fetch if no picture and last update was >1h ago.
            val user = memoryEventStore.getUserEntity(pk)
            if (user == null) return@filterTo true // timestamp set but no entity — defensive
            profileMissingPicture(user) && lastUpdated < noPictureThreshold
        }
    }

    /** Only the normal feed warm pass can extend a lookup for a populated picture. */
    internal fun requestMissing(
        pubkeys: List<String>,
        hints: Map<String, List<String>>,
        fromFeed: Boolean,
        limit: Int = pubkeys.size,
    ) {
        if (limit <= 0) return
        val ordered = pubkeys.toSet()
        val ordinary = filterUnresolved(ordered)
        if (!fromFeed) {
            request(ordinary.take(limit), hints)
            return
        }
        val session = avatarFailures.session
        val selected = buildList {
            for (pk in ordered) {
                val failed = session.eligiblePicture(pk)
                if (failed != null && failed == memoryEventStore.getUserEntity(pk)?.picture) {
                    pendingAvatarRepairs[pk] = session
                } else if (pk !in ordinary) continue
                add(pk)
                if (size == limit) break
            }
        }
        request(selected, hints)
    }

    /** Cancel work, drain queued requests, clear caches. Called on logout. */
    @Synchronized
    fun clear() {
        drainJob?.cancel()
        drainJob = null
        evictJob?.cancel()
        evictJob = null
        // Close old channel (unblocks any suspended receive) and replace
        requestChannel.close()
        requestChannel = Channel(capacity = Channel.UNLIMITED)
        inFlight.clear()
        queued.clear()
        pendingRelayHints.clear()
        pendingAvatarRepairs.clear()
        avatarFailures.clear()
        Log.d(TAG, "Cleared: jobs cancelled, channel reset, in-flight cleared")
    }

    private suspend fun drainLoop() {
        while (true) {
            // Block until the first pubkey arrives — no busy-wait
            val first = requestChannel.receive()
            val batch = mutableSetOf(first)
            val startNs = System.nanoTime()
            val deadlineNs = startNs + BATCH_WINDOW_MS * 1_000_000L

            // Accumulate until deadline or max batch size
            while (batch.size < MAX_PROFILE_AUTHORS_PER_REQ) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0) break
                val next = withTimeoutOrNull(remainingNs / 1_000_000L) {
                    requestChannel.receive()
                } ?: break
                batch.add(next)
            }

            val windowMs = (System.nanoTime() - startNs) / 1_000_000L
            try {
                val relayHintsByPubkey = batch.associateWith { pubkey ->
                    boundedSeenRelayHints(pendingRelayHints[pubkey].orEmpty())
                }
                processBatch(
                    pubkeys = batch.toList(),
                    relayHintsByPubkey = relayHintsByPubkey,
                    windowMs = windowMs,
                )
            } finally {
                batch.forEach { pubkey ->
                    queued.remove(pubkey)
                    pendingRelayHints.remove(pubkey)
                    pendingAvatarRepairs.remove(pubkey)
                }
            }
        }
    }

    private suspend fun processBatch(
        pubkeys: List<String>,
        relayHintsByPubkey: Map<String, List<String>> = emptyMap(),
        maxRelays: Int = DEFAULT_SCROLL_RELAYS,
        windowMs: Long = -1,
    ) {
        val now = System.currentTimeMillis()

        // 1. In-flight guard
        val notInFlight = pubkeys.filter { pk ->
            val last = inFlight[pk]
            last == null || (now - last) > IN_FLIGHT_TTL_MS
        }
        if (notInFlight.isEmpty()) return

        val ordinary = filterUnresolved(notInFlight.toSet())
        val session = avatarFailures.session
        val failedPictures = mutableMapOf<String, String>()
        for (pk in notInFlight) {
            if (pendingAvatarRepairs[pk] !== session) continue
            val failed = session.eligiblePicture(pk) ?: continue
            if (memoryEventStore.getUserEntity(pk)?.picture == failed) failedPictures[pk] = failed
        }
        val toFetch = notInFlight.filter { it in ordinary || it in failedPictures }
        if (toFetch.isEmpty()) {
            Log.d(TAG, "Batch ${pubkeys.size} → all fresh, skipping")
            return
        }

        // Mark in-flight
        toFetch.forEach { inFlight[it] = now }

        val windowStr = if (windowMs >= 0) " collected in ${windowMs}ms" else ""
        Log.d(TAG, "Batch ${pubkeys.size}$windowStr → ${toFetch.size} to fetch (${pubkeys.size - toFetch.size} fresh/in-flight)")
        relayPool.get().fetchWarmProfiles(
            pubkeys = toFetch,
            ordinary = ordinary,
            failedPictures = failedPictures,
            failures = session,
            maxRelays = maxRelays,
            relayHintsByPubkey = relayHintsByPubkey.filterKeys(toFetch.toSet()::contains),
        )
    }
}
