package com.unsilence.app.data.storage

import android.content.Context
import android.os.Bundle
import android.os.Process
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.data.auth.AmberSigner
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.memory.PendingMuteJournalCodec
import com.unsilence.app.data.memory.PendingMuteJournalStore
import com.unsilence.app.data.memory.PendingMutePublish
import com.unsilence.app.data.wallet.NwcManager
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

class SecretRecordMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val owner = "aa".repeat(32)
    private val other = "bb".repeat(32)

    private fun fixture() = "migration_test_" + UUID.randomUUID()
    private fun record(name: String) = File(context.noBackupFilesDir, "$name.v1")
    private fun legacyFile(name: String) = File(context.applicationInfo.dataDir, "shared_prefs/$name.xml")
    private fun wallet(name: String): NwcManager {
        val client = OkHttpClient()
        return NwcManager(store(name), client, client)
    }

    private fun store(name: String) = DeviceSecretRecordStore(context, name)

    @Suppress("DEPRECATION")
    private fun legacy(name: String, values: Map<String, Any>) {
        val master = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        val prefs = EncryptedSharedPreferences.create(context, name, master,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
        val editor = prefs.edit()
        for ((key, value) in values) {
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Unsupported fixture value")
            }
        }
        assertTrue(editor.commit())
    }

    @Test fun oldIdentityAndGraphFlagsMigrateTogether() {
        val name = fixture()
        legacy(name, mapOf("priv_hex" to "12".repeat(32), "graph_onboarding_pending" to true))
        val keys = KeyManager(store(name))
        assertTrue(keys.hasKey())
        assertTrue(keys.isGraphOnboardingPending())
        assertTrue(keys.getPrivateKeyHex() == "12".repeat(32))
        assertFalse(legacyFile(name).exists())
        val reopened = KeyManager(store(name))
        assertEquals(keys.getPublicKeyHex(), reopened.getPublicKeyHex())
        assertTrue(reopened.isGraphOnboardingPending())
        assertTrue(reopened.clear())
        assertFalse(KeyManager(store(name)).hasKey())
    }

    @Test fun preCleanupAmberAndInternalRecordsKeepTheirOriginalSigner() {
        val internal = fixture()
        legacy(internal, mapOf("priv_hex" to "34".repeat(32), "pub_hex" to other, "signer_type" to "internal"))
        val keys = KeyManager(store(internal))
        assertFalse(keys.isStorageUnreadable())
        assertTrue(keys.hasKey())
        assertFalse(keys.isAmberMode)
        assertNotEquals(other, keys.getPublicKeyHex())
        assertTrue(keys.getPrivateKeyHex() == "34".repeat(32))
        val amber = fixture()
        legacy(amber, mapOf("priv_hex" to "12".repeat(32), "pub_hex" to owner, "signer_type" to "AMBER"))
        val external = KeyManager(store(amber))
        assertFalse(external.isStorageUnreadable())
        assertTrue(external.isAmberMode)
        assertEquals(AmberSigner.Standard, external.amberSigner)
        assertEquals(owner, external.getPublicKeyHex())
        assertNull(external.getPrivateKeyHex())
    }

    @Test fun offlineSignerAndKeySurviveEncryptedRecordReopenTogether() {
        val name = fixture()
        assertTrue(KeyManager(store(name)).signInWithAmber(owner, AmberSigner.Offline))
        val reopened = KeyManager(store(name))
        assertEquals(AmberSigner.Offline, reopened.amberSigner)
        assertEquals(owner, reopened.getPublicKeyHex())
        assertNull(reopened.getPrivateKeyHex())
        assertTrue(reopened.clear())
        assertNull(KeyManager(store(name)).amberSigner)
    }

    @Test fun newerLegacyCopySurvivesAReadAfterDowngrade() {
        val name = fixture()
        store(name).write(mapOf("saved" to "new-format"))
        legacy(name, mapOf("saved" to "older-app-edit"))
        assertTrue(legacyFile(name).setLastModified(record(name).lastModified() + 2_000))
        assertEquals("new-format", store(name).read()["saved"])
        assertTrue(legacyFile(name).exists())
    }

    @Test fun stampedWalletNeverOpensForAnotherOwner() {
        val name = fixture()
        legacy(name, mapOf("owner_pubkey" to owner, "wallet_pubkey" to other,
            "wallet_secret" to "11".repeat(32), "wallet_relay" to "wss://wallet.example"))
        val wallet = wallet(name)
        wallet.resetIfOwnerChanged(owner)
        assertTrue(wallet.connection()?.secret == "11".repeat(32))
        assertFalse(legacyFile(name).exists())
        val next = wallet(name)
        next.resetIfOwnerChanged(other)
        assertNull(next.connection())
        assertFalse(next.walletState.value.storageUnavailable)
        assertFalse(next.clear(owner))
        assertEquals(mapOf("owner_pubkey" to other), store(name).read())
    }

    @Test fun journalMigratesLargeAndIndependentOwnersAndPreservesNewerRevision() {
        val name = fixture()
        val first = PendingMutePublish(owner, 1, wordChanges = (1..10000).associate { "example-word-$it" to true })
        val second = PendingMutePublish(other, 2, wordChanges = mapOf("example" to true))
        legacy(name, mapOf("pending:$owner" to requireNotNull(PendingMuteJournalCodec.encode(first)),
            "pending:$other" to requireNotNull(PendingMuteJournalCodec.encode(second))))
        val journal = PendingMuteJournalStore(store(name))
        assertTrue(first == journal.load(owner))
        assertFalse(legacyFile(name).exists())
        assertTrue(journal.persist(first.copy(revision = 3)))
        assertTrue(journal.clearIfMatches(first))
        assertEquals(3L, journal.load(owner)?.revision)
        assertTrue(journal.clear(owner))
        assertTrue(second == PendingMuteJournalStore(store(name)).load(other))
    }

    private fun withBlockedWrite(name: String, check: () -> Unit) {
        val temporary = File(context.noBackupFilesDir, "$name.v1.new")
        assertTrue(temporary.mkdir())
        val blocker = File(temporary, "test")
        blocker.writeText("fixture")
        try {
            check()
        } finally {
            blocker.delete()
            temporary.delete()
        }
    }

    @Test fun failedPrivateKeyImportLeavesNoSessionEvenAfterReopeningTheStore() {
        val name = fixture()
        val storage = store(name)
        val keys = KeyManager(storage)
        withBlockedWrite(name) {
            assertFalse(keys.importKey("23".repeat(32)))
            assertFalse(keys.hasKey())
            assertNull(keys.getPrivateKeyHex())
            assertFalse(KeyManager(storage).hasKey())
            assertFalse(KeyManager(store(name)).hasKey())
            assertFalse(record(name).exists())
        }
        assertTrue(keys.importKey("34".repeat(32)))
        assertTrue(keys.hasKey())
        assertEquals(keys.getPublicKeyHex(), KeyManager(store(name)).getPublicKeyHex())
    }

    @Test fun failedCopyServesAndPreservesLegacyUntilVerifiedRetry() {
        val name = fixture()
        legacy(name, mapOf("signer_type" to "AMBER", "pub_hex" to owner))
        withBlockedWrite(name) {
            val keys = KeyManager(store(name))
            assertEquals(owner, keys.getPublicKeyHex())
            assertTrue(keys.isAmberMode)
            assertFalse(keys.clear())
            assertEquals(owner, keys.getPublicKeyHex())
            assertTrue(legacyFile(name).isFile)
            assertFalse(record(name).exists())
        }
        assertEquals(owner, KeyManager(store(name)).getPublicKeyHex())
        assertTrue(record(name).isFile)
        assertFalse(legacyFile(name).exists())
    }

    @Test fun validNewRecordWinsWhenOldSourceSurvivesTheRename() {
        val name = fixture()
        store(name).write(mapOf("saved" to "new"))
        legacy(name, mapOf("saved" to "old"))
        assertTrue(legacyFile(name).setLastModified(record(name).lastModified() - 2_000))
        assertEquals("new", store(name).read()["saved"])
        assertFalse(legacyFile(name).exists())
    }

    @Test fun missingKeystoreKeyPreservesCiphertextUntilExplicitRecovery() {
        val name = fixture()
        val original = KeyManager(store(name))
        assertTrue(original.signInWithAmber(owner, AmberSigner.Standard))
        val before = record(name).readBytes()
        val aliases = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        aliases.deleteEntry("com.unsilence.$name.v1.0")
        val keys = KeyManager(store(name))
        assertTrue(keys.isStorageUnreadable())
        assertFalse(keys.hasKey())
        assertNull(keys.generateNewKey())
        assertFalse(keys.signInWithAmber(other, AmberSigner.Standard))
        assertFalse(keys.clear())
        assertTrue(before.contentEquals(record(name).readBytes()))
        assertFalse(aliases.containsAlias("com.unsilence.$name.v1.0"))
        assertTrue(keys.importKey("23".repeat(32), replaceUnreadable = true))
        assertTrue(KeyManager(store(name)).getPrivateKeyHex() == "23".repeat(32))
    }

    @Test fun brokenLegacyKeysetsAreNeverRegeneratedByOpeningTheStore() {
        val name = fixture()
        assertTrue(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putString("test", "broken").commit())
        val old = legacyFile(name).readBytes()
        val keys = KeyManager(store(name))
        assertTrue(keys.isStorageUnreadable())
        assertFalse(keys.clear())
        assertTrue(old.contentEquals(legacyFile(name).readBytes()))
        assertFalse(record(name).exists())
    }

    /** Run twice with a force-stop between invocations to check cold Android Keystore access. */
    @Test fun durableAcrossProcessRestart() {
        val name = "migration_test_restart_v2"
        val meta = context.getSharedPreferences(name + "_test_info", Context.MODE_PRIVATE)
        val previousPid = meta.getInt("pid", 0)
        val pending = PendingMutePublish(owner, 10, wordChanges = mapOf("example" to true))
        if (previousPid == 0) {
            assertTrue(KeyManager(store(name)).importKey("34".repeat(32)))
            legacy(name + "_wallet", mapOf("wallet_pubkey" to other, "wallet_secret" to "11".repeat(32),
                "wallet_relay" to "wss://wallet.example", "owner_pubkey" to owner))
            assertTrue(PendingMuteJournalStore(store(name + "_mutes")).persist(pending))
        }
        assertTrue(KeyManager(store(name)).getPrivateKeyHex() == "34".repeat(32))
        val wallet = wallet(name + "_wallet")
        wallet.resetIfOwnerChanged(owner)
        assertTrue(wallet.connection()?.secret == "11".repeat(32))
        assertFalse(legacyFile(name + "_wallet").exists())
        assertTrue(pending == PendingMuteJournalStore(store(name + "_mutes")).load(owner))
        assertTrue(meta.edit().putInt("pid", Process.myPid()).commit())
        instrumentation.sendStatus(0, Bundle().apply {
            putString("process_restart_verified", (previousPid != 0 && Process.myPid() != previousPid).toString())
        })
    }
}
