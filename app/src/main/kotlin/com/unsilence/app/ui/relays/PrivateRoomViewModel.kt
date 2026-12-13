package com.unsilence.app.ui.relays

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.unsilence.app.data.network.transport.PrivateRelayTransport
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.EventProcessor
import com.unsilence.app.data.relay.PrivateRelayStore
import com.unsilence.app.data.relay.PrivateRoomSession
import com.unsilence.app.data.relay.ROOM_PAGE_SIZE
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.RoomAccess
import com.unsilence.app.data.relay.RoomDraft
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import javax.inject.Inject

internal enum class RoomStatus(val label: String) {
    Connecting("Connecting…"), Online("Connected"), Offline("Disconnected"),
    RequiresDirect("Requires Direct"), RequiresTor("Requires Tor"), WaitingForVpn("Waiting for Tailscale"),
    Unavailable("Private relay unavailable"),
}

internal data class RoomSend(val id: String?, val boost: Boolean, val retry: Event? = null)

/** One instance per navigation entry. Never change its destination, even across signer handoffs. */
@HiltViewModel
internal class PrivateRoomViewModel internal constructor(
    val owner: String,
    private val store: PrivateRelayStore,
    private val routes: NetworkRouteOwner,
    private val transport: PrivateRelayTransport,
    private val processor: EventProcessor,
    private val memory: MemoryEventStore,
    val sensitiveMode: StateFlow<SensitiveContentMode>,
    private val sign: suspend (EventTemplate<out Event>, String) -> Event?,
) : ViewModel() {
    @Inject constructor(
        keys: KeyManager, store: PrivateRelayStore, routes: NetworkRouteOwner, transport: PrivateRelayTransport,
        processor: EventProcessor, memory: MemoryEventStore, prefs: RelayPreferencesStore, signing: SigningManager,
    ) : this(keys.getPublicKeyHex().orEmpty(), store, routes, transport, processor, memory,
        prefs.sensitiveContentMode, { template, owner -> signing.sign(template, owner) })

    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val notes = PrivateRoomNotes(owner, memory::getUserEntity)
    @Volatile private var session: PrivateRoomSession? = null
    private var address: PrivateRelayAddress? = null
    val routeLabel get() = if (address?.route == NetworkRoute.Tor) "Tor" else "Direct"
    val status = MutableStateFlow(RoomStatus.Connecting)
    val access = MutableStateFlow(RoomAccess.Open)
    private val signing = MutableStateFlow(false)
    private val foreground = MutableStateFlow(true)
    val cards = MutableStateFlow<List<RoomNote>>(emptyList())
    val notices = Channel<String>(Channel.BUFFERED)

    var composing by mutableStateOf(false)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var editor by mutableStateOf(RoomDraft())
        private set
    var saved by mutableStateOf<RoomDraft?>(null)
        private set
    var pending by mutableStateOf<RoomSend?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var signingIn by mutableStateOf(false)
        private set
    val dirty get() = if (saved == null) editor.text.isNotBlank() else editor != saved

    fun mediaCalls(item: RoomMedia) = address?.let { target ->
        session?.let { visit -> routes.privateMedia(owner, target.route, item) { session === visit } }
    }

    // Observe pause independently of Compose frames. A stopped activity may
    // not produce another frame until the owner returns.
    suspend fun followLifecycle(url: String, states: StateFlow<Lifecycle.State>) =
        withContext(Dispatchers.Main.immediate) {
            combine(states, signing) { state, signerOpen ->
                foreground.value = state == Lifecycle.State.RESUMED
                foreground.value || (signerOpen && state != Lifecycle.State.DESTROYED)
            }.distinctUntilChanged().collectLatest { active -> if (active) visit(url) }
        }

    /** Called only by the foreground room. Storage edits never restart a live read. */
    suspend fun visit(url: String) {
        val target = PrivateRelayAddress.parse(url)
        if (target == null || target.url != url || owner.isBlank() || (address != null && address?.url != url)) {
            status.value = RoomStatus.Unavailable
            return
        }
        try {
            val entry = store.entries(owner).map { entries -> entries.find { it.url == url && it.saved } }
            if (address == null) {
                val restored = entry.first() ?: run {
                    status.value = RoomStatus.Unavailable
                    return
                }
                saved = restored.draft
                composing = saved != null
                editor = saved ?: RoomDraft()
                address = target
            }
            withContext(worker) {
                combine(entry.map { it != null }.distinctUntilChanged(), routes.state) { present, route ->
                    when {
                        !present -> RoomStatus.Unavailable
                        route.route != target.route -> if (target.route == NetworkRoute.Tor)
                            RoomStatus.RequiresTor else RoomStatus.RequiresDirect
                        route.phase != RoutePhase.Ready -> RoomStatus.Connecting
                        else -> null
                    }
                }.distinctUntilChanged().collectLatest { blocked ->
                    if (blocked != null) {
                        status.value = blocked
                        return@collectLatest
                    }
                    transport.networks(target).collectLatest { vpn ->
                        if (target.needsVpn && vpn == null) {
                            status.value = RoomStatus.WaitingForVpn
                        } else {
                            // A signer handoff may keep the existing socket, never start another.
                            foreground.first { it }
                            access.value = RoomAccess.Open
                            status.value = RoomStatus.Connecting
                            try {
                                val live = PrivateRoomSession(transport.connection(owner, target, vpn), processor) {
                                    access.value = it
                                }
                                var render: Job? = null
                                val authors = mutableSetOf<String>()
                                var cardsChanged = false
                                live.read(onConnected = {
                                    session = live
                                    status.value = RoomStatus.Online
                                }) { batch ->
                                    // A reconnect may need fresh authorization. Only ask about authors
                                    // whose signed notes have arrived on this socket.
                                    for (event in batch) {
                                        if (authors.size == ROOM_PAGE_SIZE) break
                                        if (event.kind == 1) authors.add(event.pubkey)
                                    }
                                    // A relay can stream the initial history one event at a time.
                                    // Coalesce the projection only during bursts, with no idle timer.
                                    if (notes.add(batch, memory.getMuteList(owner))) cardsChanged = true
                                    if ((cardsChanged || authors.isNotEmpty()) && render?.isActive != true) {
                                        render = viewModelScope.launch(worker) {
                                            delay(50)
                                            if (cardsChanged) {
                                                cards.value = notes.cards()
                                                cardsChanged = false
                                            }
                                            if (session === live && authors.isNotEmpty()) {
                                                live.requestProfiles(notes.missingAuthors().filter { it in authors })
                                            }
                                            authors.clear()
                                        }
                                    }
                                }
                            } catch (_: Exception) {
                                // Keep watching for VPN loss and return after a failed handshake.
                                currentCoroutineContext().ensureActive()
                            } finally {
                                session = null
                                status.value = RoomStatus.Offline
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            status.value = RoomStatus.Offline
        }
    }

    fun cachedAuthor() = memory.getUserEntity(owner)

    fun refresh() {
        val live = session ?: return
        if (refreshing || signingIn || pending != null || !access.value.canPost) return
        refreshing = true
        viewModelScope.launch {
            try {
                val complete = withContext(worker) { session === live && live.refresh() }
                if (!complete && session === live) notices.trySend("Couldn’t refresh room")
            } finally {
                refreshing = false
            }
        }
    }

    fun openComposer() {
        if (address != null && pending == null && !saving && !signingIn) composing = true
    }

    fun closeComposer() {
        if (saving || pending != null) return
        editor = saved ?: RoomDraft()
        composing = false
    }

    fun edit(draft: RoomDraft) {
        if (pending == null && !saving && address != null) editor = draft
    }

    fun reply(row: FeedRow, quote: Boolean) {
        openComposer()
        if (!composing) return
        val reference = row.roomReference(quote)
        if (saved != null && saved?.reference != reference) {
            notices.trySend("Finish your room draft first")
        } else {
            edit(editor.copy(reference = reference))
        }
    }

    suspend fun saveDraft(draft: RoomDraft?): Boolean {
        val url = address?.url ?: return false
        if (saving || pending != null) return false
        saving = true
        return try {
            if (draft == null) store.discardDraft(owner, url) else store.saveDraft(owner, url, draft)
            saved = draft
            editor = draft ?: RoomDraft()
            true
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            notices.trySend("Couldn’t update draft")
            false
        } finally {
            saving = false
        }
    }

    fun cancelRetry() {
        if (pending?.retry != null) pending = null
    }

    fun retry() {
        pending?.takeIf { it.retry != null }?.let(::publish)
    }

    // Amber can cover the activity. Keep a challenge alive only through a
    // user-requested signer handoff, bounded even if the signer never returns.
    private suspend fun signForRoom(template: EventTemplate<out Event>): Event? {
        signing.value = true
        return try {
            withTimeoutOrNull(60_000) {
                val signed = sign(template, owner) ?: return@withTimeoutOrNull null
                foreground.first { it }
                signed.takeIf { it.pubKey == owner }
            }
        } finally {
            signing.value = false
        }
    }

    fun signIn() {
        if (signingIn || (pending != null && pending?.retry == null)) return
        val target = address ?: return
        val socket = session ?: return
        val prompt = socket.challenge ?: return
        signingIn = true
        viewModelScope.launch {
            try {
                val ok = withContext(worker) {
                    suspend fun current() = session === socket && routes.privateRelayLane(owner, target.route) != null &&
                        store.isSaved(owner, target)
                    current() && socket.signIn(prompt, target, owner) { template ->
                        val signed = withContext(Dispatchers.Main.immediate) { signForRoom(template) }
                        signed?.takeIf { current() }
                    }
                }
                if (!ok && session === socket) {
                    val reason = socket.refusal?.takeIf { it.isNotBlank() }
                    notices.trySend(if (reason == null) "Couldn’t sign in to relay" else "Relay refused sign-in · $reason")
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                notices.trySend("Couldn’t sign in to relay")
            } finally {
                signingIn = false
            }
        }
    }

    fun send(id: String? = null, boost: Boolean = false) {
        if (pending == null && (id != null || editor.text.isNotBlank())) publish(RoomSend(id, boost))
    }

    private fun publish(action: RoomSend) {
        val target = address ?: return
        if (saving || signingIn || status.value != RoomStatus.Online || !access.value.canPost) {
            notices.trySend("Connect to the room first")
            return
        }
        val draft = editor
        pending = action.copy(retry = null)
        viewModelScope.launch {
            var signed = action.retry
            try {
                val socket = withContext(worker) { session }
                if (socket != null && store.isSaved(owner, target) && routes.privateRelayLane(owner, target.route) != null) {
                    if (signed == null) {
                        val template = withContext(worker) {
                            val now = System.currentTimeMillis() / 1000
                            if (action.id == null) draft.template(now) else notes.action(action.id, action.boost, now)
                        }
                        signed = template?.let { signForRoom(it) }
                    }
                    val event = signed
                    if (event != null && store.isSaved(owner, target) && routes.privateRelayLane(owner, target.route) != null &&
                        withContext(worker) { session === socket && socket.send(event) }
                    ) {
                        pending = null
                        if (action.id == null) {
                            editor = RoomDraft()
                            if (saved != null) saveDraft(null)
                            closeComposer()
                            notices.trySend("Sent to private relay")
                        }
                        return@launch
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
            pending = signed?.let { action.copy(retry = it) }
            if (pending == null) notices.trySend("Couldn’t send to private relay")
        }
    }
}
