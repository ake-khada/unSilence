package com.unsilence.app.ui.thread

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.data.auth.AmberSigner
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.storage.DeviceSecretRecordStore
import com.unsilence.app.data.auth.amberReplyQuery
import com.unsilence.app.data.relay.*
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** Only an in-process disposable provider. No installed signer, intent or real account. */
@SdkSuppress(minSdkVersion = 29)
class AmberReplyDeviceTest {
    private class Provider(var app: AmberSigner = AmberSigner.Standard) : ContentProvider() {
        val key = NostrSignerSync(KeyPair())
        val operations = mutableListOf<String>()
        var deny = false
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("No writes")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("No writes")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("No writes")
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?,
        ): Cursor {
            assertNotSame(Looper.getMainLooper(), Looper.myLooper())
            val method = requireNotNull(uri.authority).removePrefix(app.packageName + ".")
            operations.add(method)
            val (payload, peer, account) = requireNotNull(projection)
            assertEquals(key.pubKey, account)
            if (deny) return MatrixCursor(arrayOf("result", "rejected")).apply { addRow(arrayOf("ignored", "true")) }
            if (method == "SIGN_EVENT") {
                val event = Json.decodeFromString<EventDto>(payload)
                assertEquals("", peer)
                val result = key.sign<Event>(event.createdAt, event.kind, event.tags.map { it.toTypedArray() }.toTypedArray(), event.content)
                return MatrixCursor(arrayOf("result", "event")).apply { addRow(arrayOf(result.sig, toEventJson(result))) }
            }
            val result = when (method) {
                "NIP44_ENCRYPT" -> key.nip44Encrypt(payload, peer)
                "NIP44_DECRYPT" -> key.nip44Decrypt(payload, peer)
                else -> error("Unexpected signer method")
            }
            return MatrixCursor(arrayOf("result")).apply { addRow(arrayOf(result)) }
        }
    }

    private fun Provider.signer(packageName: String = app.packageName): AmberReplySigner {
        val resolver = ContentResolver.wrap(this)
        return AmberReplySigner(key.pubKey, { true }) { type, payload, peer ->
            amberReplyQuery(resolver, app, key.pubKey, type, payload, peer, { true }) { packageName }
        }
    }

    @Test fun rememberedPermissionsDeliverEncryptedCopiesAndNeverLaunchAnActivity() = runBlocking {
        val sender = Provider()
        val reader = Provider()
        val target = ReplyAudience("ab".repeat(32), "ab".repeat(32), reader.key.pubKey)
        val now = System.currentTimeMillis() / 1000
        val packets = sealThreadReply(sender.signer(), target, "fixture only", now)
        assertEquals(listOf("NIP44_ENCRYPT", "SIGN_EVENT", "NIP44_ENCRYPT", "SIGN_EVENT"), sender.operations)
        for ((provider, wrap) in listOf(reader to packets.recipient, sender to packets.sender)) {
            val event = Json.decodeFromString<EventDto>(toEventJson(wrap))
            assertTrue(event.hasValidCanonicalSignature())
            val result = openVerifiedThreadReply(provider.signer(), event.toNostrEvent(""), target.root)
            assertEquals("fixture only", result?.content)
            assertEquals(listOf("NIP44_DECRYPT", "NIP44_DECRYPT"), provider.operations.takeLast(2))
        }
        val auth = sender.signer().authenticate("wss://inbox.invalid", "sample")
        assertEquals(22242, auth.kind)
        assertTrue(Json.decodeFromString<EventDto>(toEventJson(auth)).hasValidCanonicalSignature())
    }

    @Test fun quartzRebindsWhenTheSameKeySignsInWithAnotherEdition() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keys = KeyManager(DeviceSecretRecordStore(context, "amber_test_" + java.util.UUID.randomUUID()))
        val provider = Provider()
        val manager = SigningManager(keys, ContentResolver.wrap(provider))
        val account = provider.key.pubKey
        for (edition in AmberSigner.entries) {
            provider.app = edition
            assertTrue(keys.signInWithAmber(account, edition))
            assertTrue(manager.encryptRoundTrip())
            assertEquals(listOf("NIP44_ENCRYPT", "NIP44_DECRYPT"), provider.operations.takeLast(2))
            assertTrue(keys.clear())
        }
    }

    @Test fun offlineRequiresItsOwnProviderEvenWhenTheRegularEditionExists() = runBlocking {
        val offline = Provider(AmberSigner.Offline)
        val audience = ReplyAudience("ab".repeat(32), "ab".repeat(32), Provider().key.pubKey)
        val wrong = offline.signer(AmberSigner.Standard.packageName)
        assertTrue(runCatching { sealThreadReply(wrong, audience, "fixture only", 200_000) }
            .exceptionOrNull() is AmberReplyUnavailable)
        assertTrue(offline.operations.isEmpty())
        val copies = sealThreadReply(offline.signer(), audience, "fixture only", 200_000)
        assertEquals(listOf("NIP44_ENCRYPT", "SIGN_EVENT", "NIP44_ENCRYPT", "SIGN_EVENT"), offline.operations)
        val event = Json.decodeFromString<EventDto>(toEventJson(copies.sender))
        assertEquals("fixture only", openVerifiedThreadReply(offline.signer(), event.toNostrEvent(""), audience.root)?.content)
        assertEquals(listOf("NIP44_DECRYPT", "NIP44_DECRYPT"), offline.operations.takeLast(2))
        assertEquals(22242, offline.signer().authenticate("wss://inbox.invalid", "sample").kind)
    }

    @Test fun wrongProviderNeverReceivesThePayloadAndRejectionEndsTheBatch() = runBlocking {
        val provider = Provider()
        val audience = ReplyAudience("ab".repeat(32), "ab".repeat(32), Provider().key.pubKey)
        suspend fun attempt(signer: ReplySigner) = runCatching { sealThreadReply(signer, audience, "fixture only", 200_000) }
        assertTrue(attempt(provider.signer("other.package")).exceptionOrNull() is AmberReplyUnavailable)
        assertTrue(provider.operations.isEmpty())
        provider.deny = true
        assertTrue(attempt(provider.signer()).exceptionOrNull() is AmberReplyUnavailable)
        assertEquals(listOf(CommandType.NIP44_ENCRYPT.name), provider.operations)
    }
}
