package com.unsilence.app.data.auth

import android.content.Context
import com.unsilence.app.data.storage.DeviceSecretRecordStore
import com.unsilence.app.data.storage.SecretRecordStore
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import com.vitorpamplona.quartz.nip19Bech32.entities.NSec
import dagger.hilt.android.qualifiers.ApplicationContext
import java.math.BigInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val PREFS_FILE      = "unsilence_keys"
private const val KEY_PRIV_HEX    = "priv_hex"
private const val KEY_PUB_HEX     = "pub_hex"
private const val KEY_SIGNER_TYPE = "signer_type"
private const val KEY_AMBER_PACKAGE = "amber_package"
private const val KEY_GRAPH_ONBOARDING_PENDING = "graph_onboarding_pending"
private const val KEY_GRAPH_ONBOARDING_COMPLETED = "graph_onboarding_completed"
private const val KEY_GRAPH_KNOWN_EMPTY = "graph_known_empty"
private const val SIGNER_AMBER    = "AMBER"

/** secp256k1 curve order N — a private key is only valid as a scalar in [1, N). */
private val SECP256K1_ORDER =
    BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)

/** True only for a canonical 32-byte secp256k1 private scalar in [1, N). */
internal fun isValidPrivateKeyScalar(hexKey: String): Boolean {
    if (hexKey.length != 64 || !hexKey.all(Char::isHexDigit)) return false
    val scalar = runCatching { BigInteger(hexKey, 16) }.getOrNull() ?: return false
    return scalar >= BigInteger.ONE && scalar < SECP256K1_ORDER
}

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

internal fun normalizeAmberPubkey(input: String): String? {
    if (input.length == 64 && input.all(Char::isHexDigit)) return input.lowercase()
    if (input.length != 63 || !input.startsWith("npub1", ignoreCase = true)) return null
    val pub = Nip19Parser.uriToRoute(input.lowercase())?.entity as? NPub ?: return null
    if (pub.hex.length != 64) return null
    // The URI parser also accepts keys embedded in prose. Require the entire checksummed key.
    val canonical = NPub.create(pub.hex)
    return pub.hex.takeIf { input == canonical || input == canonical.uppercase() }
}

/** Minimal interface for mute-list decrypt — allows test construction without Android Context. */
interface MuteKeyProvider {
    val isAmberMode: Boolean get() = false
    fun getPrivateKeyHex(): String? = null
}

@Singleton
class KeyManager internal constructor(private val storage: SecretRecordStore) : MuteKeyProvider {
    @Inject constructor(@ApplicationContext context: Context) :
        this(DeviceSecretRecordStore.open(context, PREFS_FILE))

    private data class PublicState(val pubkey: String?, val amber: AmberSigner?, val pending: Boolean,
        val completed: Boolean, val knownEmpty: Boolean)

    private var publicState: PublicState? = null
    private var generation = -1L
    private var unreadable = false

    private fun state(values: Map<String, String>): PublicState {
        val secret = values[KEY_PRIV_HEX]
        val amber = if (values[KEY_SIGNER_TYPE] == SIGNER_AMBER) {
            // Records written before edition support always targeted the original package.
            val packageName = values[KEY_AMBER_PACKAGE] ?: AmberSigner.Standard.packageName
            AmberSigner.entries.first { it.packageName == packageName }
        } else null
        val publicKey = if (amber != null) {
            requireNotNull(normalizeAmberPubkey(values.getValue(KEY_PUB_HEX)))
        } else {
            secret?.let {
                require(isValidPrivateKeyScalar(it))
                KeyPair(privKey = it.hexToByteArray()).pubKey.toHexKey()
            }
        }
        return PublicState(publicKey, amber, values[KEY_GRAPH_ONBOARDING_PENDING].toBoolean(),
            values[KEY_GRAPH_ONBOARDING_COMPLETED].toBoolean(), values[KEY_GRAPH_KNOWN_EMPTY].toBoolean())
    }

    private fun readState(): PublicState? = synchronized(storage) {
        if (generation != storage.generation || (publicState == null && !unreadable)) {
            try {
                publicState = state(storage.read())
                unreadable = false
            } catch (_: Exception) {
                publicState = null
                unreadable = true
            }
            generation = storage.generation
        }
        publicState
    }

    fun retryRead() = synchronized(storage) { generation = -1L; readState() != null }
    fun isStorageUnreadable() = readState() == null
    val amberSigner: AmberSigner? get() = readState()?.amber
    override val isAmberMode: Boolean get() = amberSigner != null
    fun hasKey(): Boolean = getPublicKeyHex() != null
    fun isGraphOnboardingPending() = readState()?.pending == true
    fun isGraphKnownEmpty() = readState()?.knownEmpty == true
    fun isGraphOnboardingCompleted() = readState()?.completed == true
    fun getPublicKeyHex(): String? = readState()?.pubkey
    override fun getPrivateKeyHex(): String? = getPrivateKeyHex(getPublicKeyHex())
    internal fun getPrivateKeyHex(expectedPubkey: String?): String? = synchronized(storage) {
        if (expectedPubkey == null || readState()?.let { it.pubkey == expectedPubkey && it.amber == null } != true) return null
        try { storage.read()[KEY_PRIV_HEX] } catch (_: Exception) { null }
    }

    private fun persist(values: Map<String, String>, replaceUnreadable: Boolean = false): Boolean {
        if (readState() == null && !replaceUnreadable) return false
        return try {
            val next = state(values)
            storage.write(values, replaceUnreadable && unreadable)
            publicState = next
            generation = storage.generation
            unreadable = false
            true
        } catch (_: Exception) { false }
    }

    fun completeGraphOnboarding(hasFollows: Boolean, expectedOwner: String? = getPublicKeyHex()): Boolean = synchronized(storage) {
        if (getPublicKeyHex() != expectedOwner || unreadable) return false
        try {
            val values = storage.read().toMutableMap()
            values.remove(KEY_GRAPH_ONBOARDING_PENDING)
            values[KEY_GRAPH_ONBOARDING_COMPLETED] = "true"
            if (hasFollows) values.remove(KEY_GRAPH_KNOWN_EMPTY) else values[KEY_GRAPH_KNOWN_EMPTY] = "true"
            persist(values)
        } catch (_: Exception) { false }
    }

    fun savePrivateKey(hexKey: String): Boolean = synchronized(storage) {
        require(isValidPrivateKeyScalar(hexKey))
        persist(mapOf(KEY_PRIV_HEX to hexKey.lowercase()))
    }

    fun generateNewKey(): String? = synchronized(storage) {
        if (readState()?.pubkey != null || unreadable) return null
        val key = KeyPair()
        if (persist(mapOf(KEY_PRIV_HEX to key.privKey!!.toHexKey(), KEY_GRAPH_ONBOARDING_PENDING to "true")))
            publicState?.pubkey else null
    }

    /** A replacement is permitted only from the explicit unreadable-storage recovery action. */
    fun importKey(input: String, replaceUnreadable: Boolean = false): Boolean = synchronized(storage) {
        if (readState()?.pubkey != null) return false
        val trimmed = input.trim()
        val hex = when {
            trimmed.length == 64 -> trimmed.lowercase()
            trimmed.startsWith("nsec1", ignoreCase = true) -> (Nip19Parser.uriToRoute(trimmed)?.entity as? NSec)?.hex
            else -> null
        }
        if (hex == null || !isValidPrivateKeyScalar(hex)) return false
        persist(mapOf(KEY_PRIV_HEX to hex), replaceUnreadable)
    }

    fun signInWithAmber(
        pubkey: String,
        signer: AmberSigner,
        replaceUnreadable: Boolean = false,
    ): Boolean = synchronized(storage) {
        !hasKey() && persistAmber(pubkey, signer, replaceUnreadable)
    }

    private fun persistAmber(pubkey: String, signer: AmberSigner, replaceUnreadable: Boolean): Boolean {
        val hex = normalizeAmberPubkey(pubkey) ?: return false
        return persist(
            mapOf(KEY_PUB_HEX to hex, KEY_SIGNER_TYPE to SIGNER_AMBER, KEY_AMBER_PACKAGE to signer.packageName),
            replaceUnreadable,
        )
    }

    // Existing fixtures replace identities directly. Onboarding must use signInWithAmber.
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal fun saveAmberLogin(pubkey: String): Boolean = synchronized(storage) {
        persistAmber(pubkey, AmberSigner.Standard, replaceUnreadable = false)
    }

    fun clear(): Boolean = synchronized(storage) { persist(emptyMap()) }
}
