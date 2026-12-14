package com.unsilence.app.ui.compose

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.ui.text.TextRange
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.ui.navigation.SharedMedia
import com.unsilence.app.data.blossom.uploadFailureMessage
import com.unsilence.app.data.blossom.AttachmentQuality
import com.unsilence.app.data.blossom.BlossomBlob
import com.unsilence.app.data.blossom.BlossomClient
import com.unsilence.app.data.blossom.BlossomServersStore
import com.unsilence.app.data.blossom.ImageCompressor
import com.unsilence.app.data.blossom.VideoTranscoder
import com.unsilence.app.data.drafts.Draft
import com.unsilence.app.data.drafts.DraftBlock
import com.unsilence.app.data.drafts.isStandalone
import com.unsilence.app.data.drafts.DraftCursor
import com.unsilence.app.data.drafts.DraftContext
import com.unsilence.app.data.drafts.DraftMediaAccessException
import com.unsilence.app.data.drafts.DraftMediaLimitException
import com.unsilence.app.data.drafts.DraftStore
import com.unsilence.app.data.drafts.DraftPoll
import com.unsilence.app.data.drafts.DraftPollOption
import com.unsilence.app.data.drafts.toBlob
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.CustomEmoji
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.resolveDisplayModel
import com.unsilence.app.data.settings.SettingsStore
import com.unsilence.app.data.relay.GLOBAL_RELAY_URLS
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.recipientPublishRelays
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.data.relay.sortMentionsByWotRank
import com.unsilence.app.data.relay.toEventJson
import com.unsilence.app.data.relay.wotLookupSnapshot
import com.unsilence.app.data.repository.UserRepository
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

private const val TAG = "ComposeViewModel"
private const val MENTION_SEARCH_RESULT_LIMIT = 50
private const val PUBLISH_RELAY_READINESS_TIMEOUT_MS = 2_500L

/**
 * Resolves compose publish targets without leaking an unresolved outbox to default relays.
 * A bounded-wait timeout may still use write relays already known from verified metadata.
 */
internal fun resolveComposePublishRelays(
    configuredWriteRelays: List<String>,
    relayListSettled: Boolean,
    fallbackRelays: List<String>,
    signedAuthor: String = "",
    signedTags: List<List<String>> = emptyList(),
    cachedReadRelays: (String) -> List<String> = { emptyList() },
    blocked: Set<String> = emptySet(),
): List<String> {
    val ownTargets = when {
        configuredWriteRelays.isNotEmpty() -> configuredWriteRelays
        relayListSettled -> fallbackRelays
        else -> emptyList()
    }
    // Recipient metadata must never bypass unresolved own-relay readiness.
    if (ownTargets.isEmpty()) return emptyList()
    return recipientPublishRelays(ownTargets, signedAuthor, signedTags, cachedReadRelays, blocked)
}

internal class ComposeSessionGate(initialSessionKey: String? = null) {
    var activeSessionKey: String? = initialSessionKey
        private set

    fun begin(sessionKey: String): Boolean {
        if (activeSessionKey == sessionKey) return false
        activeSessionKey = sessionKey
        return true
    }

    fun finish(sessionKey: String): Boolean {
        if (activeSessionKey != sessionKey) return false
        activeSessionKey = null
        return true
    }
}

/** Small generation gate for the external-signer round trip. It rejects a
 * duplicate Confirm tap and makes a cancelled attempt unable to publish later. */
internal class SigningAttemptGate {
    private var generation = 0L
    private var activeToken: Long? = null

    fun begin(): Long? {
        if (activeToken != null) return null
        return (++generation).also { activeToken = it }
    }

    fun isCurrent(token: Long): Boolean = activeToken == token

    fun complete(token: Long) {
        if (activeToken == token) activeToken = null
    }

    fun cancel() {
        generation++
        activeToken = null
    }
}

@androidx.compose.runtime.Immutable
data class PollDraftOption(val id: String, val label: String = "")

@androidx.compose.runtime.Immutable
data class PollDraft(
    val enabled: Boolean = false,
    val options: List<PollDraftOption> = emptyList(),
    val multipleChoice: Boolean = false,
    val durationSeconds: Long? = null,
)

// ── Attachment state ────────────────────────────────────────────────────────

sealed interface AttachmentState {
    val uri: Uri
    val id: String
    val displayName: String
    val originalBytes: Long
    val quality: AttachmentQuality

    data class Idle(
        override val uri: Uri,
        override val id: String,
        override val displayName: String,
        override val originalBytes: Long,
        override val quality: AttachmentQuality,
    ) : AttachmentState

    data class Uploading(
        override val uri: Uri,
        override val id: String,
        override val displayName: String,
        override val originalBytes: Long,
        override val quality: AttachmentQuality,
        val phase: AttachmentUploadPhase,
        val progressPercent: Int? = null,
    ) : AttachmentState

    data class Uploaded(
        override val uri: Uri,
        override val id: String,
        override val displayName: String,
        override val originalBytes: Long,
        override val quality: AttachmentQuality,
        val blob: BlossomBlob,
    ) : AttachmentState

    data class Failed(
        override val uri: Uri,
        override val id: String,
        override val displayName: String,
        override val originalBytes: Long,
        override val quality: AttachmentQuality,
        val message: String,
        val needsReselection: Boolean = false,
    ) : AttachmentState
}

enum class AttachmentUploadPhase { Preparing, Transcoding, Uploading }

internal enum class DraftDeleteResult { DELETED, FAILED, SESSION_CHANGED }

internal enum class DraftSaveResult { SAVED, NEWER_EDITS, EMPTY, FAILED, MEDIA_ACCESS, MEDIA_LIMIT, SESSION_CHANGED }

// ── Relay publish status ────────────────────────────────────────────────────

enum class RelayPublishStatus { Pending, Accepted, Rejected, TimedOut }

// ── Send state (confirm step) ───────────────────────────────────────────────

sealed interface SendState {
    data object Composing : SendState
    data class Confirming(
        val payloadState: PublishPayloadState,
        val payload: PublishPayload,
        val notifyCandidates: List<NotifyCandidate>,
        val notifyActive: Set<String>,
    ) : SendState
    data object Signing : SendState
    data class Publishing(
        val statuses: Map<String, RelayPublishStatus>,
        val confirmation: Confirming,
    ) : SendState
    data class Failed(
        val reason: String,
        val confirmation: Confirming,
        val signedEvent: Event? = null,
    ) : SendState
    data object Sent : SendState
}

enum class NotifySource { ReplyParent, QuoteAuthor, Mention }

data class NotifyCandidate(
    val pubkey: String,
    val source: NotifySource,
    val displayName: String?,
    val picture: String?,
)

@HiltViewModel
class ComposeViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val keyManager: KeyManager,
    private val signingManager: SigningManager,
    private val relayPool: RelayPool,
    private val memoryEventStore: MemoryEventStore,
    private val userRepository: UserRepository,
    private val contentResolver: ContentResolver,
    private val blossomClient: BlossomClient,
    private val blossomServersStore: BlossomServersStore,
    private val settingsStore: SettingsStore,
    private val draftStore: DraftStore,
    private val wotHydrationCoalescer: WotHydrationCoalescer,
    private val imageCompressor: ImageCompressor,
    private val videoTranscoder: VideoTranscoder,
    private val initGate: InitGate,
) : ViewModel() {

    private val restoredEditor = decodeComposeEditor(
        savedStateHandle.get<Bundle>(EDITOR_STATE_KEY)?.getString(EDITOR_JSON_KEY),
    )
    private val composeSessionGate = ComposeSessionGate(
        savedStateHandle.get<String>(ACTIVE_SESSION_KEY).takeIf { restoredEditor != null },
    )

    internal fun beginComposeSession(sessionKey: String): Boolean {
        val beginsNewSession = composeSessionGate.begin(sessionKey)
        if (beginsNewSession) {
            savedStateHandle[ACTIVE_SESSION_KEY] = sessionKey
            savedStateHandle.remove<Bundle>(EDITOR_STATE_KEY)
        }
        return beginsNewSession
    }

    internal fun finishComposeSession(sessionKey: String) {
        if (composeSessionGate.finish(sessionKey)) {
            cancelPendingSigning()
            cancelAttachmentUploads()
            highlight = null
            incomingBlocks = null
            savedStateHandle.remove<String>(ACTIVE_SESSION_KEY)
            savedStateHandle.remove<Bundle>(EDITOR_STATE_KEY)
        }
    }

    /** Pubkey for the avatar in the compose UI. */
    val pubkeyHex: String? = keyManager.getPublicKeyHex()

    /** Signed-in user's profile for the compose header. */
    val userEntity: StateFlow<com.unsilence.app.data.memory.UserEntity?> = pubkeyHex?.let { pk ->
        userRepository.userFlow(pk)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    } ?: MutableStateFlow(null)

    // ── Block-based content model ───────────────────────────────────────────

    private val _blocks = MutableStateFlow(
        restoredEditor?.restoreBlocks() ?: listOf(ComposeBlock.Text("")),
    )
    val blocks: StateFlow<List<ComposeBlock>> = _blocks.asStateFlow()
    private val attachmentUploadJobs = mutableMapOf<String, Job>()

    private val _pollDraft = MutableStateFlow(restoredEditor?.restorePoll() ?: PollDraft())
    val pollDraft: StateFlow<PollDraft> = _pollDraft.asStateFlow()

    private fun newPollOption() = PollDraftOption(UUID.randomUUID().toString().replace("-", "").take(10))

    fun togglePoll() {
        _pollDraft.update { current ->
            if (current.enabled) PollDraft()
            else PollDraft(
                enabled = true,
                options = listOf(newPollOption(), newPollOption()),
                durationSeconds = 86_400L,
            )
        }
    }

    fun updatePollOption(id: String, label: String) {
        _pollDraft.update { draft ->
            draft.copy(options = draft.options.map { if (it.id == id) it.copy(label = label.take(300)) else it })
        }
    }

    fun addPollOption() {
        _pollDraft.update { draft ->
            if (!draft.enabled || draft.options.size >= 10) draft
            else draft.copy(options = draft.options + newPollOption())
        }
    }

    fun removePollOption(id: String) {
        _pollDraft.update { draft ->
            if (draft.options.size <= 2) draft
            else draft.copy(options = draft.options.filterNot { it.id == id })
        }
    }

    fun setPollMultipleChoice(enabled: Boolean) {
        _pollDraft.update { it.copy(multipleChoice = enabled) }
    }

    fun setPollDuration(seconds: Long?) {
        _pollDraft.update { it.copy(durationSeconds = seconds?.takeIf { value -> value > 0L }) }
    }

    /** Derived attachment list — preserves existing ComposeScreen binding. */
    val attachments: StateFlow<List<AttachmentState>> = _blocks
        .map { blocks ->
            blocks.filterIsInstance<ComposeBlock.Attachment>()
                .map { it.state }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasAnyUserContent: StateFlow<Boolean> = _blocks
        .map { blocks ->
            blocks.any { block ->
                when (block) {
                    is ComposeBlock.Text -> block.content.isNotBlank()
                    is ComposeBlock.Attachment -> true
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val hasDraftableContent: StateFlow<Boolean> = combine(_blocks, _pollDraft) { blocks, poll ->
            hasAnyContent(blocks) || poll.enabled
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val hasUnsavedMedia: StateFlow<Boolean> = _blocks
        .map { blocks ->
            blocks.any {
                it is ComposeBlock.Attachment && it.state !is AttachmentState.Uploaded
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val canPublish: StateFlow<Boolean> = combine(_blocks, _pollDraft) { blocks, poll ->
            val hasText = blocks.any { it is ComposeBlock.Text && it.content.isNotBlank() }
            val hasUploaded = blocks.any {
                it is ComposeBlock.Attachment && it.state is AttachmentState.Uploaded
            }
            val unfinished = blocks.any { it is ComposeBlock.Attachment && it.state !is AttachmentState.Uploaded }
            if (poll.enabled) {
                hasText && poll.options.count { it.label.isNotBlank() } >= 2 && !unfinished
            } else {
                (hasText || hasUploaded) && !unfinished
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // ── Send state (confirm step) ────────────────────────────────────────

    private val _sendState = MutableStateFlow<SendState>(SendState.Composing)
    val sendState: StateFlow<SendState> = _sendState.asStateFlow()
    private val signingAttemptGate = SigningAttemptGate()
    private var signingJob: Job? = null

    // ── NIP-36 sensitive toggle ─────────────────────────────────────────────

    private val _isSensitive = MutableStateFlow(restoredEditor?.isSensitive ?: false)
    val isSensitive: StateFlow<Boolean> = _isSensitive.asStateFlow()

    internal val savedDraftKey = savedStateHandle.getStateFlow<String?>(SAVED_DRAFT_KEY, null)
    private val _savedDraftFingerprint = MutableStateFlow<String?>(null)
    val hasUnsavedDraftChanges: StateFlow<Boolean> = combine(
        _blocks,
        _isSensitive,
        _savedDraftFingerprint,
        _pollDraft,
    ) { blocks, isSensitive, savedFingerprint, poll ->
        (hasAnyContent(blocks) || poll.enabled) &&
            currentContentFingerprint(blocks, isSensitive, poll) != savedFingerprint
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun toggleSensitive() { _isSensitive.value = !_isSensitive.value }

    // ── Focus tracking + mention insertion ──────────────────────────────────

    private val _focusedBlockId = MutableStateFlow<String?>(null)

    fun setFocusedBlock(id: String?) { _focusedBlockId.value = id }

    private val _pendingMentionInsert = MutableStateFlow<Pair<String, String>?>(null) // (blockId, text)
    val pendingMentionInsert: StateFlow<Pair<String, String>?> = _pendingMentionInsert.asStateFlow()

    fun consumeMentionInsert() { _pendingMentionInsert.value = null }

    // ── Mention picker ────────────────────────────────────────────────────

    private val _mentionPickerOpen = MutableStateFlow(false)
    val mentionPickerOpen: StateFlow<Boolean> = _mentionPickerOpen.asStateFlow()

    private val _mentionQuery = MutableStateFlow("")
    val mentionQuery: StateFlow<String> = _mentionQuery.asStateFlow()
    private val _mentionWotSubjects = MutableStateFlow<Set<String>>(emptySet())
    val mentionWotLookups: StateFlow<Map<String, WotLookup>> =
        combine(_mentionWotSubjects, memoryEventStore.wotSignalFlow) { subjects, _ ->
            wotLookupSnapshot(subjects, memoryEventStore::displayWotFor)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val mentionFollows: StateFlow<List<UserEntity>> = pubkeyHex?.let { pk ->
        combine(
            memoryEventStore.followsFlow(pk),
            memoryEventStore.profileSignalFlow,
            memoryEventStore.wotSignalFlow,
        ) { followPubkeys, _, _ ->
            val users = followPubkeys
                .mapNotNull { memoryEventStore.getUserEntity(it) }
            val sorted = sortMentionsByWotRank(users, memoryEventStore::wotFor)
            updateMentionWotSubjects(sorted)
            sorted
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    } ?: MutableStateFlow(emptyList())

    @OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val mentionSearchResults: StateFlow<List<UserEntity>> =
        _mentionQuery
            .debounce(150)
            .distinctUntilChanged()
            .flatMapLatest { q ->
                if (q.isBlank()) flowOf(emptyList())
                else combine(
                    memoryEventStore.searchUsersFlow(q),
                    memoryEventStore.wotSignalFlow,
                ) { users, _ ->
                    val sorted = sortMentionsByWotRank(users, memoryEventStore::wotFor)
                        .take(MENTION_SEARCH_RESULT_LIMIT)
                    updateMentionWotSubjects(sorted)
                    sorted
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun openMentionPicker() { _mentionPickerOpen.value = true; _mentionQuery.value = "" }
    fun closeMentionPicker() { _mentionPickerOpen.value = false }
    fun setMentionQuery(q: String) { _mentionQuery.value = q }

    private fun updateMentionWotSubjects(users: List<UserEntity>) {
        val subjects = users.map { it.pubkey }.toSet()
        _mentionWotSubjects.value = subjects
        wotHydrationCoalescer.requestHydration(subjects)
    }

    fun selectMention(user: UserEntity) {
        val npub = runCatching { user.pubkey.hexToByteArray().toNpub() }.getOrNull() ?: return
        val mentionText = "nostr:$npub "
        val blockId = _focusedBlockId.value
            ?: _blocks.value.firstOrNull { it is ComposeBlock.Text }?.id
            ?: return
        _pendingMentionInsert.value = blockId to mentionText
        closeMentionPicker()
    }

    // ── Emoji picker ──────────────────────────────────────────────────────

    private val _emojiPickerOpen = MutableStateFlow(false)
    val emojiPickerOpen: StateFlow<Boolean> = _emojiPickerOpen.asStateFlow()

    private val _pendingEmojiInsert = MutableStateFlow<Pair<String, String>?>(null) // (blockId, text)
    val pendingEmojiInsert: StateFlow<Pair<String, String>?> = _pendingEmojiInsert.asStateFlow()

    // Picker selections are payload data, not just editor text. Retain their URLs so
    // an emoji-set hydration/replacement race cannot publish an untagged shortcode.
    private val _selectedEmojiUrls = MutableStateFlow(
        restoredEditor?.selectedEmojiUrls.orEmpty(),
    )

    fun consumeEmojiInsert() { _pendingEmojiInsert.value = null }

    val resolvedEmojis: StateFlow<List<CustomEmoji>> =
        pubkeyHex?.let { pk ->
            memoryEventStore.resolvedEmojisFlow(pk)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        } ?: MutableStateFlow(emptyList())

    val emojiCategories: StateFlow<List<Pair<String, List<CustomEmoji>>>> =
        pubkeyHex?.let { pk ->
            memoryEventStore.resolvedEmojisBySetFlow(pk)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        } ?: MutableStateFlow(emptyList())

    val pinnedEmojiShortcodes: StateFlow<Set<String>> = settingsStore.pinnedEmojiShortcodes

    fun openEmojiPicker() { _emojiPickerOpen.value = true }
    fun closeEmojiPicker() { _emojiPickerOpen.value = false }

    fun selectEmoji(emoji: CustomEmoji) {
        val normalized = normalizeComposeShortcode(emoji.shortcode) ?: run {
            closeEmojiPicker()
            return
        }
        val insertText = ":$normalized: "
        val blockId = _focusedBlockId.value
            ?: _blocks.value.firstOrNull { it is ComposeBlock.Text }?.id
            ?: return
        _selectedEmojiUrls.update { it + (normalized to emoji.url) }
        _pendingEmojiInsert.value = blockId to insertText
        closeEmojiPicker()
    }

    fun toggleEmojiPin(shortcode: String) {
        viewModelScope.launch {
            val current = settingsStore.pinnedEmojiShortcodes.value
            val updated = if (shortcode in current) current - shortcode else current + shortcode
            settingsStore.setPinnedEmojiShortcodes(updated)
        }
    }

    fun updateTextBlock(id: String, text: String) {
        _blocks.update { blocks ->
            blocks.map { block ->
                if (block is ComposeBlock.Text && block.id == id) {
                    block.copy(content = text)
                } else block
            }
        }
    }

    init {
        viewModelScope.launch { blossomServersStore.initialize() }
        savedStateHandle.setSavedStateProvider(EDITOR_STATE_KEY) {
            Bundle().apply {
                // Do not recover a share that the user never edited.
                val untouchedShare = _blocks.value == incomingBlocks &&
                    !_pollDraft.value.enabled && !_isSensitive.value
                if (composeSessionGate.activeSessionKey != null && !untouchedShare && highlight == null) {
                    editorSelection?.let { (id, range) ->
                        putString("cursor_block", id)
                        putInt("cursor_start", range.start)
                        putInt("cursor_end", range.end)
                    }
                    encodeComposeEditor(
                        captureComposeEditor(
                            blocks = _blocks.value,
                            poll = _pollDraft.value,
                            isSensitive = _isSensitive.value,
                            selectedEmojiUrls = _selectedEmojiUrls.value,
                            sharedMediaId = (incomingBlocks?.firstOrNull() as? ComposeBlock.Attachment)?.id,
                        ),
                    )?.let { putString(EDITOR_JSON_KEY, it) }
                }
            }
        }
    }

    // New standalone posts need distinct identities. Older drafts can still have the key "new".
    private fun draftKey(context: DraftContext): String = if (context == DraftContext.New || context is DraftContext.Quote) {
        savedStateHandle.get<String>(STANDALONE_KEY) ?: UUID.randomUUID().toString().also {
            savedStateHandle[STANDALONE_KEY] = it
        }
    } else context.key

    private var editorSelection: Pair<String, TextRange>? = savedStateHandle.get<Bundle>(EDITOR_STATE_KEY)?.let { state ->
        state.getString("cursor_block")?.let { it to TextRange(state.getInt("cursor_start"), state.getInt("cursor_end")) }
    }
    internal val editorFocusId: String? get() = editorSelection?.first
    internal fun selectionFor(id: String) = editorSelection?.takeIf { it.first == id }?.second
    internal fun updateSelection(id: String, range: TextRange) {
        editorSelection = id to range
    }

    suspend fun restoreDraft(draft: Draft) {
        val held = if (draft.blocks.any { it is DraftBlock.LocalMedia }) withContext(Dispatchers.IO) {
            contentResolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri.toString() }
        } else emptySet()
        savedStateHandle[SAVED_DRAFT_KEY] = draft.key
        if (draft.isStandalone) savedStateHandle[STANDALONE_KEY] = draft.key
        _selectedEmojiUrls.value = emptyMap()
        val restored = draft.blocks.map { block ->
            when (block) {
                is DraftBlock.Text -> ComposeBlock.Text(block.content)
                is DraftBlock.LocalMedia -> ComposeBlock.Attachment(block.restoreMedia(hasAccess = block.uri in held))
                is DraftBlock.Attachment -> {
                    val blob = block.toBlob()
                    ComposeBlock.Attachment(
                        AttachmentState.Uploaded(
                            uri = Uri.parse(blob.url),
                            id = UUID.randomUUID().toString(),
                            displayName = blob.url.substringAfterLast('/').ifBlank { "attachment" },
                            originalBytes = blob.sizeBytes,
                            quality = AttachmentQuality.ORIGINAL,
                            blob = blob,
                        )
                    )
                }
            }
        }
        val editable = restored.withMediaTextFields()
        _blocks.value = editable
        // Saved cursor indices refer to the original text blocks, before adding gaps to older drafts.
        val textBlocks = restored.filterIsInstance<ComposeBlock.Text>()
        val cursor = draft.cursor?.takeIf { it.textBlock in textBlocks.indices }
        val active = cursor?.let { textBlocks[it.textBlock] } ?: textBlocks.firstOrNull()
            ?: editable.last() as ComposeBlock.Text
        val length = active.content.length
        updateSelection(active.id, TextRange(
            cursor?.start?.coerceIn(0, length) ?: length,
            cursor?.end?.coerceIn(0, length) ?: length,
        ))
        _isSensitive.value = draft.isSensitive
        _pollDraft.value = draft.poll?.let { saved ->
            PollDraft(
                enabled = true,
                options = saved.options.map { PollDraftOption(it.id, it.label) },
                multipleChoice = saved.multipleChoice,
                durationSeconds = saved.durationSeconds,
            )
        } ?: PollDraft()
        _savedDraftFingerprint.value = currentContentFingerprint(_blocks.value, _isSensitive.value, _pollDraft.value)
        _sendState.value = SendState.Composing
    }

    internal suspend fun saveCurrentDraft(): DraftSaveResult {
        val pk = pubkeyHex ?: return DraftSaveResult.FAILED
        if (keyManager.getPublicKeyHex() != pk) return DraftSaveResult.SESSION_CHANGED
        val session = composeSessionGate.activeSessionKey ?: return DraftSaveResult.SESSION_CHANGED
        val draft = buildCurrentDraft() ?: return DraftSaveResult.EMPTY
        val fingerprint = currentContentFingerprint(_blocks.value, _isSensitive.value)
        val write = draftStore.save(pk, draft).await()
        if (composeSessionGate.activeSessionKey != session || keyManager.getPublicKeyHex() != pk) {
            return DraftSaveResult.SESSION_CHANGED
        }
        write.exceptionOrNull()?.let { error ->
            return when (error) {
                is DraftMediaAccessException -> DraftSaveResult.MEDIA_ACCESS
                is DraftMediaLimitException -> DraftSaveResult.MEDIA_LIMIT
                else -> DraftSaveResult.FAILED
            }
        }
        savedStateHandle[SAVED_DRAFT_KEY] = draft.key
        _savedDraftFingerprint.value = fingerprint
        return if (fingerprint == currentContentFingerprint(_blocks.value, _isSensitive.value)) {
            DraftSaveResult.SAVED
        } else {
            DraftSaveResult.NEWER_EDITS
        }
    }

    internal suspend fun deleteSavedDraft(key: String, session: String): DraftDeleteResult {
        val owner = pubkeyHex ?: return DraftDeleteResult.FAILED
        fun isCurrent() = keyManager.getPublicKeyHex() == owner && composeSessionGate.activeSessionKey == session
        if (!isCurrent()) return DraftDeleteResult.SESSION_CHANGED
        val result = draftStore.delete(owner, key).await()
        return when {
            !isCurrent() -> DraftDeleteResult.SESSION_CHANGED
            result.isFailure -> DraftDeleteResult.FAILED
            else -> DraftDeleteResult.DELETED
        }
    }

    /** Manually trigger upload for a single idle attachment. */
    fun startUpload(id: String) {
        if (pubkeyHex == null || keyManager.getPublicKeyHex() != pubkeyHex || attachmentUploadJobs[id]?.isActive == true) return
        val block = _blocks.value.firstOrNull {
            it is ComposeBlock.Attachment && it.state.id == id
        } as? ComposeBlock.Attachment ?: return
        val idle = block.state as? AttachmentState.Idle ?: return
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                uploadAttachment(idle)
            } finally {
                if (attachmentUploadJobs[id] === job) {
                    attachmentUploadJobs.remove(id)
                }
            }
        }
        attachmentUploadJobs[id] = job
        job.start()
    }

    private fun defaultImageQuality(): AttachmentQuality {
        return AttachmentQuality.fromImageMaxDimension(blossomServersStore.imageMaxDim.value)
    }

    private fun defaultVideoQuality(): AttachmentQuality {
        return when (blossomServersStore.videoQuality.value) {
            VideoTranscoder.Quality.SMALL -> AttachmentQuality.SMALL
            VideoTranscoder.Quality.STANDARD -> AttachmentQuality.STANDARD
            VideoTranscoder.Quality.HIGH -> AttachmentQuality.HIGH
            VideoTranscoder.Quality.ORIGINAL -> AttachmentQuality.ORIGINAL
        }
    }

    fun addAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val newAttachments = uris.map { uri ->
            val mime = contentResolver.getType(uri) ?: ""
            val defaultQuality = if (mime.startsWith("video/"))
                defaultVideoQuality() else defaultImageQuality()
            ComposeBlock.Attachment(
                state = AttachmentState.Idle(
                    uri = uri,
                    id = UUID.randomUUID().toString(),
                    displayName = queryDisplayName(uri),
                    originalBytes = queryFileSize(uri),
                    quality = defaultQuality,
                )
            )
        }
        applyMediaEdit { insertEditorMedia(it, newAttachments, editorSelection) }
    }

    private fun applyMediaEdit(transform: (List<ComposeBlock>) -> ComposeMediaEdit) {
        lateinit var edit: ComposeMediaEdit
        _blocks.update { current ->
            edit = transform(current)
            edit.blocks
        }
        edit.cursor?.let { (id, range) ->
            updateSelection(id, range)
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        return try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                } else null
            } ?: uri.lastPathSegment ?: "attachment"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "attachment"
        }
    }

    private fun queryFileSize(uri: Uri): Long {
        return try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun removeAttachment(id: String) {
        val uploading = _blocks.value
            .filterIsInstance<ComposeBlock.Attachment>()
            .firstOrNull { it.state.id == id }
            ?.state as? AttachmentState.Uploading
        if (uploading != null) {
            attachmentUploadJobs.remove(id)?.cancel()
            updateAttachmentState(id) {
                AttachmentState.Idle(
                    uri = uploading.uri,
                    id = uploading.id,
                    displayName = uploading.displayName,
                    originalBytes = uploading.originalBytes,
                    quality = uploading.quality,
                )
            }
            return
        }
        applyMediaEdit { removeEditorMedia(it, id, editorSelection) }
    }

    fun retryAttachment(id: String) {
        _blocks.update { blocks ->
            blocks.map { block ->
                if (
                    block is ComposeBlock.Attachment &&
                    block.state.id == id &&
                    block.state is AttachmentState.Failed && !block.state.needsReselection
                ) {
                    val f = block.state
                    block.copy(
                        state = AttachmentState.Idle(
                            uri = f.uri,
                            id = f.id,
                            displayName = f.displayName,
                            originalBytes = f.originalBytes,
                            quality = f.quality,
                        )
                    )
                } else block
            }
        }
        startUpload(id)
    }

    fun updateAttachmentQuality(id: String, quality: AttachmentQuality) {
        _blocks.update { blocks ->
            blocks.map { block ->
                if (block is ComposeBlock.Attachment && block.state.id == id) {
                    val newState = when (val s = block.state) {
                        is AttachmentState.Idle -> s.copy(quality = quality)
                        is AttachmentState.Failed -> s.copy(quality = quality)
                        else -> s // Uploading and Uploaded are locked
                    }
                    block.copy(state = newState)
                } else block
            }
        }
    }

    private suspend fun uploadAttachment(idle: AttachmentState.Idle) {
        updateAttachmentState(idle.id) {
            AttachmentState.Uploading(idle.uri, idle.id, idle.displayName, idle.originalBytes, idle.quality,
                AttachmentUploadPhase.Preparing)
        }
        try {
            val sourceMime = withContext(Dispatchers.IO) {
                contentResolver.getType(idle.uri) ?: "application/octet-stream"
            }
            val isVideo = sourceMime.startsWith("video/")
            if (!isVideo) updateUploadProgress(idle.id, AttachmentUploadPhase.Uploading, null)
            val blob = if (isVideo) {
                uploadVideo(idle.id, idle.uri, idle.quality) { progress ->
                    updateUploadProgress(
                        id = idle.id,
                        phase = AttachmentUploadPhase.Transcoding,
                        progressPercent = progress,
                    )
                }
            } else {
                uploadImage(idle.uri, sourceMime, idle.quality)
            }
            updateAttachmentState(idle.id) {
                AttachmentState.Uploaded(
                    uri = idle.uri,
                    id = idle.id,
                    displayName = idle.displayName,
                    originalBytes = idle.originalBytes,
                    quality = idle.quality,
                    blob = blob,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            updateAttachmentState(idle.id) {
                AttachmentState.Failed(
                    uri = idle.uri,
                    id = idle.id,
                    displayName = idle.displayName,
                    originalBytes = idle.originalBytes,
                    quality = idle.quality,
                    message = ex.uploadFailureMessage(),
                )
            }
        }
    }

    private fun updateUploadProgress(
        id: String,
        phase: AttachmentUploadPhase,
        progressPercent: Int?,
    ) {
        _blocks.update { blocks ->
            blocks.map { block ->
                if (block is ComposeBlock.Attachment && block.state.id == id) {
                    val uploading = block.state as? AttachmentState.Uploading
                    if (uploading != null) {
                        block.copy(
                            state = uploading.copy(
                                phase = phase,
                                progressPercent = progressPercent?.coerceIn(0, 100),
                            )
                        )
                    } else block
                } else block
            }
        }
    }

    private fun updateAttachmentState(
        id: String,
        newState: () -> AttachmentState,
    ) {
        _blocks.update { blocks ->
            blocks.map { block ->
                if (block is ComposeBlock.Attachment && block.state.id == id) {
                    block.copy(state = newState())
                } else block
            }
        }
    }

    private suspend fun uploadImage(
        uri: Uri,
        sourceMime: String,
        quality: AttachmentQuality,
    ): BlossomBlob {
        val (maxDim, jpegQuality) = quality.imageSettings()
        val prepared = imageCompressor.prepareImage(uri, sourceMime, maxDim, jpegQuality)
        try {
            val blob = blossomClient.upload(
                file = prepared.file,
                mimeType = prepared.mimeType,
                target = blossomServersStore.requireUploadTarget(pubkeyHex),
            ).getOrThrow()
            return blob.copy(dimensions = blob.dimensions ?: prepared.dimensions)
        } finally {
            prepared.file.delete()
        }
    }

    private suspend fun uploadVideo(
        id: String,
        uri: Uri,
        quality: AttachmentQuality,
        onTranscodeProgress: (Int) -> Unit,
    ): BlossomBlob {
        val transcoded = videoTranscoder.transcode(
            uri = uri,
            quality = quality.videoQuality(),
            onProgress = onTranscodeProgress,
        )
        try {
            updateUploadProgress(
                id = id,
                phase = AttachmentUploadPhase.Uploading,
                progressPercent = null,
            )
            val blob = blossomClient.upload(
                file = transcoded.file,
                mimeType = transcoded.mimeType,
                target = blossomServersStore.requireUploadTarget(pubkeyHex),
            ).getOrThrow()
            return blob.copy(
                durationMs = transcoded.durationMs,
                dimensions = transcoded.width to transcoded.height,
            )
        } finally {
            transcoded.file.delete()
        }
    }

    private fun cancelAttachmentUploads() {
        attachmentUploadJobs.values.toList().forEach { it.cancel() }
        attachmentUploadJobs.clear()
    }

    /** Reset state for reuse — ViewModel is activity-scoped, survives recomposition. */
    private var incomingBlocks: List<ComposeBlock>? = null
    private val incomingBlock get() = incomingBlocks?.singleOrNull() as? ComposeBlock.Text
    internal var highlight by mutableStateOf<HighlightEdit?>(null)
        private set

    // Only the original Android share can be quoted here. Never replace edits, media or a saved draft.
    internal fun canHighlightShare(blocks: List<ComposeBlock>, poll: PollDraft): Boolean =
        incomingBlock != null && blocks.singleOrNull() == incomingBlock && !poll.enabled && savedDraftKey.value == null

    internal fun startSharedHighlight() {
        if (_sendState.value !is SendState.Composing || highlight != null) return
        if (!canHighlightShare(_blocks.value, _pollDraft.value)) return
        highlight = sharedHighlightEdit(requireNotNull(incomingBlock).content, _isSensitive.value)
    }

    internal fun returnToShare() {
        if (incomingBlock != null && _sendState.value is SendState.Composing) highlight = null
    }

    internal suspend fun prepareHighlight(id: String) {
        if (highlight?.eventId == id) return
        val source = memoryEventStore.getNostrEvent(id) ?: return
        val edit = withContext(Dispatchers.Default) { highlightEdit(source) }
        if (composeSessionGate.activeSessionKey == "highlight:$id") highlight = edit
    }

    internal fun requestHighlight() {
        if (_sendState.value !is SendState.Composing) return
        val state = highlight?.payloadState(System.currentTimeMillis() / 1000L) ?: return
        _sendState.value = SendState.Confirming(
            payloadState = state,
            payload = buildPublishPayload(state),
            notifyCandidates = emptyList(),
            notifyActive = emptySet(),
        )
    }

    internal fun reset(sharedText: String? = null, sharedMedia: SharedMedia? = null) {
        savedStateHandle.set<String?>(SAVED_DRAFT_KEY, null)
        savedStateHandle.remove<String>(STANDALONE_KEY)
        editorSelection = null
        cancelPendingSigning()
        cancelAttachmentUploads()
        replyToEventId = null
        replyToRow = null
        replyToModel = null
        quoteRow = null
        quoteModel = null
        quoteEventId = null
        articleCommentTarget = null
        _sendState.value = SendState.Composing
        _focusedBlockId.value = null
        _pendingMentionInsert.value = null
        _mentionPickerOpen.value = false
        _mentionQuery.value = ""
        _emojiPickerOpen.value = false
        _pendingEmojiInsert.value = null
        _selectedEmojiUrls.value = emptyMap()
        _isSensitive.value = false
        highlight = null
        val text = ComposeBlock.Text(sharedText.orEmpty())
        val initial = if (sharedMedia == null) listOf(text) else {
            val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(sharedMedia.mime)
            val attachment = AttachmentState.Idle(
                uri = sharedMedia.uri,
                id = UUID.randomUUID().toString(),
                displayName = extension?.let { "shared.$it" } ?: "attachment",
                originalBytes = sharedMedia.size,
                quality = if (sharedMedia.video) defaultVideoQuality() else defaultImageQuality(),
            )
            listOf(ComposeBlock.Attachment(attachment), text)
        }
        incomingBlocks = initial.takeIf { sharedText != null || sharedMedia != null }
        _blocks.value = initial
        _pollDraft.value = PollDraft()
        _savedDraftFingerprint.value = null
    }

    // ── Reply mode ──────────────────────────────────────────────────────────

    /** Parent note for reply mode, looked up from MES. */
    private var replyToEventId by mutableStateOf<String?>(null)

    var replyToRow by mutableStateOf<com.unsilence.app.data.memory.FeedRow?>(null)
        private set

    /** Authenticated target model used by the reply preview; never wrapper JSON. */
    var replyToModel by mutableStateOf<EventModel?>(null)
        private set

    private fun displayModelFor(eventId: String): EventModel? {
        val source = memoryEventStore.getOrParseEventModel(eventId) ?: return null
        return source.resolveDisplayModel(modelProvider = memoryEventStore::getOrParseEventModel)
    }

    fun loadReplyTo(eventId: String) {
        replyToEventId = eventId
        val rows = memoryEventStore.feedRowsByIds(setOf(eventId))
        replyToRow = rows.firstOrNull()
        replyToModel = displayModelFor(eventId)
    }

    // ── Article comment mode (NIP-22 kind-1111) ──────────────────────────────

    /** Target when composing a comment on a long-form article (null otherwise). */
    var articleCommentTarget by mutableStateOf<ArticleCommentTarget?>(null)
        private set

    fun loadArticleComment(target: ArticleCommentTarget) {
        articleCommentTarget = target
        // Preview the thing being commented on: the parent comment for a reply,
        // else the article itself. Reuses the reply-preview card (replyToRow).
        val previewId = target.parentId ?: target.articleId
        if (previewId != null) {
            replyToRow = memoryEventStore.feedRowsByIds(setOf(previewId)).firstOrNull()
            replyToModel = displayModelFor(previewId)
        }
    }

    // ── Quote mode ─────────────────────────────────────────────────────────

    /** Quoted note preview, looked up from MES. */
    var quoteRow by mutableStateOf<com.unsilence.app.data.memory.FeedRow?>(null)
        private set

    /** Authenticated target model used by the quote preview; never wrapper JSON. */
    var quoteModel by mutableStateOf<EventModel?>(null)
        private set

    /** Raw event ID for the nevent reference appended at publish time. */
    var quoteEventId by mutableStateOf<String?>(null)
        private set

    fun loadQuoteTo(eventId: String) {
        quoteEventId = eventId
        val rows = memoryEventStore.feedRowsByIds(setOf(eventId))
        quoteRow = rows.firstOrNull()
        quoteModel = displayModelFor(eventId)
    }

    private fun currentContext(): DraftContext {
        val article = articleCommentTarget
        return when {
            article != null -> DraftContext.ArticleComment(
                articleId = article.articleId,
                articleCoord = article.articleCoord,
                articlePubkey = article.articlePubkey,
                articleRelayHint = article.articleRelayHint,
                parentId = article.parentId,
                parentKind = article.parentKind,
                parentPubkey = article.parentPubkey,
                parentRelayHint = article.parentRelayHint,
            )
            replyToEventId != null -> DraftContext.Reply(
                parentId = replyToEventId!!,
                parentPubkey = replyToRow?.pubkey,
            )
            quoteEventId != null -> DraftContext.Quote(
                eventId = quoteEventId!!,
                quotedPubkey = quoteRow?.pubkey,
            )
            else -> DraftContext.New
        }
    }

    private fun buildCurrentDraft(): Draft? {
        val blocks = _blocks.value
        val poll = _pollDraft.value
        if (!hasAnyContent(blocks) && !poll.enabled) return null
        val context = currentContext()
        return Draft(
            key = draftKey(context),
            cursor = editorSelection?.let { (id, selection) ->
                val index = blocks.filterIsInstance<ComposeBlock.Text>()
                    .indexOfFirst { it.id == id }
                if (index < 0) null else DraftCursor(index, selection.start, selection.end)
            },
            blocks = blocks.map(ComposeBlock::toDraftBlock),
            isSensitive = _isSensitive.value,
            updatedAt = System.currentTimeMillis(),
            context = context,
            poll = poll.takeIf { it.enabled }?.let { active ->
                DraftPoll(
                    options = active.options.map { DraftPollOption(it.id, it.label) },
                    multipleChoice = active.multipleChoice,
                    durationSeconds = active.durationSeconds,
                )
            },
        )
    }

    internal fun hasAnyContent(blocks: List<ComposeBlock>): Boolean =
        blocks.any { block ->
            when (block) {
                is ComposeBlock.Text -> block.content.isNotBlank()
                is ComposeBlock.Attachment -> true
            }
        }

    private fun currentContentFingerprint(
        blocks: List<ComposeBlock>,
        isSensitive: Boolean,
        poll: PollDraft = _pollDraft.value,
    ): String {
        val blockFingerprint = blocks.joinToString(separator = "\u001E") { block ->
            when (block) {
                is ComposeBlock.Text -> "t:${block.content}"
                is ComposeBlock.Attachment -> when (val state = block.state) {
                    is AttachmentState.Uploaded -> {
                        val blob = state.blob
                        "u:${blob.url}:${blob.sha256}:${blob.sizeBytes}:${blob.mimeType}:${blob.dimensions}:${blob.blurhash}:${blob.thumbnailUrl}:${blob.durationMs}"
                    }
                    is AttachmentState.Idle -> "pending:${state.id}:${state.displayName}:${state.originalBytes}:${state.quality}"
                    is AttachmentState.Uploading -> "pending:${state.id}:${state.displayName}:${state.originalBytes}:${state.quality}"
                    is AttachmentState.Failed -> "failed:${state.id}:${state.displayName}:${state.originalBytes}:${state.quality}:${state.message}"
                }
            }
        }
        val pollFingerprint = if (poll.enabled) {
            poll.options.joinToString("\u001F") { "${it.id}:${it.label}" } +
                ":${poll.multipleChoice}:${poll.durationSeconds}"
        } else "none"
        return "${currentContext().key}|$isSensitive|$blockFingerprint|$pollFingerprint"
    }

    private fun deleteCurrentDraft() {
        val pk = pubkeyHex ?: return
        draftStore.delete(pk, draftKey(currentContext()))
    }

    private companion object {
        const val SAVED_DRAFT_KEY = "saved_draft_key"
        const val STANDALONE_KEY = "standalone_draft_key"
        const val ACTIVE_SESSION_KEY = "compose_active_session"
        const val EDITOR_STATE_KEY = "compose_editor_state"
        const val EDITOR_JSON_KEY = "editor_json"
    }

    // ── Confirm flow ────────────────────────────────────────────────────────

    fun requestPublish(isReply: Boolean) {
        if (_sendState.value !is SendState.Composing) return
        if (highlight != null || !canPublish.value) return

        val current = _blocks.value
        val payloadState = capturePublishPayloadState(
            blocks = current,
            isReply = isReply,
            createdAt = System.currentTimeMillis() / 1000L,
        ) ?: return
        val candidates = buildNotifyCandidates(payloadState)
        val active = candidates.mapTo(linkedSetOf()) { it.pubkey }
        val activePayloadState = payloadState.copy(activeNotifyPubkeys = active)

        _sendState.value = SendState.Confirming(
            payloadState = activePayloadState,
            payload = buildPublishPayload(activePayloadState),
            notifyCandidates = candidates,
            notifyActive = active,
        )
    }

    fun confirmPublish() {
        val state = _sendState.value as? SendState.Confirming ?: return
        publishPayload(state)
    }

    fun retryPublish() {
        val state = _sendState.value as? SendState.Failed ?: return
        publishPayload(state.confirmation, state.signedEvent)
    }

    fun toggleNotify(pubkey: String) {
        val state = _sendState.value as? SendState.Confirming ?: return
        val newActive = if (pubkey in state.notifyActive)
            state.notifyActive - pubkey
        else
            state.notifyActive + pubkey
        val updatedPayloadState = state.payloadState.copy(activeNotifyPubkeys = newActive)
        _sendState.value = state.copy(
            payloadState = updatedPayloadState,
            payload = buildPublishPayload(updatedPayloadState),
            notifyActive = newActive,
        )
    }

    private fun capturePublishPayloadState(
        blocks: List<ComposeBlock>,
        isReply: Boolean,
        createdAt: Long,
    ): PublishPayloadState? {
        val publishBlocks = blocks.map { block ->
            when (block) {
                is ComposeBlock.Text -> PublishBlock.Text(block.content)
                is ComposeBlock.Attachment -> {
                    val blob = (block.state as? AttachmentState.Uploaded)?.blob
                        ?: return null
                    PublishBlock.Media(
                        PublishMedia(
                            url = blob.url,
                            mimeType = blob.mimeType,
                            sha256 = blob.sha256,
                            sizeBytes = blob.sizeBytes,
                            width = blob.dimensions?.first,
                            height = blob.dimensions?.second,
                            blurhash = blob.blurhash,
                            thumbnailUrl = blob.thumbnailUrl,
                            durationMs = blob.durationMs,
                        )
                    )
                }
            }
        }

        val target = when {
            articleCommentTarget != null -> PublishTarget.ArticleComment(articleCommentTarget!!)
            isReply -> {
                val parent = replyToRow ?: return null
                val parentTags = memoryEventStore.getNostrEvent(parent.id)?.tags.orEmpty()
                buildReplyPublishTarget(
                    rootEventId = parent.rootId ?: parent.id,
                    parentEventId = parent.id,
                    parentPubkey = parent.pubkey,
                    parentKind = parent.kind,
                    parentRelayHint = parent.relayUrl.takeIf { it.isNotBlank() },
                    parentTags = parentTags,
                )
            }
            _pollDraft.value.enabled -> {
                val poll = _pollDraft.value
                PublishTarget.Poll(
                    PublishPoll(
                        options = poll.options.map { PublishPollOption(it.id, it.label) },
                        responseRelays = pollResponseRelays(),
                        multipleChoice = poll.multipleChoice,
                        durationSeconds = poll.durationSeconds,
                    )
                )
            }
            else -> {
                val quote = quoteEventId?.let { eventId ->
                    val author = quoteRow?.pubkey
                    val hint = quoteRelayHintRaw(eventId)
                    val normalizedHint = hint.takeIf { it.isNotBlank() }?.let {
                        runCatching {
                            com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer.normalize(it)
                        }.getOrNull()
                    }
                    val nevent = com.vitorpamplona.quartz.nip19Bech32.entities.NEvent
                        .create(eventId, author, null, normalizedHint)
                    PublishQuote(
                        eventId = eventId,
                        authorPubkey = author,
                        relayHint = hint,
                        inlineReference = "nostr:$nevent",
                    )
                }
                PublishTarget.Note(quote)
            }
        }

        val knownEmojis = buildList {
            addAll(pubkeyHex?.let(memoryEventStore::resolvedEmojisFor).orEmpty())
            // This is the same hydrated snapshot currently rendered by the picker.
            addAll(resolvedEmojis.value)
        }
        val customEmojis = composeEmojiUrls(
            knownEmojis = knownEmojis,
            selectedEmojis = _selectedEmojiUrls.value,
        )

        return PublishPayloadState(
            createdAt = createdAt,
            blocks = publishBlocks,
            target = target,
            mentionPubkeys = extractPublishMentionPubkeys(publishContent(publishBlocks)),
            activeNotifyPubkeys = emptySet(),
            customEmojis = customEmojis,
            isSensitive = _isSensitive.value,
        )
    }

    private fun buildNotifyCandidates(
        state: PublishPayloadState,
    ): List<NotifyCandidate> {
        val ownPubkey = pubkeyHex ?: ""
        val candidates = mutableListOf<NotifyCandidate>()
        val seen = mutableSetOf(ownPubkey)

        when (val target = state.target) {
            is PublishTarget.ArticleComment -> {
                // NIP-22 P/p tags are protocol-mandated and are not user toggles.
                seen += target.target.articlePubkey
                target.target.parentPubkey?.let(seen::add)
            }
            is PublishTarget.VideoComment -> {
                // NIP-22 P/p tags are protocol scope, not optional notifications.
                seen += target.target.rootPubkey
                target.target.parentPubkey?.let(seen::add)
            }
            is PublishTarget.Reply -> {
                if (target.parentPubkey !in seen) {
                    candidates += buildCandidate(target.parentPubkey, NotifySource.ReplyParent)
                    seen += target.parentPubkey
                }
            }
            is PublishTarget.Note -> target.quote?.authorPubkey?.let { quoted ->
                if (quoted !in seen) {
                    candidates += buildCandidate(quoted, NotifySource.QuoteAuthor)
                    seen += quoted
                }
            }
            is PublishTarget.Poll, is PublishTarget.Highlight -> Unit
        }

        state.mentionPubkeys.forEach { pk ->
            if (pk !in seen) {
                candidates += buildCandidate(pk, NotifySource.Mention)
                seen += pk
            }
        }
        return candidates
    }

    private fun buildCandidate(pubkey: String, source: NotifySource): NotifyCandidate {
        val user = memoryEventStore.getUserEntity(pubkey)
        return NotifyCandidate(
            pubkey = pubkey,
            source = source,
            displayName = user?.displayName?.takeIf { it.isNotBlank() }
                ?: user?.name?.takeIf { it.isNotBlank() },
            picture = user?.picture,
        )
    }

    fun cancelSend() {
        // Once Publishing starts, the signed event has already been inserted and
        // broadcast. The preceding Amber/signing round trip remains cancellable.
        if (_sendState.value is SendState.Publishing) return
        cancelPendingSigning()
        _sendState.value = SendState.Composing
    }

    private fun cancelPendingSigning() {
        signingAttemptGate.cancel()
        signingJob?.cancel()
        signingJob = null
    }

    /** Relay hint for the quoted event — where others can fetch it. Prefers the
     *  relay the quote was seen on, falls back to MES e-tag hints, else blank. */
    private fun quoteRelayHintRaw(qId: String): String =
        quoteRow?.relayUrl?.takeIf { it.isNotBlank() }
            ?: memoryEventStore.relayHintsForEvent(qId).firstOrNull()
            ?: ""

    // ── Publishing ──────────────────────────────────────────────────────────

    private fun pollResponseRelays(): List<String> {
        val ownPk = pubkeyHex.orEmpty()
        return memoryEventStore.writeRelaysFor(ownPk)
            .mapNotNull { normalizeRelayEndpoint(it) }
            .distinct()
            .take(6)
            .ifEmpty { com.unsilence.app.data.relay.GLOBAL_RELAY_URLS.take(6) }
    }

    private fun publishPayload(confirmation: SendState.Confirming, retryEvent: Event? = null) {
        val owner = pubkeyHex
        if (owner == null || keyManager.getPublicKeyHex() != owner) {
            _sendState.value = SendState.Failed("Sign in to publish this post.", confirmation, retryEvent)
            return
        }
        val attemptToken = signingAttemptGate.begin() ?: return
        _sendState.value = if (retryEvent == null) SendState.Signing
                           else SendState.Publishing(emptyMap(), confirmation)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val payload = confirmation.payload
                val signed = retryEvent ?: signingManager.sign(payload.toEventTemplate(), expectedPubkey = owner)
                // Back/Close may cancel while Amber is in front. A late result must
                // never publish a draft the user already returned to editing/discarded.
                if (!signingAttemptGate.isCurrent(attemptToken)) return@launch
                if (signed == null || signed.pubKey != owner || keyManager.getPublicKeyHex() != owner) {
                    _sendState.value = SendState.Failed("Signing failed - check your key or Amber connection", confirmation, retryEvent)
                    return@launch
                }
                _sendState.value = SendState.Publishing(emptyMap(), confirmation)

                publishAndTrack(signed, confirmation, attemptToken)
            } finally {
                signingAttemptGate.complete(attemptToken)
                if (signingJob === coroutineContext[Job]) signingJob = null
            }
        }
        signingJob = job
        job.start()
    }

    /** Only collected on Confirm. Re-read cached lists without taking a snapshot of all authors. */
    internal fun confirmationDestinations(tags: List<List<String>>): Flow<List<String>?> {
        val owner = pubkeyHex ?: return flowOf(emptyList())
        return combine(memoryEventStore.relayConfigSignalFlow, initGate.phase) { _, _ ->
            val settled = initGate.relaysReady
            publishDestinations(owner, tags, settled).takeIf { settled || it.isNotEmpty() }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    private fun publishDestinations(
        ownPk: String,
        signedTags: List<List<String>>,
        relayListSettled: Boolean,
    ): List<String> = resolveComposePublishRelays(
            configuredWriteRelays = memoryEventStore.writeRelaysFor(ownPk)
                .mapNotNull(::normalizeRelayEndpoint),
            relayListSettled = relayListSettled,
            fallbackRelays = GLOBAL_RELAY_URLS,
            signedAuthor = ownPk,
            signedTags = signedTags,
            cachedReadRelays = memoryEventStore::readRelaysFor,
            blocked = memoryEventStore.getBlockedRelayUrls(ownPk).toSet(),
        )

    /**
     * Shared publish-and-track: inserts the signed event locally first, then publishes
     * to own writes plus cached recipient inboxes, tracking every target for 6s.
     */
    private suspend fun publishAndTrack(
        signed: Event,
        confirmation: SendState.Confirming,
        attemptToken: Long,
    ) {
        val ownPk = signed.pubKey
        val eventId = signed.id
        val signedTags = signed.tags.map { it.toList() }
        if (!initGate.relaysReady) {
            withTimeoutOrNull(PUBLISH_RELAY_READINESS_TIMEOUT_MS) {
                initGate.awaitRelays()
            }
        }
        if (keyManager.getPublicKeyHex() != ownPk) return
        val relayListSettled = initGate.relaysReady
        val publishRelays = publishDestinations(ownPk, signedTags, relayListSettled)

        // Record the intended own-write and recipient-inbox target set before RelayPool reports actual dispatch.
        // The readiness bit distinguishes a configured empty list from a timed-out load.
        Log.w(
            TAG,
            "PUBLISH: event=$eventId settled=$relayListSettled " +
                "targets=$publishRelays (count=${publishRelays.size})",
        )
        if (publishRelays.isEmpty()) {
            _sendState.value = SendState.Failed(
                reason = "Your relay list is still loading. Try again in a moment.",
                signedEvent = signed,
                confirmation = confirmation,
            )
            return
        }

        // Enter Publishing state with all relays Pending
        val tracker = ComposePublishTracker(publishRelays)
        _sendState.value = SendState.Publishing(
            statuses = tracker.snapshot(),
            confirmation = confirmation,
        )

        // Register OK callback before sending
        relayPool.registerPublishCallback(eventId) { relayUrl, success, message ->
            val isTarget = tracker.acknowledge(relayUrl, success)
            Log.w(TAG, "PUBLISH ${if (success) "OK" else "FAIL"} $relayUrl" +
                (if (message.isNotBlank()) " — $message" else "") +
                (if (!isTarget) " (non-target relay)" else ""))
            if (isTarget) viewModelScope.launch {
                if (!signingAttemptGate.isCurrent(attemptToken)) return@launch
                _sendState.value = SendState.Publishing(
                    statuses = tracker.snapshot(),
                    confirmation = confirmation,
                )
            }
        }

        try {
            // The signature is authoritative local data. Insert before any network wait so
            // feed/thread flows update immediately; relay failure remains surfaced below.
            withContext(Dispatchers.IO) {
                if (keyManager.getPublicKeyHex() != ownPk) return@withContext
                if (memoryEventStore.getNostrEvent(eventId) == null) {
                    val payload = confirmation.payload
                    memoryEventStore.insert(NostrEvent(
                        id = eventId, pubkey = ownPk, kind = signed.kind, content = signed.content,
                        createdAt = signed.createdAt, tags = signedTags, sig = signed.sig,
                        relayUrl = "local", replyToId = payload.replyToId, rootId = payload.rootId,
                        hasContentWarning = payload.hasContentWarning, contentWarningReason = null,
                        firstSeenAt = System.currentTimeMillis(),
                        relaysSeen = ConcurrentHashMap.newKeySet<String>().apply { add("local") },
                    ))
                    if (signed.kind == 1068) relayPool.refreshOwnNotificationSubscription(ownPk)
                }
            }

            // Only the resolved own-write and bounded recipient-read targets receive
            // this signed event. Existing connectAndAwait readiness remains in force.
            withContext(Dispatchers.IO) {
                if (keyManager.getPublicKeyHex() == ownPk) relayPool.publish(toEventJson(signed), publishRelays)
            }

            // Wait up to 6s for all relays to respond
            val deadline = System.currentTimeMillis() + 6_000
            while (System.currentTimeMillis() < deadline) {
                if (!tracker.hasPending) break
                delay(200)
            }

            // Time out any remaining Pending relays
            if (keyManager.getPublicKeyHex() != ownPk) return
            tracker.expirePending()
            _sendState.value = SendState.Publishing(
                statuses = tracker.snapshot(),
                confirmation = confirmation,
            )

            val statuses = tracker.snapshot()
            val acceptedCount = statuses.values.count { it == RelayPublishStatus.Accepted }
            Log.w(TAG, "PUBLISH verdict: $acceptedCount/${publishRelays.size} accepted " +
                "(event=$eventId, statuses=${statuses.values.groupingBy { it }.eachCount()})")
            if (acceptedCount > 0) {
                if (signed.kind != 9802) deleteCurrentDraft()
                _blocks.value = listOf(ComposeBlock.Text(""))
                _selectedEmojiUrls.value = emptyMap()
                _pollDraft.value = PollDraft()
                _sendState.value = SendState.Sent
            } else {
                _sendState.value = SendState.Failed(
                    reason = if (RelayPublishStatus.TimedOut in statuses.values)
                        "Publication unconfirmed. You can retry the same post."
                    else "All target relays rejected this attempt.",
                    signedEvent = signed,
                    confirmation = confirmation,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (keyManager.getPublicKeyHex() == ownPk) {
                _sendState.value = SendState.Failed("Publication unconfirmed. You can retry the same post.", confirmation, signed)
            }
        } finally {
            relayPool.unregisterPublishCallback(eventId)
        }
    }

}
