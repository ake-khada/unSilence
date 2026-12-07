package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WotHydrationCoalescer internal constructor(
    private val memoryEventStore: MemoryEventStore,
    private val scope: CoroutineScope,
    private val fetchScores: suspend (List<String>) -> Boolean,
) {
    @Inject constructor(memoryEventStore: MemoryEventStore, relayPool: RelayPool) : this(
        memoryEventStore,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        { subjects ->
            val provider = memoryEventStore.activeWotProvider()
            relayPool.fetchWotAssertions(provider.providerPubkey, provider.relayHint, subjects)
        },
    )

    private val pendingSubjects: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val staleProfileSubjects: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _checkingSubjects = MutableStateFlow<List<String>>(emptyList())
    val checkingSubjects = _checkingSubjects.asStateFlow()
    private val workerActive = AtomicBoolean(false)
    private val _failedSubjects = MutableSharedFlow<Set<String>>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val failedSubjects: SharedFlow<Set<String>> = _failedSubjects.asSharedFlow()

    fun requestHydration(pubkeys: Collection<String>) {
        val candidates = selectWotHydrationCandidates(
            pubkeys = pubkeys,
            lookup = memoryEventStore::wotFor,
            nowSeconds = System.currentTimeMillis() / 1000L,
            refreshStaleScored = false,
        )
        if (candidates.isEmpty()) return
        pendingSubjects.addAll(candidates)
        schedule()
    }

    fun requestProfileHydration(pubkey: String) {
        val subject = normalizeWotPubkey(pubkey) ?: return
        val state = memoryEventStore.wotFor(subject)
        val nowSeconds = System.currentTimeMillis() / 1000L
        when (state) {
            WotLookup.Pending -> pendingSubjects.add(subject)
            is WotLookup.Scored -> {
                if (nowSeconds - state.assertion.lastConfirmationSeconds < WOT_STALENESS_SECONDS) return
                staleProfileSubjects.add(subject)
            }
            WotLookup.Absent -> return
        }
        schedule()
    }

    private fun schedule() {
        // The first eligible author owns this window. Later requests join the pending sets.
        if (!workerActive.compareAndSet(false, true)) return
        scope.launch {
            try {
                delay(WOT_HYDRATION_WINDOW_MS)
                val subjects = drainEligibleSubjects()
                _checkingSubjects.value = subjects
                if (subjects.isNotEmpty() && !fetchScores(subjects)) {
                    _failedSubjects.tryEmit(subjects.toSet())
                }
            } finally {
                // Release before checking: an arrival can now start the next worker itself.
                _checkingSubjects.value = emptyList()
                workerActive.set(false)
                if (pendingSubjects.isNotEmpty() || staleProfileSubjects.isNotEmpty()) {
                    schedule()
                }
            }
        }
    }

    private fun drainEligibleSubjects(): List<String> {
        val pending = pendingSubjects.toList()
        pending.forEach { pendingSubjects.remove(it) }

        val stale = staleProfileSubjects.toList()
        stale.forEach { staleProfileSubjects.remove(it) }

        val nowSeconds = System.currentTimeMillis() / 1000L
        val selected = LinkedHashSet<String>()
        selected.addAll(
            selectWotHydrationCandidates(
                pubkeys = pending,
                lookup = memoryEventStore::wotFor,
                nowSeconds = nowSeconds,
                refreshStaleScored = false,
            )
        )
        selected.addAll(
            selectWotHydrationCandidates(
                pubkeys = stale,
                lookup = memoryEventStore::wotFor,
                nowSeconds = nowSeconds,
                refreshStaleScored = true,
            )
        )
        return selected.toList()
    }
}
