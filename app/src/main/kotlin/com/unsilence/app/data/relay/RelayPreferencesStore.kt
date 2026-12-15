package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.booleanPreferencesKey
import com.unsilence.app.data.network.transport.NetworkRoute
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import android.util.Log
import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.data.memory.DEFAULT_HASHTAG_CAP
import com.unsilence.app.data.memory.WotProviderDescriptor
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.domain.model.AutomaticMediaPreferences
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.domain.model.AutomaticMediaMode
import com.unsilence.app.domain.model.GlobalFeedLens
import com.unsilence.app.domain.model.parseGlobalFeedLens
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

private val Context.relayPrefs: DataStore<Preferences> by preferencesDataStore(name = "relay_prefs")

private val KEY_INDEXER_URLS = stringSetPreferencesKey("indexer_urls")
private const val PINNED_PREFIX = "pinned_"
private const val LAST_SEEN_PREFIX = "notif_last_seen_"
private val KEY_LAST_MONITOR_FETCH = longPreferencesKey("last_monitor_fetch_at")
private val KEY_IMAGE_LOADING_MODE = stringPreferencesKey("image_loading_mode")
private val KEY_LINK_PREVIEW_MODE = stringPreferencesKey("link_preview_mode")
private val KEY_VIDEO_AUTOPLAY_MODE = stringPreferencesKey("video_autoplay_mode")
private val KEY_SENSITIVE_CONTENT_MODE = stringPreferencesKey("sensitive_content_mode")
private val KEY_WOT_PROVIDER_PUBKEY = stringPreferencesKey("wot_provider_pubkey")
private val KEY_WOT_PROVIDER_RELAY = stringPreferencesKey("wot_provider_relay")
private val KEY_WOT_PROVIDER_SOURCE = stringPreferencesKey("wot_provider_source")
private val KEY_WOT_PREFS_OWNER = stringPreferencesKey("wot_prefs_owner")
private val KEY_LAST_WOT_FETCH = longPreferencesKey("last_wot_fetch_at")
private val KEY_LAST_WOT_TARGETS_HASH = stringPreferencesKey("last_wot_targets_hash")
private val KEY_FEED_WOT_DISPLAY_MODE = stringPreferencesKey("feed_wot_display_mode")
private val KEY_GLOBAL_FEED_LENS = stringPreferencesKey("global_feed_lens")
private val KEY_WOT_FILTER_ENABLED = booleanPreferencesKey("wot_filter_enabled")
private val KEY_WOT_FILTER_MINIMUM = intPreferencesKey("wot_filter_minimum")
private val KEY_NETWORK_ROUTE = stringPreferencesKey("network_route")
private val KEY_THEME = stringPreferencesKey("interface_theme")
private val KEY_TEXT_SIZE = stringPreferencesKey("text_size")
private val KEY_HASHTAG_CAP = intPreferencesKey("hashtag_cap")
private const val HASHTAG_CAP_OFF = 0
private const val ACCOUNT_WOT_PREFS_PREFIX = "account_wot_prefs_"

enum class WotProviderSource {
    DEFAULT,
    OWN_10040,
    CUSTOM,
}

data class WotProviderPrefs(
    val pubkey: String,
    val relay: String,
    val source: WotProviderSource,
)

internal fun shouldResetWotPrefs(storedOwner: String?, currentPubkey: String): Boolean =
    storedOwner != null && !storedOwner.trim().equals(currentPubkey.trim(), ignoreCase = true)

@Singleton
class RelayPreferencesStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope,
    private val initialTheme: () -> AppTheme = { AppTheme.System },
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        dataStore = context.relayPrefs,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        initialTheme = {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (info.firstInstallTime == info.lastUpdateTime) AppTheme.System else AppTheme.Dark
        },
    )

    private val editMutex = Mutex()

    internal suspend fun readNetworkRoute(): NetworkRoute = when (dataStore.data.first().asMap()[KEY_NETWORK_ROUTE]) {
        null, NetworkRoute.Direct.name -> NetworkRoute.Direct
        NetworkRoute.Tor.name -> NetworkRoute.Tor
        else -> throw java.io.IOException("Unrecognized connection route")
    }

    internal suspend fun saveNetworkRoute(route: NetworkRoute) {
        dataStore.edit { it[KEY_NETWORK_ROUTE] = route.name }
    }

    suspend fun readTheme(): AppTheme {
        val stored = dataStore.data.first()[KEY_THEME]
        if (stored != null) return AppTheme.entries.firstOrNull { it.name == stored } ?: AppTheme.System
        // Persist the initial choice once so a later package update cannot change it.
        val initialized = dataStore.edit { prefs ->
            if (prefs[KEY_THEME] == null) prefs[KEY_THEME] = initialTheme().name
        }
        return AppTheme.entries.firstOrNull { it.name == initialized[KEY_THEME] } ?: AppTheme.System
    }

    suspend fun setTheme(theme: AppTheme) {
        dataStore.edit { it[KEY_THEME] = theme.name }
    }

    suspend fun readTextSize(): AppTextSize = AppTextSize.fromStored(dataStore.data.first()[KEY_TEXT_SIZE])

    suspend fun setTextSize(size: AppTextSize) = editMutex.withLock {
        dataStore.edit { it[KEY_TEXT_SIZE] = size.name }
        Unit
    }

    // ─── Indexer URLs ───────────────────────────────────────────────────────

    private val _indexerUrls: StateFlow<List<String>> =
        dataStore.data
            .map { prefs -> prefs[KEY_INDEXER_URLS]?.toList()?.sorted() ?: emptyList() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Non-blocking snapshot of cached indexer URLs. May return empty before DataStore loads. */
    fun indexerRelayUrlsSnapshot(): List<String> = _indexerUrls.value

    /** Suspending read — waits for DataStore to load from disk. Use in bootstrap. */
    suspend fun indexerRelayUrlsSuspending(): List<String> =
        dataStore.data.first()[KEY_INDEXER_URLS]?.toList()?.sorted() ?: emptyList()

    /** Reactive Flow of indexer URLs. */
    fun indexerRelayUrlsFlow(): Flow<List<String>> = _indexerUrls

    suspend fun setIndexerUrls(urls: List<String>) = editMutex.withLock {
        dataStore.edit { prefs ->
            prefs[KEY_INDEXER_URLS] = urls.toSet()
        }
    }

    suspend fun addIndexerUrl(url: String) = editMutex.withLock {
        dataStore.edit { prefs ->
            val current = prefs[KEY_INDEXER_URLS] ?: emptySet()
            prefs[KEY_INDEXER_URLS] = current + url
        }
    }

    suspend fun removeIndexerUrl(url: String) = editMutex.withLock {
        dataStore.edit { prefs ->
            val current = prefs[KEY_INDEXER_URLS] ?: emptySet()
            prefs[KEY_INDEXER_URLS] = current - url
        }
    }

    // ─── Relay Monitor Staleness ───────────────────────────────────────────

    /** Returns 0L if never fetched. */
    suspend fun lastMonitorFetchAt(): Long =
        dataStore.data.first()[KEY_LAST_MONITOR_FETCH] ?: 0L

    suspend fun setLastMonitorFetchAt(timestamp: Long) {
        dataStore.edit { prefs -> prefs[KEY_LAST_MONITOR_FETCH] = timestamp }
    }

    private val currentSync = MutableStateFlow<WotSyncAttempt?>(null)
    internal val wotSync = currentSync.asStateFlow()

    // ─── NIP-85 WoT Provider ───────────────────────────────────────────────

    fun wotProviderPrefsFlow(): Flow<WotProviderPrefs> =
        dataStore.data
            .map { prefs -> prefs.toWotProviderPrefs() }
            .distinctUntilChanged()

    suspend fun wotProviderPrefsSuspending(): WotProviderPrefs =
        dataStore.data.first().toWotProviderPrefs()

    /**
     * Selects the owner's provider and score threshold together. The Global lens,
     * score display mode and relay selections remain device preferences.
     */
    suspend fun ensureWotPrefsOwner(currentPubkey: String): WotProviderPrefs = editMutex.withLock {
        val normalizedCurrent = requireNotNull(normalizeHexPubkey(currentPubkey)) {
            "WoT preferences owner must be a 64-character hex pubkey"
        }
        activeScoreFilter.value = null
        val selected = dataStore.edit { prefs ->
            val storedOwner = prefs[KEY_WOT_PREFS_OWNER]
            val previousOwner = normalizeHexPubkey(storedOwner)
            if (previousOwner != normalizedCurrent) {
                currentSync.value = null
                if (previousOwner != null) {
                    prefs[accountFilterEnabledKey(previousOwner)] = prefs[KEY_WOT_FILTER_ENABLED] ?: false
                    prefs[accountFilterMinimumKey(previousOwner)] = prefs[KEY_WOT_FILTER_MINIMUM] ?: 1
                }
                prefs[KEY_WOT_FILTER_ENABLED] = prefs[accountFilterEnabledKey(normalizedCurrent)] ?: false
                prefs[KEY_WOT_FILTER_MINIMUM] = prefs[accountFilterMinimumKey(normalizedCurrent)] ?: 1
            }
            if (shouldResetWotPrefs(storedOwner, normalizedCurrent)) {
                // Preserve the outgoing account's declaration so a later relogin restores it.
                normalizeHexPubkey(storedOwner)?.let { owner ->
                    prefs.writeAccountWotProviderPrefs(owner, prefs.toWotProviderPrefs())
                }

                // A first-seen identity always starts on NosFabrica. Returning identities get
                // their own declaration, never the account that happened to use the device last.
                val provider = prefs.accountWotProviderPrefs(normalizedCurrent)
                    ?: defaultWotProviderPrefs()
                prefs.writeActiveWotProviderPrefs(provider)
                prefs.remove(KEY_LAST_WOT_FETCH)
                prefs.remove(KEY_LAST_WOT_TARGETS_HASH)
            }

            prefs[KEY_WOT_PREFS_OWNER] = normalizedCurrent
            prefs.writeAccountWotProviderPrefs(normalizedCurrent, prefs.toWotProviderPrefs())
        }
        activeScoreFilter.value = selected.toScoreFilter()
        selected.toWotProviderPrefs()
    }

    suspend fun setWotProvider(pubkey: String, relay: String, source: WotProviderSource) =
        editMutex.withLock {
            val normalizedPubkey = normalizeHexPubkey(pubkey) ?: DEFAULT_WOT_PROVIDER_PUBKEY
            val normalizedRelay = normalizeRelayUrl(relay) ?: DEFAULT_WOT_RELAY
            val provider = WotProviderPrefs(normalizedPubkey, normalizedRelay, source)
            dataStore.edit { prefs ->
                if (prefs.toWotProviderPrefs() != provider) {
                    currentSync.value = null
                    prefs.remove(KEY_LAST_WOT_FETCH)
                    prefs.remove(KEY_LAST_WOT_TARGETS_HASH)
                }
                prefs.writeActiveWotProviderPrefs(provider)
                normalizeHexPubkey(prefs[KEY_WOT_PREFS_OWNER])?.let { owner ->
                    prefs.writeAccountWotProviderPrefs(owner, provider)
                }
            }
        }

    suspend fun lastWotFetchAt(): Long =
        dataStore.data.first()[KEY_LAST_WOT_FETCH] ?: 0L

    fun lastWotFetchAtFlow(): Flow<Long> =
        dataStore.data
            .map { prefs -> prefs[KEY_LAST_WOT_FETCH] ?: 0L }
            .distinctUntilChanged()

    suspend fun lastWotTargetsHash(): String =
        dataStore.data.first()[KEY_LAST_WOT_TARGETS_HASH].orEmpty()

    /** Share a full refresh and its stamp. Network work stays in the initiating coroutine. */
    internal suspend fun syncWotScores(
        owner: String,
        provider: WotProviderDescriptor,
        isCurrentProvider: () -> Boolean,
        fetchTargetsHash: suspend (reportIssue: (WotSyncIssue) -> Unit) -> String?,
    ): Boolean {
        val attempt = WotSyncAttempt(owner, provider)
        while (true) {
            val running = editMutex.withLock {
                val prefs = dataStore.data.first()
                if (activeScoreFilter.value == null || prefs[KEY_WOT_PREFS_OWNER] != owner || !isCurrentProvider()) return false
                val current = currentSync.value
                if (current != null && !current.incomplete && current.matches(owner, provider)) {
                    current
                } else {
                    currentSync.value = attempt
                    null
                }
            } ?: break
            // A screen can close while bootstrap is waiting on its manual refresh.
            // If that caller was cancelled, bootstrap can take over.
            running.result.await()?.let { return it }
        }

        var result: Boolean? = null
        var issue = WotSyncIssue.Incomplete
        try {
            val hash = fetchTargetsHash { issue = it }
            result = hash != null && setLastWotFetch(owner, System.currentTimeMillis(), hash) {
                currentSync.value === attempt && isCurrentProvider()
            }
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("RelayPrefs", "WoT score sync failed", e)
            result = false
            return false
        } finally {
            val next = if (result == false) WotSyncAttempt(owner, provider, issue) else null
            currentSync.compareAndSet(attempt, next)
            attempt.result.complete(result)
        }
    }

    /** Only the account that started a successful fetch may advance its freshness gate. */
    internal suspend fun setLastWotFetch(
        expectedOwner: String,
        timestamp: Long,
        targetsHash: String,
        isCurrent: () -> Boolean = { true },
    ): Boolean = editMutex.withLock {
        val owner = normalizeHexPubkey(expectedOwner) ?: return@withLock false
        if (activeScoreFilter.value == null || !isCurrent()) return@withLock false
        val updated = dataStore.edit { prefs ->
            if (prefs[KEY_WOT_PREFS_OWNER] != owner) return@edit
            prefs[KEY_LAST_WOT_FETCH] = timestamp
            prefs[KEY_LAST_WOT_TARGETS_HASH] = targetsHash
        }
        updated[KEY_WOT_PREFS_OWNER] == owner
    }

    fun feedWotDisplayModeFlow(): Flow<FeedWotDisplayMode> =
        dataStore.data
            .map { prefs ->
                prefs[KEY_FEED_WOT_DISPLAY_MODE]
                    ?.let { runCatching { FeedWotDisplayMode.valueOf(it) }.getOrNull() }
                    ?: FeedWotDisplayMode.NUMBERS
            }
            .distinctUntilChanged()

    suspend fun setFeedWotDisplayMode(mode: FeedWotDisplayMode) {
        dataStore.edit { prefs -> prefs[KEY_FEED_WOT_DISPLAY_MODE] = mode.name }
    }

    fun globalFeedLensFlow(): Flow<GlobalFeedLens> =
        dataStore.data
            .map { prefs -> parseGlobalFeedLens(prefs[KEY_GLOBAL_FEED_LENS]) }
            .distinctUntilChanged()

    suspend fun setGlobalFeedLens(lens: GlobalFeedLens) {
        dataStore.edit { prefs -> prefs[KEY_GLOBAL_FEED_LENS] = lens.name }
    }

    // ─── Pinned Relays ──────────────────────────────────────────────────────

    /**
     * Pinned relays are stored as individual string keys:
     *   pinned_{pubkey}_{url} = "label|addedAt"
     *
     * This avoids JSON serialization while keeping per-relay atomicity.
     */
    /** One-time retirement of the old local pinned-relay store — the feed carousel now sources
     *  the user's kind-10012 favorites directly (single source of truth, see FeedViewModel).
     *  We deliberately do NOT auto-publish a kind-10012 from old pins: silently signing a list
     *  event on app upgrade is wrong. Old pins not already favorited simply vanish. Idempotent. */
    suspend fun retirePinnedStore() {
        dataStore.edit { prefs ->
            val pinned = prefs.asMap().keys.filter { it.name.startsWith(PINNED_PREFIX) }
            if (pinned.isNotEmpty()) {
                Log.w("RelayPrefs", "Pinned store retired — ${pinned.size} entries dropped (carousel now reads kind-10012 favorites)")
                pinned.forEach { prefs.remove(it) }
            }
        }
    }

    // ─── Notification Last-Seen ────────────────────────────────────────────

    fun getLastSeenTimestamp(pubkey: String): Flow<Long> =
        dataStore.data
            .map { prefs -> prefs[longPreferencesKey("$LAST_SEEN_PREFIX$pubkey")] ?: 0L }
            .distinctUntilChanged()

    suspend fun setLastSeenTimestamp(pubkey: String, timestamp: Long) {
        dataStore.edit { prefs ->
            prefs[longPreferencesKey("$LAST_SEEN_PREFIX$pubkey")] = timestamp
        }
    }

    // ─── Sensitive Content Mode ────────────────────────────────────────────

    // A device-wide safety preference needs one always-current owner, not a
    // stopped per-screen cache that could replay SHOW after the user chose HIDE.
    // Fail closed only until DataStore supplies the persisted preference.
    val sensitiveContentMode: StateFlow<SensitiveContentMode> = sensitiveContentModeFlow()
        .stateIn(scope, SharingStarted.Eagerly, SensitiveContentMode.HIDE)

    fun sensitiveContentModeFlow(): Flow<SensitiveContentMode> =
        dataStore.data
            .map { prefs ->
                val raw = prefs[KEY_SENSITIVE_CONTENT_MODE]
                SensitiveContentMode.entries.firstOrNull { it.name == raw }
                    ?: SensitiveContentMode.BLUR
            }
            .distinctUntilChanged()

    // Null until bootstrap selects this session's owner. Signed-out screens cannot edit it.
    private val activeScoreFilter = MutableStateFlow<WotScoreFilter?>(null)
    val wotScoreFilter = activeScoreFilter.asStateFlow()

    suspend fun clearActiveWotFilter() = editMutex.withLock {
        currentSync.value = null
        activeScoreFilter.value = null
    }

    suspend fun setMinimumWotScore(expectedOwner: String, value: Int) = editMutex.withLock {
        require(value in 0..100)
        val owner = normalizeHexPubkey(expectedOwner) ?: return@withLock
        if (activeScoreFilter.value == null) return@withLock
        val updated = dataStore.edit { prefs ->
            if (prefs[KEY_WOT_PREFS_OWNER] != owner) return@edit
            prefs[KEY_WOT_FILTER_ENABLED] = value > 0
            if (value > 0) prefs[KEY_WOT_FILTER_MINIMUM] = value
        }
        if (updated[KEY_WOT_PREFS_OWNER] == owner) activeScoreFilter.value = updated.toScoreFilter()
    }

    private fun Preferences.toScoreFilter() =
        WotScoreFilter(this[KEY_WOT_FILTER_ENABLED] ?: false, (this[KEY_WOT_FILTER_MINIMUM] ?: 1).coerceIn(1, 100))

    suspend fun setSensitiveContentMode(mode: SensitiveContentMode) {
        dataStore.edit { prefs -> prefs[KEY_SENSITIVE_CONTENT_MODE] = mode.name }
    }

    // Null means disk has not loaded: automatic requests must wait, not briefly
    // use Always before discovering a persisted Never choice. Missing/unknown
    // stored values still default to Always once the snapshot is available.
    val automaticMediaPreferences: StateFlow<AutomaticMediaPreferences?> = dataStore.data
        .map { prefs ->
            AutomaticMediaPreferences(
                video = AutomaticMediaMode.fromStoredName(prefs[KEY_VIDEO_AUTOPLAY_MODE]),
                images = AutomaticMediaMode.fromStoredName(prefs[KEY_IMAGE_LOADING_MODE]),
                previews = AutomaticMediaMode.fromStoredName(prefs[KEY_LINK_PREVIEW_MODE]),
            )
        }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setVideoAutoplayMode(mode: AutomaticMediaMode) {
        dataStore.edit { prefs -> prefs[KEY_VIDEO_AUTOPLAY_MODE] = mode.name }
    }

    suspend fun setImageLoadingMode(mode: AutomaticMediaMode) {
        dataStore.edit { prefs -> prefs[KEY_IMAGE_LOADING_MODE] = mode.name }
    }

    suspend fun setLinkPreviewMode(mode: AutomaticMediaMode) {
        dataStore.edit { prefs -> prefs[KEY_LINK_PREVIEW_MODE] = mode.name }
    }

    fun hashtagCapFlow(): Flow<Int?> =
        dataStore.data
            .map { prefs ->
                when (val raw = prefs[KEY_HASHTAG_CAP]) {
                    null -> DEFAULT_HASHTAG_CAP
                    HASHTAG_CAP_OFF -> null
                    else -> raw.coerceAtLeast(1)
                }
            }
            .distinctUntilChanged()

    suspend fun setHashtagCap(cap: Int?) {
        dataStore.edit { prefs -> prefs[KEY_HASHTAG_CAP] = cap ?: HASHTAG_CAP_OFF }
    }

    private fun Preferences.toWotProviderPrefs(): WotProviderPrefs {
        val source = prefsWotSource(this[KEY_WOT_PROVIDER_SOURCE])
        // A saved default follows the built-in service. Explicit selections keep their own key and hint.
        if (source == WotProviderSource.DEFAULT) return defaultWotProviderPrefs()
        return WotProviderPrefs(
            pubkey = normalizeHexPubkey(this[KEY_WOT_PROVIDER_PUBKEY]) ?: DEFAULT_WOT_PROVIDER_PUBKEY,
            relay = normalizeRelayUrl(this[KEY_WOT_PROVIDER_RELAY] ?: DEFAULT_WOT_RELAY) ?: DEFAULT_WOT_RELAY,
            source = source,
        )
    }

    private fun defaultWotProviderPrefs(): WotProviderPrefs =
        WotProviderPrefs(
            pubkey = DEFAULT_WOT_PROVIDER_PUBKEY,
            relay = DEFAULT_WOT_RELAY,
            source = WotProviderSource.DEFAULT,
        )

    private fun MutablePreferences.writeActiveWotProviderPrefs(provider: WotProviderPrefs) {
        this[KEY_WOT_PROVIDER_PUBKEY] = provider.pubkey
        this[KEY_WOT_PROVIDER_RELAY] = provider.relay
        this[KEY_WOT_PROVIDER_SOURCE] = provider.source.name
    }

    private fun MutablePreferences.writeAccountWotProviderPrefs(
        owner: String,
        provider: WotProviderPrefs,
    ) {
        this[accountWotProviderPubkeyKey(owner)] = provider.pubkey
        this[accountWotProviderRelayKey(owner)] = provider.relay
        this[accountWotProviderSourceKey(owner)] = provider.source.name
    }

    private fun Preferences.accountWotProviderPrefs(owner: String): WotProviderPrefs? {
        val pubkey = normalizeHexPubkey(this[accountWotProviderPubkeyKey(owner)]) ?: return null
        val relay = normalizeRelayUrl(this[accountWotProviderRelayKey(owner)] ?: return null) ?: return null
        val source = WotProviderSource.entries.firstOrNull {
            it.name == this[accountWotProviderSourceKey(owner)]
        } ?: return null
        return WotProviderPrefs(pubkey = pubkey, relay = relay, source = source)
    }

    private fun prefsWotSource(raw: String?): WotProviderSource =
        WotProviderSource.entries.firstOrNull { it.name == raw } ?: WotProviderSource.DEFAULT

    private fun normalizeHexPubkey(pubkey: String?): String? {
        val normalized = pubkey?.trim()?.lowercase() ?: return null
        if (normalized.length != 64) return null
        return normalized.takeIf { value -> value.all { it in '0'..'9' || it in 'a'..'f' } }
    }
}

private fun accountWotProviderPubkeyKey(owner: String) =
    stringPreferencesKey("$ACCOUNT_WOT_PREFS_PREFIX${owner}_pubkey")

private fun accountWotProviderRelayKey(owner: String) =
    stringPreferencesKey("$ACCOUNT_WOT_PREFS_PREFIX${owner}_relay")

private fun accountWotProviderSourceKey(owner: String) =
    stringPreferencesKey("$ACCOUNT_WOT_PREFS_PREFIX${owner}_source")

private fun accountFilterEnabledKey(owner: String) =
    booleanPreferencesKey("$ACCOUNT_WOT_PREFS_PREFIX${owner}_filter_enabled")

private fun accountFilterMinimumKey(owner: String) =
    intPreferencesKey("$ACCOUNT_WOT_PREFS_PREFIX${owner}_filter_minimum")
