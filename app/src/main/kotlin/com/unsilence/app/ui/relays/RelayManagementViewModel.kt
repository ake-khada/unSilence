package com.unsilence.app.ui.relays

import android.net.Uri
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.relay.RelayDirectoryEntry
import android.util.Log
import androidx.lifecycle.ViewModel
import com.unsilence.app.ui.shared.PendingEdits
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.blossom.uploadFailureMessage
import com.unsilence.app.data.blossom.BlossomImageUploader
import com.unsilence.app.data.memory.RelayHealthInfo
import com.unsilence.app.data.memory.FavoriteEntry
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.RelayConfig
import com.unsilence.app.data.memory.RelaySet
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.relay.RelayCapabilitiesStore
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.isOnionRelay
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.data.relay.toEventJson
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import com.unsilence.app.ui.shared.EditorImageResult

sealed interface RelaySetSaveState {
    data object Idle : RelaySetSaveState
    data object Saving : RelaySetSaveState
    data object Saved : RelaySetSaveState
    data class Failed(val message: String) : RelaySetSaveState
}

@HiltViewModel
class RelayManagementViewModel @Inject internal constructor(
    private val memoryEventStore: MemoryEventStore,
    private val relayPreferencesStore: RelayPreferencesStore,
    private val relayPool: RelayPool,
    private val relayCapabilitiesStore: RelayCapabilitiesStore,
    private val keyManager: KeyManager,
    private val signingManager: SigningManager,
    private val blossomImageUploader: BlossomImageUploader,
    routes: NetworkRouteOwner,
    private val initGate: com.unsilence.app.data.init.InitGate,
) : ViewModel() {
    internal val relayHistory = routes.relayHistory
    internal val pendingEdits = PendingEdits(viewModelScope)


    /** User-initiated one-shot RTT probe for the "Test" action (no background/persistence). */
    suspend fun measureRtt(url: String): Int? = relayPool.measureRtt(url)

    /** §05 detail page: device NIP-11 overlay + live RTT + reachability for one relay. */
    suspend fun loadRelayDetail(url: String): RelayDirectoryEntry? {
        val key = normalizeRelayEndpoint(url) ?: return null
        if (relayHistory.value.route != NetworkRoute.Tor && isOnionRelay(key)) {
            return relayDirectory.value[key]?.copy(ourRttMs = null) ?: RelayDirectoryEntry(key)
        }
        return relayPool.buildRelayDetail(key)
    }

    /** Reactive profile for the relay's operator (NIP-11 pubkey) — resolves the npub to a
     *  NIP-05 / display name once the kind-0 is in MES. */
    fun operatorProfileFlow(pubkeyHex: String): Flow<UserEntity?> =
        memoryEventStore.profileFlow(pubkeyHex)
            .map { memoryEventStore.getUserEntity(pubkeyHex) }
            .flowOn(Dispatchers.Default)

    /** On detail-open: fetch the operator's kind-0 so the npub resolves to a name/NIP-05. */
    fun fetchOperatorProfile(pubkeyHex: String) {
        viewModelScope.launch(Dispatchers.IO) { relayPool.fetchProfiles(listOf(pubkeyHex)) }
    }

    /** §04 Discovery: the relay-directory firehose now runs ONLY when Discovery opens (never on
     *  relay-management open, never cold-start/background). Single-flight + 6h TTL inside. */
    fun ensureDirectory() {
        viewModelScope.launch(Dispatchers.IO) { relayPool.ensureDirectoryFresh() }
    }

    /** Built directory, reactive (emits after each build) + a build-in-flight flag. */
    val relayDirectory: kotlinx.coroutines.flow.StateFlow<Map<String, com.unsilence.app.data.relay.RelayDirectoryEntry>> =
        relayPool.directoryFlow
    val directoryBuilding: kotlinx.coroutines.flow.StateFlow<Boolean> = relayPool.directoryBuilding

    val ownerPubkey: String? get() = keyManager.getPublicKeyHex()
    private val imageOwner = ownerPubkey

    /** Kind 10002 read/write relays. */
    val readWriteRelays: Flow<List<RelayConfig>> =
        ownerPubkey?.let { memoryEventStore.readWriteRelayConfigsFlow(it) } ?: emptyFlow()

    /** Kind 10006 blocked relays. */
    val blockedRelays: Flow<List<String>> =
        ownerPubkey?.let { memoryEventStore.blockedRelayUrlsFlow(it) } ?: emptyFlow()

    /** Kind 10007 search relays. */
    val searchRelays: Flow<List<String>> =
        ownerPubkey?.let { memoryEventStore.searchRelayUrlsFlow(it) } ?: emptyFlow()

    /** Kind 10012 favorite relays. */
    val favoriteRelays: Flow<List<FavoriteEntry>> =
        ownerPubkey?.let { memoryEventStore.favoriteRelayConfigsFlow(it) } ?: emptyFlow()

    /** Kind 99 (local-only) indexer relays. */
    val indexerRelays: Flow<List<String>> = relayPreferencesStore.indexerRelayUrlsFlow()

    /** Kind 30002 relay sets. */
    val relaySets: Flow<List<RelaySet>> =
        ownerPubkey?.let { memoryEventStore.getAllSetsFlow(it) } ?: emptyFlow()

    private var editorSnapshot: Pair<String, RelaySet?>? = null

    suspend fun resolveForEdit(dTag: String): RelaySet? {
        editorSnapshot?.takeIf { it.first == dTag }?.let { return it.second }
        initGate.awaitSnapshot()
        val relaySet = ownerPubkey?.let { memoryEventStore.getRelaySet(it, dTag) }
        editorSnapshot = dTag to relaySet
        return relaySet
    }

    /** Monitor observations and device NIP-11 identity keyed by URL. */
    val relayHealth: Flow<Map<String, RelayHealthInfo>> =
        memoryEventStore.relayHealthFlow()

    val publishing = MutableStateFlow(false)
    private val _uploadingRelaySetImage = MutableStateFlow(false)
    val uploadingRelaySetImage: StateFlow<Boolean> = _uploadingRelaySetImage.asStateFlow()
    private val imageResults = Channel<EditorImageResult>(Channel.BUFFERED)
    internal val imageUploadResults = imageResults.receiveAsFlow()
    private val publishMutex = Mutex()
    private val _relaySetSave = MutableStateFlow<RelaySetSaveState>(RelaySetSaveState.Idle)
    val relaySetSave = _relaySetSave.asStateFlow()
    fun consumeRelaySetSaveResult() { _relaySetSave.value = RelaySetSaveState.Idle }

    // ── Kind 10002: Read/Write relays ─────────────────────────────────────────

    fun addReadWriteRelay(url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            relayCapabilitiesStore.clearCooldownForRelay(normalized)
            memoryEventStore.addReadWriteRelay(pk, RelayConfig(normalized, null))
            publishChanges(10002)
        }
    }

    fun removeReadWriteRelay(url: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeReadWriteRelay(pk, url)
            publishChanges(10002)
        }
    }

    fun toggleMarker(relay: RelayConfig) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            val newMarker = when (relay.marker) {
                null    -> "read"
                "read"  -> "write"
                "write" -> null
                else    -> null
            }
            memoryEventStore.updateRelayMarker(pk, relay.url, newMarker)
            publishChanges(10002)
        }
    }

    /** Set a specific R/W marker (null = read+write, "read" = read-only, "write" = write-only)
     *  via the SAME kind-10002 path as toggleMarker — for the independent R / W toggle pills. */
    fun setRelayMarker(relay: RelayConfig, marker: String?) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.updateRelayMarker(pk, relay.url, marker)
            publishChanges(10002)
        }
    }

    // ── Kind 10006: Blocked relays ────────────────────────────────────────────

    fun addBlockedRelay(url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.addBlockedRelay(pk, normalized)
            relayPool.onBlockedRelaysChanged(memoryEventStore.getBlockedRelayUrls(pk).toSet())
            publishChanges(10006)
        }
    }

    fun removeBlockedRelay(url: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeBlockedRelay(pk, url)
            relayPool.onBlockedRelaysChanged(memoryEventStore.getBlockedRelayUrls(pk).toSet())
            publishChanges(10006)
        }
    }

    // ── Kind 10007: Search relays ─────────────────────────────────────────────

    fun addSearchRelay(url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            relayCapabilitiesStore.clearCooldownForRelay(normalized)
            memoryEventStore.addSearchRelay(pk, normalized)
            publishChanges(10007)
        }
    }

    fun removeSearchRelay(url: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeSearchRelay(pk, url)
            publishChanges(10007)
        }
    }

    // ── Kind 10012: Favorite relays ────────────────────────────────────────────

    fun addFavoriteRelay(url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            relayCapabilitiesStore.clearCooldownForRelay(normalized)
            memoryEventStore.addFavoriteRelay(pk, FavoriteEntry(normalized, null))
            publishChanges(10012)
        }
    }

    fun removeFavoriteRelay(url: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeFavoriteRelay(pk, url)
            publishChanges(10012)
        }
    }

    fun addFavoriteSetRef(setRef: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.addFavoriteRelay(pk, FavoriteEntry(null, setRef))
            publishChanges(10012)
        }
    }

    fun removeFavoriteSetRef(setRef: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeFavoriteBySetRef(pk, setRef)
            publishChanges(10012)
        }
    }

    // ── Kind 99: Indexer relays (local-only, never published) ───────────────

    fun addIndexerRelay(url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        pendingEdits.launch(Dispatchers.IO) {
            relayCapabilitiesStore.clearCooldownForRelay(normalized)
            relayPreferencesStore.addIndexerUrl(normalized)
        }
    }

    fun removeIndexerRelay(url: String) {
        pendingEdits.launch(Dispatchers.IO) {
            relayPreferencesStore.removeIndexerUrl(url)
        }
    }

    // ── Kind 30002: Relay sets ────────────────────────────────────────────────

    fun saveRelaySet(draft: RelaySetEditorDraft) {
        val pk = ownerPubkey ?: return
        if (_relaySetSave.value == RelaySetSaveState.Saving) return
        _relaySetSave.value = RelaySetSaveState.Saving
        viewModelScope.launch(Dispatchers.IO) {
            try {
            val dTag = draft.dTag ?: uniqueRelaySetDTag(draft.title, pk)
            val payload = buildRelaySetPublishPayload(dTag, draft)
            val optimistic = RelaySet(
                dTag = payload.dTag,
                ownerPubkey = pk,
                title = payload.title,
                description = payload.description,
                image = payload.image,
                members = payload.members,
                relayTags = payload.tags.filter { it.size >= 2 && it[0] == "relay" },
                foreignTags = payload.tags.filter {
                    it.firstOrNull() !in setOf("d", "title", "description", "image", "relay")
                },
            )
            memoryEventStore.upsertRelaySet(optimistic)
            _relaySetSave.value = if (publishRelaySetPayload(payload)) RelaySetSaveState.Saved else
                RelaySetSaveState.Failed("Relay set was not signed. Try again.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("RelayMgmt", "Relay-set save failed", error)
                _relaySetSave.value = RelaySetSaveState.Failed("Couldn't save relay set. Try again.")
            }
        }
    }

    fun uploadRelaySetImage(
        uri: Uri,
    ) {
        if (!_uploadingRelaySetImage.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val url = blossomImageUploader.upload(uri, expectedOwner = imageOwner, maxDimension = 512)
                imageResults.send(EditorImageResult.Uploaded(url))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                imageResults.send(EditorImageResult.Failed(error.uploadFailureMessage()))
            } finally {
                _uploadingRelaySetImage.value = false
            }
        }
    }

    fun deleteRelaySet(dTag: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.deleteRelaySet(pk, dTag, nowSeconds())
            publishRelaySet(dTag)
        }
    }

    fun getSetMembers(dTag: String): Flow<List<String>> {
        val pk = ownerPubkey ?: return emptyFlow()
        return memoryEventStore.getSetMembersFlow(pk, dTag)
    }

    fun addRelayToSet(dTag: String, url: String) {
        val normalized = normalizeRelayEndpoint(url) ?: return
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.addRelayToSet(pk, dTag, normalized)
            publishRelaySet(dTag)
        }
    }

    fun removeRelayFromSet(dTag: String, url: String) {
        val pk = ownerPubkey ?: return
        pendingEdits.launch(Dispatchers.IO) {
            memoryEventStore.removeRelayFromSet(pk, dTag, url)
            publishRelaySet(dTag)
        }
    }

    // ── Publishing ────────────────────────────────────────────────────────────

    private suspend fun publishChanges(kind: Int): Unit = publishMutex.withLock {
        val pk = ownerPubkey ?: return
        publishing.value = true
        try {
            val now = nowSeconds()

            val tags: Array<Array<String>>
            val publishKind: Int

            when (kind) {
                10002 -> {
                    val allRelays = memoryEventStore.getReadWriteRelayConfigs(pk)
                    tags = allRelays.mapNotNull { relay ->
                        val isRead = relay.marker == null || relay.marker == "read"
                        val isWrite = relay.marker == null || relay.marker == "write"
                        when {
                            isRead && isWrite -> arrayOf("r", relay.url)
                            isRead            -> arrayOf("r", relay.url, "read")
                            isWrite           -> arrayOf("r", relay.url, "write")
                            else              -> null
                        }
                    }.toTypedArray()
                    publishKind = 10002
                }
                10006, 10007 -> {
                    val list = when (kind) {
                        10006 -> memoryEventStore.getBlockedRelayUrls(pk)
                        10007 -> memoryEventStore.getSearchRelayUrls(pk)
                        else -> emptyList()
                    }
                    tags = list.map { arrayOf("relay", it) }.toTypedArray()
                    publishKind = kind
                }
                10012 -> {
                    val favorites = memoryEventStore.getFavoriteRelayConfigs(pk)
                    val tagsList = mutableListOf<Array<String>>()
                    for (fav in favorites) {
                        if (fav.setRef != null) {
                            tagsList.add(arrayOf("a", fav.setRef))
                        } else if (fav.url != null) {
                            tagsList.add(arrayOf("relay", fav.url))
                        }
                    }
                    tags = tagsList.toTypedArray()
                    publishKind = 10012
                }
                else -> return
            }

            val template = EventTemplate<Event>(
                createdAt = now,
                kind      = publishKind,
                tags      = tags,
                content   = "",
            )
            val signed = signingManager.sign(template) ?: return
            // Self-insert the just-signed event into MES so it lands in eventsById and survives
            // cold-start via the ---EVENTS--- snapshot (insertFromSnapshot re-materializes the
            // derived maps on restore; the end-of-restore signal bump surfaces them in the UI).
            // Without this, own NIP-51 config (favorites/sets/relays) persists only by racy relay
            // re-fetch. Same optimistic-insert pattern as own posts.
            memoryEventStore.insert(signedToNostrEvent(signed))

            val eventJson = toEventJson(signed)
            val writeUrls = memoryEventStore.writeRelaysFor(pk)
            val indexerUrls = relayPreferencesStore.indexerRelayUrlsSnapshot()
            val targets = (writeUrls + indexerUrls).distinct()
            relayPool.publishToRelays(eventJson, targets)
            android.util.Log.w("RelayMgmt", "RELAY-LIST published kind=$publishKind id=${signed.id.take(8)}… → ${targets.size} relays: " +
                tags.joinToString(", ") { it.joinToString(":") })
        } finally {
            publishing.value = false
        }
    }

    private suspend fun publishRelaySet(dTag: String) {
        val pk = ownerPubkey ?: return
        val set = memoryEventStore.getRelaySet(pk, dTag)
        val draft = set?.let(::relaySetEditorDraft) ?: RelaySetEditorDraft(dTag = dTag)
        publishRelaySetPayload(buildRelaySetPublishPayload(dTag, draft))
    }

    private suspend fun publishRelaySetPayload(
        payload: RelaySetPublishPayload,
    ): Boolean = publishMutex.withLock {
        val pk = ownerPubkey ?: return@withLock false
        publishing.value = true
        try {
            val now = nowSeconds()
            val tags = payload.tags.map { it.toTypedArray() }.toTypedArray()

            val template = EventTemplate<Event>(
                createdAt = now,
                kind      = 30002,
                tags      = tags,
                content   = "",
            )
            val signed = signingManager.sign(template) ?: return@withLock false
            // Self-insert the just-signed event into MES so it lands in eventsById and survives
            // cold-start via the ---EVENTS--- snapshot (insertFromSnapshot re-materializes the
            // derived maps on restore; the end-of-restore signal bump surfaces them in the UI).
            // Without this, own NIP-51 config (favorites/sets/relays) persists only by racy relay
            // re-fetch. Same optimistic-insert pattern as own posts.
            memoryEventStore.insert(signedToNostrEvent(signed))

            val eventJson = toEventJson(signed)
            val writeUrls = memoryEventStore.writeRelaysFor(pk)
            val indexerUrls = relayPreferencesStore.indexerRelayUrlsSnapshot()
            relayPool.publishToRelays(eventJson, (writeUrls + indexerUrls).distinct())
            Log.w("RelayMgmt", "RELAY-LIST published kind=30002 set=${payload.dTag} id=${signed.id.take(8)}… tags: " +
                payload.tags.joinToString(", ") { it.joinToString(":") })
            true
        } finally {
            publishing.value = false
        }
    }

    private fun uniqueRelaySetDTag(title: String, owner: String): String {
        val base = relaySetDTagBase(title)
        val existing = memoryEventStore.getAllRelaySets(owner).mapTo(mutableSetOf()) { it.dTag }
        if (base !in existing) return base
        var suffix = 2
        while ("$base-$suffix" in existing) suffix++
        return "$base-$suffix"
    }

    private fun nowSeconds() = System.currentTimeMillis() / 1000L

    /** Convert a just-signed NIP-51 event to the MES NostrEvent for self-insert. Control events
     *  carry no thread context, so replyToId/rootId are null. */
    private fun signedToNostrEvent(signed: Event): NostrEvent {
        val tagsList = signed.tags.map { it.toList() }
        return NostrEvent(
            id = signed.id,
            pubkey = signed.pubKey,
            kind = signed.kind,
            content = signed.content,
            createdAt = signed.createdAt,
            tags = tagsList,
            sig = signed.sig,
            relayUrl = "",
            replyToId = null,
            rootId = null,
            hasContentWarning = false,
            contentWarningReason = null,
            firstSeenAt = System.currentTimeMillis(),
            relaysSeen = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        )
    }

}
