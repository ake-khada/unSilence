package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unsilence.app.data.DEFAULT_WOT_PROVIDER_PUBKEY
import com.unsilence.app.data.DEFAULT_WOT_RELAY
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.domain.model.GlobalFeedLens
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPreferencesStoreTest {

    @Test fun savedDefaultUpdatesWithoutReplacingAnExplicitChoice() = runTest {
        val data = newDataStore()
        val oldKey = "3".repeat(64)
        val owner = "4".repeat(64)
        val prefs = RelayPreferencesStore(data, backgroundScope)
        prefs.ensureWotPrefsOwner(owner)
        for (source in WotProviderSource.entries) {
            prefs.setWotProvider(oldKey, DEFAULT_WOT_RELAY, source)
            val expected = if (source == WotProviderSource.DEFAULT) DEFAULT_WOT_PROVIDER_PUBKEY else oldKey
            val reopened = RelayPreferencesStore(data, backgroundScope)
            assertEquals(WotProviderPrefs(expected, DEFAULT_WOT_RELAY, source), reopened.ensureWotPrefsOwner(owner))
            assertEquals(expected, reopened.wotProviderPrefsFlow().first().pubkey)
        }
    }

    @Test fun `theme seeds each installation once and survives account and process changes`() = runTest {
        for (initial in listOf(AppTheme.System, AppTheme.Dark)) {
            val data = newDataStore()
            val store = RelayPreferencesStore(data, backgroundScope) { initial }
            assertEquals(initial, store.readTheme())
            val reopened = RelayPreferencesStore(data, backgroundScope) { error("Initial choice ran twice") }
            assertEquals(initial, reopened.readTheme())
            for (choice in AppTheme.entries) {
                reopened.setTheme(choice)
                reopened.ensureWotPrefsOwner("a".repeat(64))
                reopened.ensureWotPrefsOwner("b".repeat(64))
                assertEquals(choice, store.readTheme())
            }
        }
        for (night in listOf(false, true)) {
            assertEquals(night, AppTheme.System.isDark(night))
            assertTrue(AppTheme.Dark.isDark(night))
            assertFalse(AppTheme.Light.isDark(night))
        }
    }

    @Test fun `text size survives store recreation and account changes and defaults for unknown values`() = runTest {
        val data = newDataStore()
        val store = RelayPreferencesStore(data, backgroundScope)
        assertEquals(AppTextSize.Default, store.readTextSize())
        for (size in AppTextSize.entries) {
            store.setTextSize(size)
            assertEquals(size, RelayPreferencesStore(data, backgroundScope).readTextSize())
        }
        store.ensureWotPrefsOwner("a".repeat(64))
        store.ensureWotPrefsOwner("b".repeat(64))
        assertEquals(AppTextSize.Larger, store.readTextSize())
        data.edit { it[stringPreferencesKey("text_size")] = "unknown" }
        assertEquals(AppTextSize.Default, store.readTextSize())
    }

    @Test
    fun `owner reset decision ignores missing and matching owners`() {
        val owner = "a".repeat(64)

        assertFalse(shouldResetWotPrefs(null, owner))
        assertFalse(shouldResetWotPrefs(owner, owner))
        assertFalse(shouldResetWotPrefs(owner.uppercase(), owner))
        assertTrue(shouldResetWotPrefs(owner, "b".repeat(64)))
    }

    @Test
    fun `missing owner stamps current account without discarding its legacy provider`() = runTest {
        val dataStore = newDataStore()
        val store = RelayPreferencesStore(dataStore, backgroundScope)
        val owner = "a".repeat(64)
        val customProvider = "c".repeat(64)

        store.setWotProvider(customProvider, "wss://custom.example", WotProviderSource.CUSTOM)
        store.ensureWotPrefsOwner(owner)

        assertEquals(
            WotProviderPrefs(customProvider, "wss://custom.example", WotProviderSource.CUSTOM),
            store.wotProviderPrefsSuspending(),
        )
        assertEquals(
            owner,
            dataStore.data.first()[stringPreferencesKey("wot_prefs_owner")],
        )
    }

    @Test
    fun `account switch defaults first-seen owner and restores returning owner`() = runTest {
        val dataStore = newDataStore()
        val store = RelayPreferencesStore(dataStore, backgroundScope)
        val accountA = "a".repeat(64)
        val accountB = "b".repeat(64)
        val providerA = "c".repeat(64)
        val providerB = "d".repeat(64)

        store.ensureWotPrefsOwner(accountA)
        store.setWotProvider(providerA, "wss://a.example", WotProviderSource.CUSTOM)
        store.setLastWotFetch(accountA, 123L, "a-targets")
        store.setGlobalFeedLens(GlobalFeedLens.RAW)
        store.setFeedWotDisplayMode(FeedWotDisplayMode.OFF)

        store.ensureWotPrefsOwner(accountB)

        assertEquals(
            WotProviderPrefs(
                DEFAULT_WOT_PROVIDER_PUBKEY,
                DEFAULT_WOT_RELAY,
                WotProviderSource.DEFAULT,
            ),
            store.wotProviderPrefsSuspending(),
        )
        assertEquals(0L, store.lastWotFetchAt())
        assertEquals("", store.lastWotTargetsHash())
        assertEquals(accountB, dataStore.data.first()[stringPreferencesKey("wot_prefs_owner")])
        assertEquals(GlobalFeedLens.RAW, store.globalFeedLensFlow().first())
        assertEquals(FeedWotDisplayMode.OFF, store.feedWotDisplayModeFlow().first())

        store.setWotProvider(providerB, "wss://b.example", WotProviderSource.OWN_10040)
        store.setLastWotFetch(accountB, 456L, "b-targets")
        store.ensureWotPrefsOwner(accountB)
        assertEquals(
            WotProviderPrefs(providerB, "wss://b.example", WotProviderSource.OWN_10040),
            store.wotProviderPrefsSuspending(),
        )
        assertEquals(456L, store.lastWotFetchAt())

        store.ensureWotPrefsOwner(accountA)

        assertEquals(
            WotProviderPrefs(providerA, "wss://a.example", WotProviderSource.CUSTOM),
            store.wotProviderPrefsSuspending(),
        )
        assertEquals(0L, store.lastWotFetchAt())
        assertEquals("", store.lastWotTargetsHash())
        assertEquals(accountA, dataStore.data.first()[stringPreferencesKey("wot_prefs_owner")])
    }

    @Test
    fun `returning account restores its threshold and a new account starts off`() = runTest {
        val store = RelayPreferencesStore(newDataStore(), backgroundScope)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        store.ensureWotPrefsOwner(a)
        store.setMinimumWotScore(a, 67)
        assertEquals(WotScoreFilter(true, 67), store.wotScoreFilter.value)

        store.ensureWotPrefsOwner(b)
        assertEquals(WotScoreFilter(false, 1), store.wotScoreFilter.value)
        store.setMinimumWotScore(b, 12)
        store.ensureWotPrefsOwner(a)
        assertEquals(WotScoreFilter(true, 67), store.wotScoreFilter.value)
    }

    @Test
    fun `upgrade preserves stamped threshold and remembers disabled minimum on return`() = runTest {
        val data = newDataStore()
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        data.edit {
            it[stringPreferencesKey("wot_prefs_owner")] = a
            it[booleanPreferencesKey("wot_filter_enabled")] = true
            it[intPreferencesKey("wot_filter_minimum")] = 91
        }
        val store = RelayPreferencesStore(data, backgroundScope)
        assertNull(store.wotScoreFilter.value)
        store.ensureWotPrefsOwner(a.uppercase())
        assertEquals(WotScoreFilter(true, 91), store.wotScoreFilter.value)
        store.setMinimumWotScore(a, 0)
        store.clearActiveWotFilter()
        assertNull(store.wotScoreFilter.value)
        store.setMinimumWotScore(a, 22)
        store.ensureWotPrefsOwner(b)
        store.setMinimumWotScore(a, 37)
        assertEquals(WotScoreFilter(), store.wotScoreFilter.value)
        store.setMinimumWotScore(b, 74)

        val reopened = RelayPreferencesStore(data, backgroundScope)
        assertNull(reopened.wotScoreFilter.value)
        reopened.ensureWotPrefsOwner(a)
        assertEquals(WotScoreFilter(false, 91), reopened.wotScoreFilter.value)
        reopened.ensureWotPrefsOwner(b)
        assertEquals(WotScoreFilter(true, 74), reopened.wotScoreFilter.value)
    }

    @Test
    fun `unattributed legacy threshold does not attach to first login`() = runTest {
        val data = newDataStore()
        data.edit {
            it[booleanPreferencesKey("wot_filter_enabled")] = true
            it[intPreferencesKey("wot_filter_minimum")] = 99
        }
        val store = RelayPreferencesStore(data, backgroundScope)
        store.ensureWotPrefsOwner("a".repeat(64))
        assertEquals(WotScoreFilter(), store.wotScoreFilter.value)
    }

    @Test
    fun `delayed fetch cannot change the next account's successful refresh`() = runTest {
        val store = RelayPreferencesStore(newDataStore(), backgroundScope)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        store.ensureWotPrefsOwner(a)
        val previousFetch = launch {
            started.complete(Unit)
            response.await()
            assertFalse(store.setLastWotFetch(a, 300L, "a-targets"))
        }
        started.await()
        store.clearActiveWotFilter()
        assertFalse(store.setLastWotFetch(a, 100L, "signed-out"))
        store.ensureWotPrefsOwner(b)
        assertEquals(0L, store.lastWotFetchAt())
        assertTrue(store.setLastWotFetch(b, 200L, "b-targets"))
        response.complete(Unit)
        previousFetch.join()
        assertEquals(200L, store.lastWotFetchAt())
        assertEquals("b-targets", store.lastWotTargetsHash())
    }

    @Test
    fun `a waiting bootstrap takes over a cancelled manual refresh`() = runTest {
        val store = RelayPreferencesStore(newDataStore(), backgroundScope)
        val owner = "a".repeat(64)
        val provider = wotProviderDescriptorFromPrefs(store.ensureWotPrefsOwner(owner))
        val started = CompletableDeferred<Unit>()
        val manual = launch {
            store.syncWotScores(owner, provider, { true }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        val bootstrap = async {
            store.syncWotScores(owner, provider, { true }) { "completed-targets" }
        }
        testScheduler.runCurrent()
        assertFalse(bootstrap.isCompleted)
        manual.cancelAndJoin()
        assertTrue(bootstrap.await())
        assertNull(store.wotSync.value)
        assertEquals("completed-targets", store.lastWotTargetsHash())
    }

    @Test
    fun `a superseded provider cannot stamp or clear its replacement and logout clears retry`() = runTest {
        val store = RelayPreferencesStore(newDataStore(), backgroundScope)
        val owner = "a".repeat(64)
        val old = wotProviderDescriptorFromPrefs(store.ensureWotPrefsOwner(owner))
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<String>()
        val first = async {
            store.syncWotScores(owner, old, { true }) {
                started.complete(Unit)
                response.await()
            }
        }
        started.await()
        store.setWotProvider("b".repeat(64), "wss://new.example", WotProviderSource.CUSTOM)
        val provider = wotProviderDescriptorFromPrefs(store.wotProviderPrefsSuspending())
        assertFalse(store.syncWotScores(owner, provider, { true }) { null })
        response.complete("superseded")
        assertFalse(first.await())
        val pendingRetry = requireNotNull(store.wotSync.value)
        assertTrue(pendingRetry.matches(owner, provider) && pendingRetry.incomplete)
        assertEquals(0L, store.lastWotFetchAt())
        store.clearActiveWotFilter()
        assertNull(store.wotSync.value)
    }

    @Test
    fun `a failed refresh releases its waiters without sending a second request`() = runTest {
        val store = RelayPreferencesStore(newDataStore(), backgroundScope)
        val owner = "a".repeat(64)
        val provider = wotProviderDescriptorFromPrefs(store.ensureWotPrefsOwner(owner))
        val started = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        val first = async {
            store.syncWotScores(owner, provider, { true }) {
                started.complete(Unit)
                fail.await()
                throw java.io.IOException("Interrupted response")
            }
        }
        started.await()
        val second = async {
            store.syncWotScores(owner, provider, { true }) { throw AssertionError("Unexpected second fetch") }
        }
        testScheduler.runCurrent()
        fail.complete(Unit)
        assertFalse(first.await())
        assertFalse(second.await())
        assertTrue(requireNotNull(store.wotSync.value).incomplete)
    }

    private fun kotlinx.coroutines.test.TestScope.newDataStore() =
        PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = {
                Files.createTempDirectory("relay-prefs-test")
                    .resolve("relay.preferences_pb")
                    .toFile()
            },
        )
}
