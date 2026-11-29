package com.unsilence.app.data.memory

import android.content.Context
import android.util.Log
import com.unsilence.app.data.storage.DeviceSecretRecordStore
import com.unsilence.app.data.storage.SecretRecordStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Account-scoped journal of mute edits that have not been acknowledged by a relay. */
@Singleton
class PendingMuteJournalStore internal constructor(private val store: SecretRecordStore) {
    @Inject constructor(@ApplicationContext context: Context) :
        this(DeviceSecretRecordStore.open(context, "unsilence_pending_mutes"))

    private var entries: Map<String, String>? = null
    private fun current() = entries ?: store.read().also { entries = it }

    @Synchronized internal fun load(ownerPubkey: String): PendingMutePublish? {
        val encoded = try { current()[key(ownerPubkey)] } catch (_: Exception) {
            Log.e("PendingMuteJournal", "Could not read pending mute journal")
            return null
        } ?: return null
        val decoded = PendingMuteJournalCodec.decode(encoded, ownerPubkey)
        if (decoded == null) clear(ownerPubkey)
        return decoded
    }

    @Synchronized internal fun persist(pending: PendingMutePublish): Boolean {
        val encoded = PendingMuteJournalCodec.encode(pending) ?: return false
        return edit { it + (key(pending.ownerPubkey) to encoded) }
    }

    @Synchronized fun clear(ownerPubkey: String): Boolean = edit { it - key(ownerPubkey) }

    @Synchronized internal fun clearIfMatches(expected: PendingMutePublish): Boolean = edit { values ->
        val key = key(expected.ownerPubkey)
        val value = values[key]
        if (value != null && PendingMuteJournalCodec.decode(value, expected.ownerPubkey) == expected)
            values - key else values
    }

    private inline fun edit(update: (Map<String, String>) -> Map<String, String>): Boolean = try {
        val previous = current()
        val next = update(previous)
        if (next != previous) {
            store.write(next)
            entries = next
        }
        true
    } catch (_: Exception) {
        Log.e("PendingMuteJournal", "Could not update pending mute journal")
        false
    }

    private fun key(ownerPubkey: String) = "pending:$ownerPubkey"
}
