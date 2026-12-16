package com.unsilence.app.ui.thread

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.*
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.relay.*
import com.unsilence.app.data.repository.UserRepository
import com.unsilence.app.data.settings.SettingsStore
import com.unsilence.app.ui.shared.CardDataFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal val LocalPrivateInbox = staticCompositionLocalOf<PrivateInbox?> { null }

internal enum class InboxStatus { Connecting, Listening, Partial, Disconnected }

/** A private row never enters a public timeline or its key space. */
internal class InboxRow(val slot: Long, val note: FeedRow)

internal class ModeratedInbox(val rows: List<InboxRow>, val muted: List<FeedRow>)

internal class InboxRows(
    val visible: ModeratedInbox,
    val follows: Set<String>,
    val scores: Map<String, WotLookup>,
    val notifications: List<InboxRow>,
) {
    val rows get() = visible.rows

    /** Rebuild branches once across both sources. A child can arrive before its parent. */
    fun inThread(
        root: String, publicRows: List<DepthRow>, owner: String, loaded: PrivateReplies? = null,
    ): PrivateReplies? {
        val live = rows.mapNotNull { it.note.takeIf { note -> note.rootId == root } }
        val hidden = visible.muted.filter { it.rootId == root }
        if (live.isEmpty() && (hidden.isEmpty() || loaded?.children.isNullOrEmpty())) return null
        val earlier = loaded?.children?.values?.flatten().orEmpty()
        val notes = when {
            earlier.isNotEmpty() -> (hidden + earlier.map { it.row } + live).distinctBy { it.id }
            hidden.isEmpty() -> live
            else -> live + hidden
        }
        val muted = earlier.filter { it.muted }.mapTo(mutableSetOf()) { it.row.id }
        hidden.mapTo(muted) { it.id }
        // The live page has current follow state for its own authors only.
        val knownFollows = if (loaded == null) follows else follows + (loaded.followed - scores.keys)
        return projectPrivateThread(root, publicRows, notes, owner, muted, knownFollows, loaded?.complete != false) {
            scores[it] ?: loaded?.scores?.get(it) ?: WotLookup.Pending
        }
    }

    fun forAuthor(key: String?) = rows.filter { it.note.pubkey == key }
    fun incoming(followingOnly: Boolean) =
        if (followingOnly) notifications.filter { it.note.pubkey in follows } else notifications
}

/** Run text and tag moderation only when rows or moderation settings change. */
internal fun visibleInboxRows(
    items: List<InboxRow>, mutes: MuteList?, sensitive: SensitiveContentMode,
): ModeratedInbox {
    fun muted(id: String?) = mutes != null && id != null && (id in mutes.eventIds || id in mutes.privateEventIds)
    val rows = mutableListOf<InboxRow>()
    val hidden = mutableListOf<FeedRow>()
    for (item in items) {
        val note = item.note
        if (sensitive == SensitiveContentMode.HIDE && note.hasContentWarning) continue
        if (muted(note.rootId) || muted(note.replyToId)) continue
        // Only the thread needs these links. Its flattener prunes branches with no visible descendant.
        if (isMuted(note, mutes)) hidden.add(note.copy(
            pubkey = "", content = "", tags = "[]", hasContentWarning = false, contentWarningReason = null,
        )) else rows.add(item)
    }
    return ModeratedInbox(rows, hidden)
}

/** Project arrivals from local data only. Seeing an envelope never requests an author. */
internal fun inboxRows(
    visible: ModeratedInbox, owner: String, follows: Set<String>,
    filter: WotScoreFilter?, lookup: (String) -> WotLookup,
): InboxRows {
    val rows = visible.rows
    val authors = rows.mapTo(mutableSetOf()) { it.note.pubkey }
    val scores = authors.associateWith(lookup)
    val notifications = rows.filter {
        it.note.pubkey != owner && filter?.admits(scores[it.note.pubkey]) == true
    }
    return InboxRows(visible, authors.filterTo(mutableSetOf()) { it in follows }, scores, notifications)
}

/** The bounded page belongs to one foreground visit. Only the opt-in survives a restart. */
internal class InboxPageBuffer {
    private var sequence = 0L
    val items = MutableStateFlow<List<InboxRow>>(emptyList())

    fun accept(note: FeedRow) {
        val current = items.value
        if (current.any { it.note.id == note.id }) return
        val updated = (current + InboxRow(++sequence, note)).sortedByDescending { it.note.createdAt }
        var characters = 0
        items.value = updated.take(48).takeWhile {
            characters += it.note.content.length + it.note.tags.length
            characters <= 524_288
        }
    }
}

/** SessionContent owns this VM, above the navigation entries. No private saved state. */
@HiltViewModel
internal class PrivateInbox @Inject constructor(
    private val delivery: ThreadReplyDelivery,
    private val settings: SettingsStore,
    private val store: MemoryEventStore,
    private val preferences: RelayPreferencesStore,
    private val routes: NetworkRouteOwner,
    private val gate: InitGate,
    private val users: dagger.Lazy<UserRepository>,
) : ViewModel() {
    val owner = delivery.owner
    val amber get() = delivery.amber
    var enabled by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var listed by mutableStateOf<List<String>?>(null)
        private set
    var checkedAt by mutableStateOf<Long?>(null)
        private set
    var connections by mutableStateOf<Map<String, InboxStatus>>(emptyMap())
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var page by mutableStateOf<InboxRows?>(null)
        private set
    var unread by mutableStateOf(false)
        private set

    private var foreground = false
    private var connectionJob: Job? = null
    private var displayJob: Job? = null
    private val buffer = InboxPageBuffer()
    // Opaque ids suppress duplicate badges when a relay replays its initial page.
    private val read = linkedSetOf<String>()
    private var skipped = SkippedWraps()

    init {
        viewModelScope.launch {
            if (owner == null) return@launch
            enabled = try {
                settings.liveReplies(owner)
            } catch (_: java.io.IOException) {
                false
            }
            ready = true
            if (enabled && foreground) refresh()
        }
    }

    fun resume() {
        foreground = true
        if (enabled) refresh()
    }

    fun pause() {
        foreground = false
        clearPage()
    }

    fun hideForVisit() {
        clearPage()
        read.clear()
        skipped = SkippedWraps()
        if (enabled) problem = "Hidden until you reopen the app or refresh."
    }

    private fun clearPage() {
        connectionJob?.cancel()
        displayJob?.cancel()
        connectionJob = null
        displayJob = null
        buffer.items.value = emptyList()
        page = null
        connections = emptyMap()
        loading = false
        unread = false
    }

    fun setListening(value: Boolean) {
        val account = owner ?: return
        if (!ready || !delivery.active(account)) return
        if (!value) {
            clearPage()
            read.clear()
            skipped = SkippedWraps()
            enabled = false
        }
        ready = false
        viewModelScope.launch {
            try {
                settings.setLiveReplies(account, value)
                if (!delivery.active(account)) return@launch
                enabled = value
                problem = null
                if (value && foreground) refresh()
            } catch (_: java.io.IOException) {
                problem = "Couldn’t save your private inbox setting. Try again."
            } finally {
                ready = true
            }
        }
    }

    fun inspect() {
        if (listed == null && !loading && !enabled) refresh()
    }

    fun refresh() {
        val account = owner ?: return
        if (!foreground || !delivery.active(account)) return
        connectionJob?.cancel()
        loading = true
        problem = null
        connections = emptyMap()
        connectionJob = viewModelScope.launch {
            try {
                if (!gate.relaysReady) {
                    loading = false
                    problem = "Waiting for your relays."
                    gate.awaitRelays()
                }
                val changes = combine(routes.state, store.blockedRelayUrlsFlow(account)) { route, blocked -> route to blocked }
                // Inspecting the list with live replies off is strictly one lookup.
                val requests = if (enabled) changes.distinctUntilChanged() else changes.take(1)
                requests.collectLatest { (route, blocked) ->
                    connections = emptyMap()
                    if (route.phase != RoutePhase.Ready) {
                        loading = false
                        problem = "Waiting for your connection."
                        return@collectLatest
                    }
                    loading = true
                    problem = null
                    val addresses = delivery.listed(account)
                    ensureActive()
                    if (!delivery.active(account)) return@collectLatest
                    loading = false
                    if (addresses == null) {
                        problem = "Couldn’t check your private inbox list."
                        return@collectLatest
                    }
                    listed = addresses
                    checkedAt = System.currentTimeMillis() / 1000
                    if (!enabled) return@collectLatest
                    val targets = addresses.inboxTargets(blocked.toSet())
                    if (targets.isEmpty()) {
                        problem = if (addresses.isEmpty()) "No private inbox relays found."
                            else "All your private inbox relays are blocked."
                        return@collectLatest
                    }
                    connections = targets.associateWith { InboxStatus.Connecting }
                    val updates = delivery.listen(account, targets, skipped) ?: throw AmberReplyUnavailable()
                    updates.collect(::receive)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connections = emptyMap()
                loading = false
                problem = if (e is AmberReplyUnavailable) AMBER_REQUIRED else "Couldn’t check your private inbox."
            }
        }
    }

    /** The only input here is the verified, account-bound private socket stream. */
    internal fun receive(update: InboxUpdate) {
        val account = owner ?: return
        if (!foreground || !enabled || connectionJob?.isActive != true || !delivery.active(account)) return
        when (update) {
            is InboxUpdate.Listening -> connections = connections + (update.url to
                if (update.partial) InboxStatus.Partial else InboxStatus.Listening)
            is InboxUpdate.Stopped -> connections = connections + (update.url to InboxStatus.Disconnected)
            is InboxUpdate.Reply -> {
                buffer.accept(update.rumor.forModeration())
                if (displayJob == null) observeRows(account)
            }
        }
    }

    private fun observeRows(account: String) {
        displayJob = viewModelScope.launch {
            val visible = combine(buffer.items, store.ownMuteListFlow(), preferences.sensitiveContentMode, ::visibleInboxRows)
            combine(visible, store.followsFlow(account), preferences.wotScoreFilter, store.wotSignalFlow) {
                    items, follows, filter, _ ->
                inboxRows(items, account, follows, filter, store::wotFor)
            }.distinctUntilChanged { a, b ->
                a.rows == b.rows && a.visible.muted == b.visible.muted && a.scores == b.scores &&
                    a.follows == b.follows && a.notifications == b.notifications
            }.flowOn(Dispatchers.Default).collect { result ->
                if (!delivery.active(account)) return@collect
                page = result
                unread = result.notifications.any { it.note.id !in read }
            }
        }
    }

    fun markSeen(rows: List<InboxRow>) {
        rows.forEach { read.add(it.note.id) }
        while (read.size > 96) read.remove(read.first())
        unread = page?.notifications.orEmpty().any { it.note.id !in read }
    }

    /** Enqueue only a visible sender's public key in the usual deduplicated profile batch. */
    suspend fun requestVisibleProfile(pubkey: String) {
        val account = owner ?: return
        if (!foreground || !delivery.active(account) || !gate.relaysReady || routes.state.value.phase != RoutePhase.Ready) return
        users.get().fetchMissingProfiles(listOf(pubkey))
    }

    fun profile(pubkey: String) = CardDataFlow(store.userEntityFlow(pubkey)) { store.getUserEntity(pubkey) }

    /** Navigation may reference an independently known public root only on an explicit tap. */
    fun knownRoot(row: FeedRow): String? {
        if (owner == null || !delivery.active(owner) || page?.rows?.none { it.note === row } != false) return null
        val root = row.rootId ?: return null
        return root.takeIf { delivery.thread(it)?.root == root }
    }

    override fun onCleared() {
        pause()
        read.clear()
        super.onCleared()
    }
}
