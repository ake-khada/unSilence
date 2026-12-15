package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

internal class WotHydrationScope(store: MemoryEventStore) {
    val owner = store.ownPubkey
    val provider = store.activeWotProvider()
    val source = store.wotProviderSource

    fun current(store: MemoryEventStore) = owner == store.ownPubkey &&
        provider == store.activeWotProvider() && source == store.wotProviderSource
}

@Singleton
class WotHydrationCoalescer internal constructor(
    private val memoryEventStore: MemoryEventStore,
    private val scope: CoroutineScope,
    private val fetchScores: suspend (List<String>, WotRefresh, WotHydrationScope, (WotSyncIssue) -> Unit) -> Boolean,
) {
    @Inject constructor(memoryEventStore: MemoryEventStore, relayPool: RelayPool) : this(
        memoryEventStore,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        { subjects, refresh, session, reportIssue ->
            relayPool.fetchWotAssertions(session.provider.providerPubkey, session.provider.relayHint, subjects,
                refresh = refresh, hydration = session, reportIssue = reportIssue)
        },
    )

    // Take the subjects and the intent together. A tap during a fetch belongs to the next window.
    private class Window(store: MemoryEventStore) {
        val session = WotHydrationScope(store)
        val pending = linkedSetOf<String>()
        val stale = linkedSetOf<String>()
        var retry: List<String> = emptyList()
        var refresh = WotRefresh.Automatic
        var result: CompletableDeferred<WotSyncIssue?>? = null
    }

    private var waiting: Window? = null
    private var workerActive = false
    private val _checkingSubjects = MutableStateFlow<List<String>>(emptyList())
    val checkingSubjects = _checkingSubjects.asStateFlow()

    fun requestHydration(pubkeys: Collection<String>) {
        val candidates = eligible(pubkeys)
        if (candidates.isNotEmpty()) enqueue { pending.addAll(candidates) }
    }

    // Only the feed needs a completion. A late observer can still read its own result, without
    // retaining or replaying the previous account's failed authors in this singleton.
    internal fun requestTrustedHydration(
        pubkeys: Collection<String>,
        retryAfter: WotSyncIssue? = null,
    ): Deferred<WotSyncIssue?>? {
        val candidates = eligible(pubkeys)
        if (candidates.isEmpty()) return null
        return enqueue {
            pending.addAll(candidates)
            if (retryAfter != null) {
                retry = candidates
                refresh = if (retryAfter == WotSyncIssue.Unconfirmed) WotRefresh.Rediscover else WotRefresh.Manual
            }
            result ?: CompletableDeferred<WotSyncIssue?>().also { result = it }
        }
    }

    fun requestProfileHydration(pubkey: String) {
        val subject = normalizeWotPubkey(pubkey) ?: return
        when (val state = memoryEventStore.wotFor(subject)) {
            WotLookup.Pending -> enqueue { pending.add(subject) }
            is WotLookup.Scored -> {
                val nowSeconds = System.currentTimeMillis() / 1000L
                if (nowSeconds - state.assertion.lastConfirmationSeconds < WOT_STALENESS_SECONDS) return
                enqueue { stale.add(subject) }
            }
            WotLookup.Absent -> return
        }
    }

    private fun eligible(pubkeys: Collection<String>, stale: Boolean = false) =
        selectWotHydrationCandidates(pubkeys, memoryEventStore::wotFor, System.currentTimeMillis() / 1000L, stale)

    private inline fun <T> enqueue(add: Window.() -> T): T = synchronized(this) {
        val window = waiting?.takeIf { it.session.current(memoryEventStore) } ?: Window(memoryEventStore).also {
            waiting?.result?.complete(null)
            waiting = it
        }
        val value = window.add()
        if (!workerActive) schedule()
        value
    }

    private fun schedule() {
        workerActive = true
        scope.launch {
            try {
                delay(WOT_HYDRATION_WINDOW_MS)
                val window = synchronized(this@WotHydrationCoalescer) {
                    checkNotNull(waiting).also { waiting = null }
                }
                dispatch(window)
            } finally {
                synchronized(this@WotHydrationCoalescer) {
                    workerActive = false
                    if (waiting != null && scope.isActive) schedule()
                }
            }
        }
    }

    private suspend fun dispatch(window: Window) {
        var issue: WotSyncIssue? = null
        try {
            if (!window.session.current(memoryEventStore)) return
            val pending = eligible(window.pending)
            val subjects = if (window.stale.isEmpty()) pending else
                (pending + eligible(window.stale, stale = true)).distinct()
            if (subjects.isEmpty()) return
            val refresh = if (window.retry.any(pending::contains)) window.refresh else WotRefresh.Automatic
            _checkingSubjects.value = subjects
            issue = WotSyncIssue.Incomplete
            if (fetchScores(subjects, refresh, window.session) { issue = it }) issue = null
        } finally {
            _checkingSubjects.value = emptyList()
            window.result?.complete(issue.takeIf { window.session.current(memoryEventStore) })
        }
    }
}
