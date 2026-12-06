package com.unsilence.app.data.wallet

import com.unsilence.app.data.network.transport.withTransportPolicies
import com.unsilence.app.data.storage.FakeSecretRecordStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val KEY_PUBKEY = "wallet_pubkey"
private const val KEY_RELAY = "wallet_relay"
private const val KEY_SECRET = "wallet_secret"
private const val KEY_OWNER = "owner_pubkey"

@OptIn(ExperimentalCoroutinesApi::class)
class NwcManagerOwnerFenceTest {
    private val ownerA = "a".repeat(64)
    private val ownerB = "b".repeat(64)

    private fun manager(store: FakeSecretRecordStore) = OkHttpClient().let { NwcManager(store, it, it.withTransportPolicies().balance) }

    private fun seedCredentials(store: FakeSecretRecordStore) {
        store.write(mapOf(KEY_PUBKEY to "c".repeat(64), KEY_RELAY to "wss://relay.getalby.com/v1",
            KEY_SECRET to "d".repeat(64)))
    }

    @Test
    fun `owner change clears credentials and restamps`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        nwc.resetIfOwnerChanged(ownerA)

        nwc.resetIfOwnerChanged(ownerB)

        assertFalse(nwc.isConfigured)
        assertNull(nwc.connection())
        assertEquals(ownerB, prefs.values[KEY_OWNER])
    }

    @Test
    fun `same owner rebootstrap keeps credentials`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)

        nwc.resetIfOwnerChanged(ownerA)
        nwc.resetIfOwnerChanged(ownerA)

        assertTrue(nwc.isConfigured)
        assertNotNull(nwc.connection())
    }

    @Test
    fun `missing stamp adopts existing credentials without clearing`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)

        nwc.resetIfOwnerChanged(ownerA)

        assertTrue(nwc.isConfigured)
        assertEquals(ownerA, prefs.values[KEY_OWNER])
    }

    @Test
    fun `clear wipes stamp too`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)

        nwc.resetIfOwnerChanged(ownerA)
        nwc.clear()

        assertNull(prefs.values[KEY_OWNER])
        assertFalse(nwc.isConfigured)
    }

    @Test
    fun `owner comparison is case-insensitive`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)

        nwc.resetIfOwnerChanged(ownerA)
        nwc.resetIfOwnerChanged(ownerA.uppercase())

        assertTrue(nwc.isConfigured)
    }

    @Test
    fun `saved wallet is available to the first observer without refresh`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        nwc.resetIfOwnerChanged(ownerA)

        assertEquals(NwcWalletState(true, "relay.getalby.com"), nwc.walletState.value)
    }

    @Test
    fun `existing action and settings observers both see connect and disconnect without navigation`() = runTest {
        val nwc = manager(FakeSecretRecordStore()).apply { resetIfOwnerChanged(ownerA) }
        val actions = mutableListOf<NwcWalletState>()
        val settings = mutableListOf<NwcWalletState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            nwc.walletState.collect { actions.add(it) }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            nwc.walletState.collect { settings.add(it) }
        }

        // This is the same parsed-persistence path used by save(uri) in settings.
        nwc.persistConnection(NwcConnection("c".repeat(64), "wss://wallet.example/v1", "d".repeat(64)))
        assertTrue(nwc.isConfigured)
        nwc.clear()

        val expected = listOf(
            NwcWalletState(false, null),
            NwcWalletState(true, "wallet.example"),
            NwcWalletState(false, null),
        )
        assertEquals(expected, actions)
        assertEquals(expected, settings)
        assertNull(nwc.connection())
    }

    @Test
    fun `connecting before first observer publishes current saved state`() {
        val nwc = manager(FakeSecretRecordStore()).apply { resetIfOwnerChanged(ownerA) }

        nwc.persistConnection(NwcConnection("c".repeat(64), "wss://wallet.example/v1", "d".repeat(64)))

        assertEquals(NwcWalletState(true, "wallet.example"), nwc.walletState.value)
    }

    @Test
    fun `wallet replacement updates label without a disconnected intermediate state`() = runTest {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        nwc.resetIfOwnerChanged(ownerA)
        val states = mutableListOf<NwcWalletState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            nwc.walletState.collect { states.add(it) }
        }

        nwc.persistConnection(NwcConnection("e".repeat(64), "wss://replacement.example/v1", "f".repeat(64)))

        assertEquals(listOf(
            NwcWalletState(true, "relay.getalby.com"),
            NwcWalletState(true, "replacement.example"),
        ), states)
        assertEquals("e".repeat(64), nwc.connection()?.walletPubkey)
    }

    @Test
    fun `owner change immediately invalidates observed wallet configuration`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        val state = nwc.walletState
        nwc.resetIfOwnerChanged(ownerA)
        assertTrue(state.value.isConfigured)

        nwc.resetIfOwnerChanged(ownerB)

        assertEquals(NwcWalletState(false, null), state.value)
        assertEquals(ownerB, prefs.values[KEY_OWNER])
    }

    @Test
    fun `same owner and background socket retirement keep observed configuration`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        val state = nwc.walletState

        nwc.resetIfOwnerChanged(ownerA)
        nwc.resetIfOwnerChanged(ownerA.uppercase())
        nwc.suspendForBackground()

        assertEquals(NwcWalletState(true, "relay.getalby.com"), state.value)
        assertNotNull(nwc.connection())
    }

    @Test
    fun `invalid connection attempt preserves observed and saved configuration`() {
        val prefs = FakeSecretRecordStore()
        seedCredentials(prefs)
        val nwc = manager(prefs)
        val state = nwc.walletState
        nwc.resetIfOwnerChanged(ownerA)
        val originalConnection = nwc.connection()

        assertFalse(nwc.save(""))

        assertEquals(NwcWalletState(true, "relay.getalby.com"), state.value)
        assertEquals(originalConnection, nwc.connection())
    }
}
