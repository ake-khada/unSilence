package com.unsilence.app.ui.feed

import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.WotHydrationScope
import com.unsilence.app.data.relay.WotSyncIssue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TRUSTED_SWEEP_CANDIDATE_LIMIT = 150

/** Feed projections run off the main thread. A retry consumes only this feed's failed authors. */
internal class TrustedScoreSweep(
    private val store: MemoryEventStore,
    private val queue: WotHydrationCoalescer,
    private val scope: CoroutineScope,
    private val onRequested: (List<String>) -> Unit,
) {
    private var session: WotHydrationScope? = null
    @Volatile private var requested = emptySet<String>()
    private val failed = mutableSetOf<String>()
    private val _issue = MutableStateFlow<WotSyncIssue?>(null)
    val issue = _issue.asStateFlow()
    // Keep the reason on screen from the tap through the batching delay and the actual lookup.
    // Unrelated checks for arriving authors never put the retry button into its busy state.
    private val _retrying = MutableStateFlow<WotSyncIssue?>(null)
    val retrying = _retrying.asStateFlow()

    fun includes(author: String) = author in requested

    @Synchronized fun update(pendingAuthors: List<String>) {
        if (pendingAuthors.isEmpty()) {
            reset()
            return
        }
        if (session?.current(store) != true) {
            reset()
            session = WotHydrationScope(store)
        }
        val subjects = pendingAuthors.take(TRUSTED_SWEEP_CANDIDATE_LIMIT).toSet()
        if (subjects == requested) return
        val added = subjects.filterNot(requested::contains)
        requested = subjects
        failed.retainAll(subjects)
        if (failed.isEmpty()) _issue.value = null
        if (added.isNotEmpty()) request(added)
    }

    @Synchronized fun retry(explicit: Boolean) {
        val cause = _issue.value ?: return
        if (_retrying.value != null || session?.current(store) != true) return
        val pending = failed.filter { store.wotFor(it) == WotLookup.Pending }
        failed.clear()
        if (explicit && pending.isNotEmpty()) _retrying.value = cause
        _issue.value = null
        if (pending.isNotEmpty()) request(pending, cause.takeIf { explicit })
    }

    private fun request(subjects: List<String>, retryAfter: WotSyncIssue? = null) {
        val active = session ?: return
        val result = queue.requestTrustedHydration(subjects, retryAfter) ?: run {
            if (retryAfter != null) _retrying.value = null
            return
        }
        onRequested(subjects)
        scope.launch {
            val cause = result.await()
            synchronized(this@TrustedScoreSweep) {
                if (active !== session) return@launch
                if (!active.current(store)) {
                    reset()
                    return@launch
                }
                if (cause != null) {
                    val batch = subjects.toSet()
                    if (shouldSurfaceTrustedHydrationFailure(batch, requested, store::wotFor)) {
                        failed.addAll(batch.intersect(requested))
                        if (_issue.value != WotSyncIssue.Unconfirmed) _issue.value = cause
                    }
                }
                if (retryAfter != null) _retrying.value = null
            }
        }
    }

    @Synchronized fun reset() {
        session = null
        requested = emptySet()
        failed.clear()
        _issue.value = null
        _retrying.value = null
    }
}
