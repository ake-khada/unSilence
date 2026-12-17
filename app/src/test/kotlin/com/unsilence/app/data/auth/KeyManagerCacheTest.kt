package com.unsilence.app.data.auth

import com.unsilence.app.data.storage.FakeSecretRecordStore
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test


class KeyManagerCacheTest {
    private val stores = mutableMapOf<KeyManager, FakeSecretRecordStore>()

    private fun createKeyManager(commitSucceeds: Boolean = true): KeyManager {
        val store = FakeSecretRecordStore(writable = commitSucceeds)
        return KeyManager(store).also { stores[it] = store }
    }

    @Test
    fun `getPublicKeyHex reuses public state across repeated reads`() {
        val km = createKeyManager()
        assertTrue(km.savePrivateKey("ab".repeat(32)))
        val pubkey = km.getPublicKeyHex()
        assertNotNull(pubkey)
        val reads = stores.getValue(km).reads
        assertEquals(pubkey, km.getPublicKeyHex())
        assertTrue(km.hasKey())
        assertEquals(reads, stores.getValue(km).reads)
    }

    @Test
    fun `getPublicKeyHex returns null when no key stored`() {
        assertNull(createKeyManager().getPublicKeyHex())
    }

    @Test
    fun `savePrivateKey replaces the cached public key`() {
        val km = createKeyManager()
        km.saveAmberLogin("bb".repeat(32))
        km.savePrivateKey("aa".repeat(32))
        assertTrue(km.getPublicKeyHex() != null && km.getPublicKeyHex() != "bb".repeat(32))
    }

    @Test
    fun `importKey reports success after preferences commit`() {
        val km = createKeyManager()
        val key = "a".repeat(64)

        assertTrue(km.importKey(key))
        assertEquals(key, km.getPrivateKeyHex())
    }

    @Test
    fun `importKey reports failure when preferences commit fails`() {
        val km = createKeyManager(commitSucceeds = false)

        assertFalse(km.importKey("a".repeat(64)))
    }

    @Test
    fun `failed import cannot bootstrap a session`() {
        val km = createKeyManager(commitSucceeds = false)
        assertFalse(km.importKey("23".repeat(32)))
        assertFalse(km.hasKey())
        assertNull(km.getPrivateKeyHex())
    }

    @Test
    fun `failed identity creation cannot complete onboarding`() {
        val km = createKeyManager(commitSucceeds = false)
        assertNull(km.generateNewKey())
        assertFalse(km.hasKey())
        assertFalse(km.isGraphOnboardingPending())
    }

    @Test
    fun `invalid import leaves the stored key unchanged`() {
        val km = createKeyManager()
        val key = "a".repeat(64)
        km.savePrivateKey(key)

        assertFalse(km.importKey("not a private key"))
        assertEquals(key, km.getPrivateKeyHex())
    }

    @Test
    fun `clear invalidates cache`() {
        val km = createKeyManager()
        km.saveAmberLogin("bb".repeat(32))
        assertTrue(km.clear())
        assertNull(km.getPublicKeyHex())
    }

    @Test
    fun `savePrivateKey clears stale Amber markers`() {
        val km = createKeyManager()
        // Seed a prior Amber session (SIGNER_TYPE=AMBER + a stored pubkey).
        km.saveAmberLogin("b".repeat(64))
        assertTrue("precondition: seeded Amber state", km.isAmberMode)

        km.savePrivateKey("a".repeat(64))

        assertFalse("SIGNER_TYPE marker cleared → no longer Amber mode", km.isAmberMode)
        assertEquals("new private key stored", "a".repeat(64), km.getPrivateKeyHex())
        assertNull(
            "stale Amber pubkey must be removed (else internal mode could surface it)",
            stores.getValue(km).values["pub_hex"],
        )
    }

    @Test
    fun `saveAmberLogin clears stale private key`() {
        val km = createKeyManager()
        // Seed a prior internal-key session.
        km.savePrivateKey("a".repeat(64))
        assertNotNull("precondition: seeded private key", km.getPrivateKeyHex())

        val amberPubHex = "c".repeat(64)
        km.saveAmberLogin(amberPubHex)

        assertNull("stale private key must be removed", km.getPrivateKeyHex())
        assertTrue("must be in Amber mode", km.isAmberMode)
        assertEquals("Amber pubkey returned directly (no derivation)", amberPubHex, km.getPublicKeyHex())
    }

    @Test
    fun `Amber accepts raw hex and npub and stores a lowercase public key`() {
        val km = createKeyManager()
        val hex = "a5".repeat(32)
        val npub = NPub.create(hex)
        for (input in listOf(hex.uppercase(), npub, npub.uppercase())) {
            assertTrue(km.saveAmberLogin(input))
            assertEquals(hex, km.getPublicKeyHex())
        }
    }

    @Test
    fun `invalid Amber replies leave credentials and onboarding markers intact`() {
        val km = createKeyManager()
        km.savePrivateKey("12".repeat(32))
        km.completeGraphOnboarding(hasFollows = false)
        val before = stores.getValue(km).values
        val npub = NPub.create("ab".repeat(32))
        val brokenChecksum = npub.dropLast(1) + if (npub.last() == 'q') 'p' else 'q'
        for (input in listOf("", "01", "g".repeat(64), "０".repeat(64), "npub1invalid",
            brokenChecksum, npub + ".", npub.replaceFirst("npub", "NPub"), NPub.create("ab"))) {
            assertFalse(km.saveAmberLogin(input))
            assertEquals(before, stores.getValue(km).values)
        }
    }

    @Test
    fun `failed Amber commit leaves onboarding signed out`() {
        val km = createKeyManager(commitSucceeds = false)
        assertFalse(km.signInWithAmber("12".repeat(32), AmberSigner.Standard))
        assertFalse(km.hasKey())
        assertFalse(km.isAmberMode)
    }

    @Test
    fun `late Amber login leaves an active account and its graph markers intact`() {
        val km = createKeyManager()
        assertTrue(km.importKey("34".repeat(32)))
        km.completeGraphOnboarding(hasFollows = false)
        val before = stores.getValue(km).values
        assertFalse(km.signInWithAmber("12".repeat(32), AmberSigner.Standard))
        assertEquals(before, stores.getValue(km).values)
    }

    @Test
    fun `signed out onboarding accepts a saved Amber identity`() {
        val km = createKeyManager()
        val hex = "12".repeat(32)
        assertTrue(km.signInWithAmber(hex, AmberSigner.Standard))
        assertEquals(hex, km.getPublicKeyHex())
    }

    @Test
    fun `selected Amber survives reopening and clears with the account`() {
        val km = createKeyManager()
        val key = "a5".repeat(32)
        val store = stores.getValue(km)
        assertTrue(km.signInWithAmber(key, AmberSigner.Offline))
        assertEquals(1L, store.generation)
        val reopened = KeyManager(store)
        assertEquals(key, reopened.getPublicKeyHex())
        assertEquals(AmberSigner.Offline, reopened.amberSigner)
        assertTrue(reopened.isAmberMode)
        assertNull(reopened.getPrivateKeyHex())
        assertFalse(reopened.signInWithAmber(key, AmberSigner.Standard))
        assertEquals(AmberSigner.Offline, reopened.amberSigner)
        assertTrue(reopened.clear())
        assertNull(km.amberSigner)
        assertTrue(km.signInWithAmber(key, AmberSigner.Standard))
        assertEquals(AmberSigner.Standard, reopened.amberSigner)
        assertTrue(km.savePrivateKey("23".repeat(32)))
        assertNull(reopened.amberSigner)
    }

    @Test
    fun `legacy Amber keeps its original package and unknown packages fail closed`() {
        val legacy = mapOf("signer_type" to "AMBER", "pub_hex" to "ab".repeat(32))
        val store = FakeSecretRecordStore(legacy)
        val km = KeyManager(store)
        assertEquals(AmberSigner.Standard, km.amberSigner)
        assertEquals(0L, store.generation)
        store.write(legacy + ("amber_package" to "other.app"))
        assertTrue(km.isStorageUnreadable())
        assertFalse(km.hasKey())
        assertNull(km.amberSigner)
        assertFalse(km.signInWithAmber("ab".repeat(32), AmberSigner.Offline))
    }

    @Test
    fun `failed offline sign in never retains a package or key`() {
        val km = createKeyManager(commitSucceeds = false)
        assertFalse(km.signInWithAmber("ab".repeat(32), AmberSigner.Offline))
        assertNull(km.amberSigner)
        assertFalse(km.hasKey())
        assertTrue(stores.getValue(km).values.isEmpty())
    }

    @Test
    fun `graph completion persists empty outcome until follows exist`() {
        val km = createKeyManager()

        km.completeGraphOnboarding(hasFollows = false)
        assertTrue(km.isGraphKnownEmpty())
        assertTrue(km.isGraphOnboardingCompleted())

        km.completeGraphOnboarding(hasFollows = true)
        assertFalse(km.isGraphKnownEmpty())
        assertTrue(km.isGraphOnboardingCompleted())
    }
}
