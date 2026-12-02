package com.unsilence.app.data.repository

import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.RelayPreferencesStore
import javax.inject.Inject
import javax.inject.Singleton
import com.unsilence.app.data.memory.NotificationRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The badge uses the same moderation rules as the inbox without loading actor profiles. */
@Singleton
class NotificationRepository @Inject constructor(
    private val store: MemoryEventStore,
    private val preferences: RelayPreferencesStore,
) {
    private val seenInSession = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val seenWrites = Mutex()

    fun rows(owner: String, followedOnly: Boolean = false, includeProfiles: Boolean = true) =
        mutedNotificationsFlow(
            store.notificationsFlow(owner, followedOnly, includeProfileChanges = includeProfiles),
            store.ownMuteListFlow(), store::getNostrEvent,
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    fun applyScoreFilter(candidates: Flow<List<NotificationRow>>): Flow<List<NotificationRow>> =
        preferences.wotScoreFilter.filterNotNull().flatMapLatest { filter ->
            if (!filter.enabled) candidates else combine(candidates, store.wotSignalFlow) { rows, _ ->
                projectScoredNotifications(rows, filter, store::wotFor)
            }
        }.flowOn(Dispatchers.Default)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun unread(owner: String, requestScores: (Collection<String>) -> Unit): Flow<Boolean> {
        val cutoff = combine(preferences.getLastSeenTimestamp(owner), seenInSession) { stored, seen ->
            maxOf(stored, seen[owner] ?: 0L)
        }.distinctUntilChanged()
        return preferences.wotScoreFilter.filterNotNull().flatMapLatest { filter ->
            val unread = store.unreadNotificationActorsFlow(owner, cutoff, firstOnly = !filter.enabled)
            if (!filter.enabled) unread.map { it.isNotEmpty() }
            else {
                val authors = unread.distinctUntilChanged { previous, current ->
                    // A later arrival can retry the same unread author after an unsuccessful score fetch.
                    previous == current && current.none { it != null && store.wotFor(it) == WotLookup.Pending }
                }.map { it.filterNotNull() }.onEach { if (it.isNotEmpty()) requestScores(it) }
                    .distinctUntilChanged()
                combine(authors, store.wotSignalFlow) { candidates, _ ->
                    candidates.any { filter.admits(store.wotFor(it)) }
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    suspend fun markSeen(owner: String, timestamp: Long) {
        seenInSession.update { it + (owner to maxOf(it[owner] ?: 0L, timestamp)) }
        seenWrites.withLock {
            val stored = preferences.getLastSeenTimestamp(owner).first()
            val latest = maxOf(stored, seenInSession.value.getValue(owner))
            if (latest > stored) preferences.setLastSeenTimestamp(owner, latest)
        }
    }
}
