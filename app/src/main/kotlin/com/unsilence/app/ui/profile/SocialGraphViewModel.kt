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
import com.unsilence.app.data.relay.wotTargetsHash
import com.unsilence.app.data.repository.UserRepository
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicInteger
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

data class SocialGraphUiState(
    val ownPubkey: String?,
    val ownNpub: String?,
    val prefs: WotProviderPrefs,
    val activeProvider: WotProviderDescriptor,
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
    val refreshing: Boolean,
    val customExpanded: Boolean,
    val customPubkeyInput: String,
    val customRelayInput: String,
    val customError: String?,
    val statusMessage: String?,
) {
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
            refreshing = false,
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
    private val refreshGeneration = AtomicInteger(0)
    @Volatile private var refreshJob: Job? = null

    val uiState = combine(
        relayPreferencesStore.wotProviderPrefsFlow(),
        memoryEventStore.wotSignalFlow,
        memoryEventStore.profileSignalFlow,
        combine(
            relayPreferencesStore.lastWotFetchAtFlow(),
            relayPreferencesStore.feedWotDisplayModeFlow(),
        ) { lastFetchAt, feedWotDisplayMode -> lastFetchAt to feedWotDisplayMode },
        localState,
    ) { prefs, _, _, displayPrefs, local ->
        buildUiState(prefs, displayPrefs.first, displayPrefs.second, local)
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
        startRefresh(memoryEventStore.activeWotProvider(), replaceExisting = false)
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

    fun publishProviderList() {
        pendingEdits.launch(Dispatchers.IO) {
            val own = ownPubkey ?: return@launch setPublishing(false, "No account is loaded")
            val activeProvider = memoryEventStore.effectiveWotProvider()
            try {
                setPublishing(true, "Checking your kind 10040 provider list")
                relayPool.fetchOwn10040(own)
                val existing = waitForLatestOwnProviderRegistryEvent()
                val draft = mergeWotProviderRegistryDraft(
                    existingTags = existing?.tags.orEmpty(),
                    existingContent = existing?.content.orEmpty(),
                    provider = activeProvider,
                )
                val template = EventTemplate<Event>(
                    createdAt = System.currentTimeMillis() / 1000L,
                    kind = 10040,
                    tags = draft.tags.map { it.toTypedArray() }.toTypedArray(),
                    content = draft.content,
                )

                setPublishing(true, "Waiting for signature")
                val signed = signingManager.sign(template)
                    ?: return@launch setPublishing(false, "Signing canceled")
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
    ): SocialGraphUiState {
        val activeProvider = memoryEventStore.effectiveWotProvider()
        val declaredProvider = memoryEventStore.ownWotProviderFromRegistry()
        val ownProvider = memoryEventStore.ownWotProviderFromRegistry() ?: local.decryptedOwnProvider
        val follows = ownPubkey?.let { memoryEventStore.getFollows(it) } ?: emptySet()
        val assertions = memoryEventStore.getWotAssertions()
        val registryEvent = memoryEventStore.latestOwnWotProviderRegistryEvent()
        return SocialGraphUiState(
            ownPubkey = ownPubkey,
            ownNpub = ownNpub,
            prefs = prefs,
            activeProvider = activeProvider,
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
            refreshing = local.refreshing,
            customExpanded = local.customExpanded,
            customPubkeyInput = local.customPubkeyInput,
            customRelayInput = local.customRelayInput,
            customError = local.customError,
            statusMessage = local.statusMessage,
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
        memoryEventStore.setActiveWotProvider(provider.providerPubkey, provider.relayHint,
            allowDiscovery = source != WotProviderSource.CUSTOM)
        userRepository.fetchMissingProfiles(listOf(provider.providerPubkey))
        startRefresh(memoryEventStore.activeWotProvider(), replaceExisting = true)
    }

    private fun startRefresh(provider: WotProviderDescriptor, replaceExisting: Boolean) {
        val existing = refreshJob
        if (existing?.isActive == true) {
            if (!replaceExisting) {
                viewModelScope.launch {
                    setStatus("Refresh already running")
                }
                return
            }
            existing.cancel()
        }
        val generation = refreshGeneration.incrementAndGet()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            runRefresh(provider, generation)
        }
    }

    private suspend fun runRefresh(provider: WotProviderDescriptor, generation: Int) {
        setBusy(true, null, generation)
        try {
            val own = ownPubkey ?: return setStatus("No account is loaded", generation)
            if (!isCurrentProvider(provider)) {
                return
            }
            val targets = buildWotTargets(own)
            val ok = relayPool.fetchWotAssertions(
                providerPubkey = provider.providerPubkey,
                relayHint = provider.relayHint,
                subjects = targets,
                prioritySubjects = listOf(own),
            )
            if (!isCurrentProvider(provider) || !isCurrentRefresh(generation)) {
                return
            }
            if (ok) {
                val recorded = relayPreferencesStore.setLastWotFetch(
                    own, System.currentTimeMillis(),
                    wotTargetsHash(provider.providerPubkey, targets, memoryEventStore.wotQueryRelay),
                )
                if (recorded) setStatus("Synced from ${memoryEventStore.wotQueryRelay}", generation)
            } else if (hasUsefulWotData(own)) {
                setStatus("Partial sync", generation)
            } else {
                setStatus("Sync did not complete", generation)
            }
        } finally {
            setBusy(false, localState.value.statusMessage, generation)
        }
    }

    private fun isCurrentRefresh(generation: Int): Boolean =
        refreshGeneration.get() == generation

    private fun isCurrentProvider(provider: WotProviderDescriptor): Boolean =
        memoryEventStore.ownPubkey == ownPubkey && sameProvider(memoryEventStore.activeWotProvider(), provider)

    private fun buildWotTargets(own: String): Set<String> =
        (memoryEventStore.getFollows(own) ?: emptySet()) + own

    private fun hasUsefulWotData(own: String): Boolean {
        val follows = memoryEventStore.getFollows(own) ?: emptySet()
        val coverage = computeWotCoverage(follows, memoryEventStore.getWotAssertions())
        return memoryEventStore.wotFor(own) is WotLookup.Scored || coverage.scored > 0
    }

    private suspend fun setBusy(value: Boolean, message: String?, generation: Int? = null) {
        withContext(Dispatchers.Main.immediate) {
            if (generation == null || isCurrentRefresh(generation)) {
                localState.value = localState.value.copy(refreshing = value, statusMessage = message)
            }
        }
    }

    private suspend fun setStatus(message: String, generation: Int? = null) {
        withContext(Dispatchers.Main.immediate) {
            if (generation == null || isCurrentRefresh(generation)) {
                localState.value = localState.value.copy(statusMessage = message)
            }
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
