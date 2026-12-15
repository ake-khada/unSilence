package com.unsilence.app.ui.profile

import androidx.lifecycle.ViewModel
import com.unsilence.app.ui.shared.PendingEdits
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.WOT_REGISTRY_LOOKUP_RELAYS
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.WotProviderDescriptor
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.WotCoverage
import com.unsilence.app.data.relay.WotProviderOptionState
import com.unsilence.app.data.relay.WotProviderPrefs
import com.unsilence.app.data.relay.WotProviderSource
import com.unsilence.app.data.relay.computeWotCoverage
import com.unsilence.app.data.relay.defaultWotProviderDescriptor
import com.unsilence.app.data.relay.deriveWotProviderOptions
import com.unsilence.app.data.relay.mergeWotProviderRegistryDraft
import com.unsilence.app.data.relay.normalizeRelayUrl
import com.unsilence.app.data.relay.normalizeWotProviderPubkeyInput
import com.unsilence.app.data.relay.parseEncryptedWotProviderTagsJson
import com.unsilence.app.data.relay.toEventJson
import com.unsilence.app.data.relay.refreshFollowScores
import com.unsilence.app.data.relay.WotSyncAttempt
import com.unsilence.app.data.relay.WotSyncIssue
import com.unsilence.app.data.repository.UserRepository
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class ScoreSyncStatus { Idle, Syncing, Incomplete }

data class SocialGraphUiState(
    val ownPubkey: String?,
    val ownNpub: String?,
    val prefs: WotProviderPrefs,
    val activeProvider: WotProviderDescriptor,
    val queryRelay: String,
    val activeProviderProfile: UserEntity?,
    val ownProvider: WotProviderDescriptor?,
    val encryptedOwnProviderAvailable: Boolean,
    val selectorOptions: List<WotProviderOptionState>,
    val ownStanding: WotLookup,
    val coverage: WotCoverage,
    val lastWotFetchAt: Long,
    val feedWotDisplayMode: FeedWotDisplayMode,
    val publishProviderListNeeded: Boolean,
    val publishingProviderList: Boolean,
    val checkingProvider: Boolean,
    val scoreSync: ScoreSyncStatus,
    val customExpanded: Boolean,
    val customPubkeyInput: String,
    val customRelayInput: String,
    val customError: String?,
    val statusMessage: String?,
) {
    val refreshing: Boolean get() = checkingProvider || scoreSync == ScoreSyncStatus.Syncing

    companion object {
        val EMPTY = SocialGraphUiState(
            ownPubkey = null,
            ownNpub = null,
            prefs = WotProviderPrefs(
                pubkey = defaultWotProviderDescriptor().providerPubkey,
                relay = defaultWotProviderDescriptor().relayHint,
                source = WotProviderSource.DEFAULT,
            ),
            activeProvider = defaultWotProviderDescriptor(),
            queryRelay = defaultWotProviderDescriptor().relayHint,
            activeProviderProfile = null,
            ownProvider = null,
            encryptedOwnProviderAvailable = false,
            selectorOptions = emptyList(),
            ownStanding = WotLookup.Pending,
            coverage = WotCoverage(0, 0),
            lastWotFetchAt = 0L,
            feedWotDisplayMode = FeedWotDisplayMode.NUMBERS,
            publishProviderListNeeded = false,
            publishingProviderList = false,
            checkingProvider = false,
            scoreSync = ScoreSyncStatus.Idle,
            customExpanded = false,
            customPubkeyInput = "",
            customRelayInput = "",
            customError = null,
            statusMessage = null,
        )
    }
}

private data class SocialGraphLocalState(
    val decryptedOwnProvider: WotProviderDescriptor? = null,
    val refreshing: Boolean = false,
    val publishingProviderList: Boolean = false,
    val customExpanded: Boolean = false,
    val customPubkeyInput: String = "",
    val customRelayInput: String = "",
    val customError: String? = null,
    val statusMessage: String? = null,
)

@HiltViewModel
class SocialGraphViewModel @Inject constructor(
    keyManager: KeyManager,
    private val memoryEventStore: MemoryEventStore,
    private val relayPreferencesStore: RelayPreferencesStore,
    private val relayPool: RelayPool,
    private val userRepository: UserRepository,
    private val signingManager: SigningManager,
) : ViewModel() {
    internal val pendingEdits = PendingEdits(viewModelScope)


    private val ownPubkey = keyManager.getPublicKeyHex()
    private val ownNpub = ownPubkey?.let { runCatching { it.hexToByteArray().toNpub() }.getOrNull() }
    private val localState = MutableStateFlow(SocialGraphLocalState())
    @Volatile private var refreshJob: Job? = null

    val uiState = combine(
        relayPreferencesStore.wotProviderPrefsFlow(),
        memoryEventStore.wotSignalFlow,
        memoryEventStore.profileSignalFlow,
        combine(
            relayPreferencesStore.lastWotFetchAtFlow(),
            relayPreferencesStore.feedWotDisplayModeFlow(),
        ) { lastFetchAt, feedWotDisplayMode -> lastFetchAt to feedWotDisplayMode },
        combine(localState, relayPreferencesStore.wotSync) { local, sync -> local to sync },
    ) { prefs, _, _, displayPrefs, (local, sync) ->
        buildUiState(prefs, displayPrefs.first, displayPrefs.second, local, sync)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        SocialGraphUiState.EMPTY,
    )

    init {
        viewModelScope.launch(Dispatchers.IO) {
            fetchOwnProviderRegistryIfNeeded()
        }
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                relayPreferencesStore.wotProviderPrefsFlow(),
                memoryEventStore.wotSignalFlow,
                localState,
            ) { prefs, _, local ->
                listOfNotNull(
                    prefs.pubkey,
                    memoryEventStore.activeWotProvider().providerPubkey,
                    memoryEventStore.ownWotProviderFromRegistry()?.providerPubkey,
                    local.decryptedOwnProvider?.providerPubkey,
                ).distinct()
            }
                .distinctUntilChanged()
                .collect { providers ->
                    userRepository.fetchMissingProfiles(providers)
            }
        }
    }

    private suspend fun fetchOwnProviderRegistryIfNeeded() {
        val own = ownPubkey ?: return
        if (memoryEventStore.ownWotProviderFromRegistry() != null) return
        if (!memoryEventStore.ownWotProviderEncryptedContent().isNullOrBlank()) return
        relayPool.fetchOwn10040(own)
    }

    fun refresh() {
        val provider = memoryEventStore.activeWotProvider()
        val attempt = relayPreferencesStore.wotSync.value
        if (attempt != null && !attempt.incomplete && attempt.matches(ownPubkey, provider)) return
        startRefresh(provider, replaceExisting = attempt?.incomplete == true)
    }

    fun selectDefault() {
        pendingEdits.launch(Dispatchers.IO) {
            switchProvider(WotProviderSource.DEFAULT, defaultWotProviderDescriptor())
        }
    }

    fun selectOwnGrapevine() {
        pendingEdits.launch(Dispatchers.IO) {
            val own = ownPubkey ?: return@launch setStatus("No account is loaded")
            var provider = memoryEventStore.ownWotProviderFromRegistry()
                ?: localState.value.decryptedOwnProvider

            if (provider == null && memoryEventStore.ownWotProviderEncryptedContent().isNullOrBlank()) {
                setBusy(true, "Checking your kind 10040 provider list")
                relayPool.fetchOwn10040(own)
                provider = waitForOwnProvider()
            }

            if (provider != null) {
                switchProvider(WotProviderSource.OWN_10040, provider)
                return@launch
            }

            val decrypted = decryptOwnProviderContent(own)
            if (decrypted != null) {
                switchProvider(WotProviderSource.OWN_10040, decrypted)
            } else {
                setBusy(false, "No provider list (kind 10040) found")
            }
        }
    }

    fun expandCustomProvider() {
        val current = uiState.value
        localState.value = localState.value.copy(
            customExpanded = true,
            customPubkeyInput = current.customPubkeyInput.ifBlank {
                if (current.prefs.source == WotProviderSource.CUSTOM) current.prefs.pubkey else ""
            },
            customRelayInput = current.customRelayInput.ifBlank {
                if (current.prefs.source == WotProviderSource.CUSTOM) current.prefs.relay else ""
            },
            customError = null,
            statusMessage = null,
        )
    }

    fun setCustomPubkeyInput(value: String) {
        localState.value = localState.value.copy(customPubkeyInput = value, customError = null)
    }

    fun setCustomRelayInput(value: String) {
        localState.value = localState.value.copy(customRelayInput = value, customError = null)
    }

    fun setFeedWotDisplayMode(mode: FeedWotDisplayMode) {
        pendingEdits.launch(Dispatchers.IO) {
            relayPreferencesStore.setFeedWotDisplayMode(mode)
        }
    }

    fun applyCustomProvider() {
        pendingEdits.launch(Dispatchers.IO) {
            val local = localState.value
            val providerPubkey = normalizeWotProviderPubkeyInput(local.customPubkeyInput)
            val relay = normalizeRelayUrl(local.customRelayInput)
            if (providerPubkey == null || relay == null) {
                localState.value = local.copy(
                    customError = when {
                        providerPubkey == null -> "Enter a valid npub or 64-hex provider key"
                        else -> "Enter a valid wss relay URL"
                    },
                )
                return@launch
            }
            switchProvider(
                WotProviderSource.CUSTOM,
                WotProviderDescriptor(providerPubkey, relay, updatedAt = 0L),
            )
            localState.value = localState.value.copy(customExpanded = false, customError = null)
        }
    }

    fun publishProviderList(confirmed: WotProviderDescriptor) {
        pendingEdits.launch(Dispatchers.IO) {
            val own = ownPubkey ?: return@launch setPublishing(false, "No account is loaded")
            fun stillSelected() = memoryEventStore.ownPubkey == own && memoryEventStore.activeWotProvider() == confirmed
            val changed = "Account or provider changed. Review before publishing."
            if (!stillSelected()) return@launch setPublishing(false, changed)
            try {
                setPublishing(true, "Checking your kind 10040 provider list")
                relayPool.fetchOwn10040(own)
                val existing = waitForLatestOwnProviderRegistryEvent()
                val draft = mergeWotProviderRegistryDraft(
                    existingTags = existing?.tags.orEmpty(),
                    existingContent = existing?.content.orEmpty(),
                    provider = confirmed,
                )
                val template = EventTemplate<Event>(
                    createdAt = System.currentTimeMillis() / 1000L,
                    kind = 10040,
                    tags = draft.tags.map { it.toTypedArray() }.toTypedArray(),
                    content = draft.content,
                )

                setPublishing(true, "Waiting for signature")
                if (!stillSelected()) return@launch setPublishing(false, changed)
                val signed = signingManager.sign(template, expectedPubkey = own)
                    ?: return@launch setPublishing(false, "Signing canceled")
                if (!stillSelected()) return@launch setPublishing(false, changed)
                val targetRelays = (
                    memoryEventStore.writeRelaysFor(own) + WOT_REGISTRY_LOOKUP_RELAYS
                ).distinct()
                relayPool.publish(toEventJson(signed), targetRelays)
                setPublishing(false, "Provider list published")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                setPublishing(false, "Provider list publish failed")
            }
        }
    }

    private fun buildUiState(
        prefs: WotProviderPrefs,
        lastFetchAt: Long,
        feedWotDisplayMode: FeedWotDisplayMode,
        local: SocialGraphLocalState,
        sync: WotSyncAttempt?,
    ): SocialGraphUiState {
        val activeProvider = memoryEventStore.activeWotProvider()
        val declaredProvider = memoryEventStore.ownWotProviderFromRegistry()
        val ownProvider = memoryEventStore.ownWotProviderFromRegistry() ?: local.decryptedOwnProvider
        val follows = ownPubkey?.let { memoryEventStore.getFollows(it) } ?: emptySet()
        val attempt = sync?.takeIf { it.matches(ownPubkey, memoryEventStore.activeWotProvider()) }
        val assertions = memoryEventStore.getWotAssertions()
        val registryEvent = memoryEventStore.latestOwnWotProviderRegistryEvent()
        return SocialGraphUiState(
            ownPubkey = ownPubkey,
            ownNpub = ownNpub,
            prefs = prefs,
            activeProvider = activeProvider,
            queryRelay = memoryEventStore.wotQueryRelay,
            activeProviderProfile = memoryEventStore.getUserEntity(activeProvider.providerPubkey),
            ownProvider = ownProvider,
            encryptedOwnProviderAvailable = !memoryEventStore.ownWotProviderEncryptedContent().isNullOrBlank(),
            selectorOptions = deriveWotProviderOptions(
                prefs = prefs,
                ownProvider = ownProvider,
                encryptedOwnProviderAvailable = !memoryEventStore.ownWotProviderEncryptedContent().isNullOrBlank(),
            ),
            ownStanding = ownPubkey?.let { memoryEventStore.displayWotFor(it) } ?: WotLookup.Pending,
            coverage = computeWotCoverage(follows, assertions),
            lastWotFetchAt = lastFetchAt,
            feedWotDisplayMode = feedWotDisplayMode,
            publishProviderListNeeded = ownPubkey != null && (
                registryEvent == null ||
                    declaredProvider == null ||
                    !sameProvider(declaredProvider, activeProvider)
                ),
            publishingProviderList = local.publishingProviderList,
            checkingProvider = local.refreshing,
            scoreSync = when {
                attempt == null -> ScoreSyncStatus.Idle
                attempt.incomplete -> ScoreSyncStatus.Incomplete
                else -> ScoreSyncStatus.Syncing
            },
            customExpanded = local.customExpanded,
            customPubkeyInput = local.customPubkeyInput,
            customRelayInput = local.customRelayInput,
            customError = local.customError,
            statusMessage = local.statusMessage ?: when (attempt?.issue) {
                WotSyncIssue.NoRelayOverTor -> "Couldn’t reach a scoring relay over Tor. Try again."
                WotSyncIssue.NoRelay -> "Couldn’t find a scoring relay. Try again."
                WotSyncIssue.Unconfirmed -> "The fallback relay returned no matching scores. Try again."
                else -> null
            },
        )
    }

    private suspend fun waitForOwnProvider(): WotProviderDescriptor? {
        repeat(20) {
            memoryEventStore.ownWotProviderFromRegistry()?.let { return it }
            if (!memoryEventStore.ownWotProviderEncryptedContent().isNullOrBlank()) return null
            delay(100)
        }
        return memoryEventStore.ownWotProviderFromRegistry()
    }

    private suspend fun waitForLatestOwnProviderRegistryEvent(): com.unsilence.app.data.memory.NostrEvent? {
        repeat(20) {
            memoryEventStore.latestOwnWotProviderRegistryEvent()?.let { return it }
            delay(100)
        }
        return memoryEventStore.latestOwnWotProviderRegistryEvent()
    }

    private suspend fun decryptOwnProviderContent(own: String): WotProviderDescriptor? {
        val content = memoryEventStore.ownWotProviderEncryptedContent()?.takeIf { it.isNotBlank() } ?: return null
        setBusy(true, "Decrypting your provider list")
        val plaintext = signingManager.decrypt(content, own)
        val provider = plaintext?.let {
            parseEncryptedWotProviderTagsJson(it, updatedAt = System.currentTimeMillis() / 1000L)
        }
        if (provider != null) {
            localState.value = localState.value.copy(decryptedOwnProvider = provider)
            return provider
        }
        setBusy(false, "Could not decrypt a 30382:rank provider row")
        return null
    }

    private suspend fun switchProvider(source: WotProviderSource, provider: WotProviderDescriptor) {
        relayPreferencesStore.setWotProvider(provider.providerPubkey, provider.relayHint, source)
        memoryEventStore.setActiveWotProvider(provider.providerPubkey, provider.relayHint, source)
        userRepository.fetchMissingProfiles(listOf(provider.providerPubkey))
        startRefresh(memoryEventStore.activeWotProvider(), replaceExisting = true)
    }

    private fun startRefresh(provider: WotProviderDescriptor, replaceExisting: Boolean) {
        val own = ownPubkey ?: return
        if (refreshJob?.isActive == true) {
            if (!replaceExisting) return
            refreshJob?.cancel()
        }
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            setBusy(false, null)
            val targets = memoryEventStore.getFollows(own).orEmpty() + own
            refreshFollowScores(own, provider, targets, relayPreferencesStore, memoryEventStore, relayPool, retry = true)
        }
    }

    private suspend fun setBusy(value: Boolean, message: String?) {
        withContext(Dispatchers.Main.immediate) {
            localState.value = localState.value.copy(refreshing = value, statusMessage = message)
        }
    }

    private suspend fun setStatus(message: String) {
        withContext(Dispatchers.Main.immediate) {
            localState.value = localState.value.copy(statusMessage = message)
        }
    }

    private suspend fun setPublishing(value: Boolean, message: String) {
        withContext(Dispatchers.Main.immediate) {
            localState.value = localState.value.copy(
                publishingProviderList = value,
                statusMessage = message,
            )
        }
    }

    private fun sameProvider(a: WotProviderDescriptor, b: WotProviderDescriptor): Boolean =
        a.providerPubkey.equals(b.providerPubkey, ignoreCase = true) &&
            a.relayHint == b.relayHint
}
