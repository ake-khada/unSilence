package com.unsilence.app.data.storage

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.security.KeyStore

/** All three legacy stores used only strings and booleans. No decrypted map is cached. */
internal interface SecretRecordStore {
    val generation: Long
    fun read(): Map<String, String>
    fun write(values: Map<String, String>, replaceUnreadable: Boolean = false)
}

internal class DeviceSecretRecordStore internal constructor(
    private val context: Context,
    private val name: String,
) : SecretRecordStore {
    private val destination by lazy { File(context.noBackupFilesDir, "$name.v1") }
    private val file by lazy { KeystoreRecordFile(destination) }
    private val legacyFile by lazy { File(context.applicationInfo.dataDir, "shared_prefs/$name.xml") }
    private var envelope: ByteArray? = null
    private var legacyCleanupPending = true
    @Volatile override var generation = 0L
        private set

    private fun hasLegacy() = !Files.notExists(legacyFile.toPath()) ||
        !Files.notExists(File(legacyFile.path + ".bak").toPath())

    @Synchronized override fun read(): Map<String, String> {
        val current = envelope ?: file.readEnvelope()
        if (current != null) {
            val values = decode(current)
            envelope = current
            retireLegacy()
            return values
        }
        if (!hasLegacy()) return emptyMap()
        val values = readLegacy()
        // If copying fails, the legacy record remains usable. Edits still require a verified write.
        try { commit(values, null, false) } catch (_: Exception) { return values }
        return values
    }

    private fun decode(current: ByteArray): Map<String, String> {
        val bytes = file.decrypt(current)
        return try { Json.decodeFromString<Map<String, String>>(bytes.decodeToString()) }
        finally { bytes.fill(0) }
    }

    @Synchronized override fun write(values: Map<String, String>, replaceUnreadable: Boolean) {
        val previous = envelope ?: file.readEnvelope()
        if (envelope == null && !replaceUnreadable) {
            if (previous != null) decode(previous) else if (hasLegacy()) readLegacy()
        }
        commit(values, previous, replaceUnreadable)
    }

    private fun commit(values: Map<String, String>, previous: ByteArray?, replaceUnreadable: Boolean) {
        val bytes = Json.encodeToString(values).encodeToByteArray()
        try { envelope = file.write(bytes, previous, replaceUnreadable) }
        finally { bytes.fill(0) }
        generation++
        retireLegacy()
    }

    private fun retireLegacy() {
        if (!legacyCleanupPending) return
        try {
            if (hasLegacy()) {
                // An older app may have written credentials after a downgrade. Keep that copy
                // for recovery while the newer-format record remains authoritative.
                val legacyTime = maxOf(legacyFile.lastModified(), File(legacyFile.path + ".bak").lastModified())
                if (legacyTime > destination.lastModified()) return
                file.syncDirectory()
                if (!context.deleteSharedPreferences(name)) return
            }
            legacyCleanupPending = false
        } catch (_: Exception) { /* Retry cleanup on the next read. The new record is authoritative. */ }
    }

    @Suppress("DEPRECATION")
    private fun readLegacy(): Map<String, String> {
        // The old library creates missing keysets. A compatibility read must leave damaged sources intact.
        val aliases = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(aliases.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS))
        val source = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        check(source.contains("__androidx_security_crypto_encrypted_prefs_key_keyset__") &&
            source.contains("__androidx_security_crypto_encrypted_prefs_value_keyset__"))
        val master = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        val old = EncryptedSharedPreferences.create(context, name, master,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
        return old.all.mapValues { (_, value) ->
            when (value) {
                is String -> value
                is Boolean -> value.toString()
                else -> error("Unrecognized encrypted preference type")
            }
        }
    }

    companion object {
        private val stores = mutableMapOf<Pair<Context, String>, DeviceSecretRecordStore>()

        @Synchronized fun open(context: Context, name: String): DeviceSecretRecordStore {
            val app = context.applicationContext ?: return DeviceSecretRecordStore(context, name)
            return stores.getOrPut(app to name) { DeviceSecretRecordStore(app, name) }
        }
    }
}
