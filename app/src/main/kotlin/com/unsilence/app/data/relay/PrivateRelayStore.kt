package com.unsilence.app.data.relay

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

// Only private room controls read this store, including the shortcuts in the feed menu.
// The public relay list and draft recovery never enumerate these addresses or drafts.
private val Context.privateRelayData by preferencesDataStore("private_relays")

@Serializable
internal data class RoomReference(
    val id: String,
    val author: String,
    val root: String? = null,
    val quote: Boolean = false,
)

@Serializable
internal data class RoomDraft(val text: String = "", val reference: RoomReference? = null)

@Serializable
internal data class PrivateRelayEntry(val url: String, val saved: Boolean = true, val draft: RoomDraft? = null)

@Singleton
internal class PrivateRelayStore internal constructor(
    private val data: DataStore<Preferences>,
    private val account: () -> String?,
) {
    @Inject constructor(@ApplicationContext context: Context, keys: KeyManager) :
        this(context.privateRelayData, keys::getPublicKeyHex)

    fun entries(owner: String): Flow<List<PrivateRelayEntry>> =
        data.data.map { prefs -> prefs.entriesFor(owner) }

    suspend fun isSaved(owner: String, address: PrivateRelayAddress): Boolean =
        entries(owner).first().any { it.saved && it.url == address.url } && account() == owner

    suspend fun add(owner: String, address: PrivateRelayAddress) = edit(owner, address.url) { entry ->
        entry?.copy(saved = true) ?: PrivateRelayEntry(address.url)
    }

    /** Removing an address leaves its draft pinned and blocked until explicitly restored. */
    suspend fun remove(owner: String, url: String) = edit(owner, url) { entry ->
        entry?.takeIf { it.draft != null }?.copy(saved = false)
    }

    suspend fun saveDraft(owner: String, url: String, draft: RoomDraft) = edit(owner, url) { entry ->
        check(entry?.saved == true)
        entry.copy(draft = draft)
    }

    suspend fun discardDraft(owner: String, url: String) = edit(owner, url) { entry ->
        entry?.takeIf { it.saved }?.copy(draft = null)
    }

    private fun Preferences.entriesFor(owner: String): List<PrivateRelayEntry> =
        this[stringPreferencesKey(owner)]?.let { Json.decodeFromString(it) } ?: emptyList()

    private suspend fun edit(owner: String, url: String, change: (PrivateRelayEntry?) -> PrivateRelayEntry?) {
        data.edit { prefs ->
            check(owner.isNotBlank() && owner == account())
            val key = stringPreferencesKey(owner)
            val entries = prefs.entriesFor(owner).toMutableList()
            val index = entries.indexOfFirst { it.url == url }
            val updated = change(entries.getOrNull(index))
            when {
                updated == null -> if (index >= 0) entries.removeAt(index)
                index < 0 -> entries.add(updated)
                else -> entries[index] = updated
            }
            if (entries.isEmpty()) prefs.remove(key) else prefs[key] = Json.encodeToString(entries)
        }
    }
}
