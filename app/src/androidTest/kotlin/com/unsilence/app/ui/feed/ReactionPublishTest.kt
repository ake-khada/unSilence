package com.unsilence.app.ui.feed

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.unsilence.app.ui.theme.UnsilenceTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.relay.TimelineEventLoader
import com.unsilence.app.data.relay.TimelineEventResolution
import com.unsilence.app.data.relay.TimelineService
import com.unsilence.app.MainActivity
import com.unsilence.app.data.auth.SigningManager
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip57Zaps.LnZapRequestEvent
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.RelayConnection
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.onboarding.RootViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class ReactionPublishTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val relay = "wss://reaction-fixture.invalid"
    private val note = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
    private val wire = CopyOnWriteArrayList<String>()
    private val notices = CopyOnWriteArrayList<String>()
    private lateinit var vm: NoteActionsViewModel
    private lateinit var store: MemoryEventStore
    private lateinit var gate: InitGate
    private lateinit var pool: RelayPool
    private lateinit var conn: RelayConnection
    private lateinit var owner: String
    @Volatile private var socketAccepts = true
    private var connections: MutableMap<String, RelayConnection>? = null
    private var collector: Job? = null

    @Before fun setup() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        check(activity.keyManager.getPublicKeyHex() == null)
        val root = ui.runOnIdle { ViewModelProvider(activity)[RootViewModel::class.java] }
        ui.waitUntil(10_000) { !root.opening }
        check(!root.isLoggedIn)
        ui.runOnUiThread {
            activity.keyManager.generateNewKey()
            owner = requireNotNull(activity.keyManager.getPublicKeyHex())
            gate = RootViewModel::class.java.getDeclaredField("initGate").apply { isAccessible = true }.get(root) as InitGate
            gate.beginSession(owner)
            vm = ViewModelProvider(activity)[NoteActionsViewModel::class.java]
            fun field(name: String) = NoteActionsViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)
            store = field("memoryEventStore") as MemoryEventStore
            store.ownPubkey = owner
            store.insert(EventDto(owner, owner, 10002, "", 1, listOf(listOf("r", relay)), "").toNostrEvent(""))
            check(store.writeRelaysFor(owner) == listOf(relay))
            store.insert(EventDto(note, owner, 1, "fixture", 1, emptyList(), "").toNostrEvent(relay))
            pool = field("relayPool") as RelayPool
            @Suppress("UNCHECKED_CAST")
            val registry = RelayPool::class.java.getDeclaredMethod("getConnections").apply { isAccessible = true }
                .invoke(pool) as MutableMap<String, RelayConnection>
            conn = fixtureConnection(relay) { text ->
                if (socketAccepts && text.startsWith("[\"EVENT\"")) wire.add(text)
                socketAccepts
            }
            conn.connect()
            check(registry.putIfAbsent(relay, conn) == null)
            connections = registry
            activity.setContent {
                val state by vm.reactions.collectAsState()
                UnsilenceTheme {
                    EventReactButton(0, note in state.confirmed, reactionPending = note in state.pending,
                        onTap = { vm.react(note, owner) }, onOpenFullPicker = {}, onSelectEmoji = {})
                }
            }
            collector = activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.actionError.collect { notices.add(it) } }
        }
    }

    private fun fixtureConnection(url: String, sendText: (String) -> Boolean) =
        RelayConnection(url, WebSocket.Factory { req, listener ->
            val socket = object : WebSocket {
                override fun request(): Request = req
                override fun queueSize() = 0L
                override fun send(text: String) = sendText(text)
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            listener.onOpen(socket, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            socket
        })

    @After fun cleanup() {
        collector?.cancel()
        if (::conn.isInitialized) {
            connections?.remove(relay, conn)
            conn.close()
        }
        if (::owner.isInitialized) ui.activity.keyManager.clear()
    }

    private fun tap(emoji: String = "+") = ui.runOnUiThread { vm.react(note, owner, emoji) }

    private fun sent(index: Int = 0): String {
        ui.waitUntil("waiting for queued event $index", 10_000) { wire.size > index }
        return JSONArray(wire[index]).getJSONObject(1).getString("id")
    }

    private fun ack(id: String, accepted: Boolean) {
        RelayPool::class.java.getDeclaredMethod("handleOk", RelayConnection::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(pool, conn, """["OK","$id",$accepted,"fixture"]""")
    }

    private fun restoredCount(): Int = runBlocking {
        val file = File.createTempFile("reaction-", ".bin", ui.activity.cacheDir)
        try {
            file.outputStream().use { store.saveSnapshotBinary(it) }
            val timeline = TimelineService((ui.activity.application as UnsilenceApp).subscription, object : TimelineEventLoader {
                override suspend fun getEvents(ids: List<String>): TimelineEventResolution = error("Unexpected lookup")
            })
            val fresh = MemoryEventStore(object : MuteKeyProvider {}, { timeline })
            fresh.ownPubkey = owner
            DataInputStream(file.inputStream().buffered()).use { fresh.restoreSnapshotBinary(it) }
            fresh.reactionCount(note)
        } finally { file.delete() }
    }

    @Test fun onlyAcknowledgedReactionsSurviveSnapshotAndRestore() {
        ui.onNodeWithContentDescription("Reactions").performClick()
        val id = sent()
        ui.onNodeWithContentDescription("Reaction update pending").assertIsNotEnabled()
        assertNull("Pending reaction entered the store before relay OK", store.getNostrEvent(id))
        assertEquals(0, restoredCount())
        tap()
        ack(id, true)
        ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
        assertEquals(1, wire.size)
        assertEquals(1, restoredCount())
    }

    @Test fun rejectedEmojiAndRejectedUnlikePreserveConfirmedState() {
        tap("👍")
        ack(sent(), false)
        ui.waitUntil(4_000) { "Reaction rejected" in notices }
        assertEquals(0, restoredCount())
        tap()
        ack(sent(1), true)
        ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
        tap()
        val deletion = sent(2)
        assertEquals(5, JSONArray(wire[2]).getJSONObject(1).getInt("kind"))
        ack(deletion, false)
        ui.waitUntil(4_000) { "Reaction removal rejected" in notices }
        assertEquals(1, restoredCount())
        tap()
        ack(sent(3), true)
        ui.waitUntil(5_000) { store.reactionCount(note) == 0 }
        assertEquals(0, restoredCount())
    }

    @Test fun timeoutAllowsLaterVerifiedReactionToEnterNormally() {
        tap()
        val id = sent()
        ui.waitUntil(9_000) { "Reaction unconfirmed" in notices }
        assertNull(store.getNostrEvent(id))
        assertEquals(0, restoredCount())
        val relayEvent = com.unsilence.app.data.relay.NostrJson.decodeFromString<EventDto>(
            JSONArray(wire.single()).getJSONObject(1).toString())
        store.insert(relayEvent.toNostrEvent(relay))
        assertEquals(1, restoredCount())
    }

    @Test fun unreachableSocketFinishesWithoutAnAcknowledgementDeadline() {
        socketAccepts = false
        tap()
        ui.waitUntil(3_000) { "Reaction not sent" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, restoredCount())
    }

    @Test fun unavailableSignerRestoresTheButtonWithoutDispatch() {
        val signing = NoteActionsViewModel::class.java.getDeclaredField("signingManager")
            .apply { isAccessible = true }.get(vm) as SigningManager
        val refusal = object : NostrSigner(owner) {
            override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
                error("Fixture signer declined")
            override fun isWriteable() = true
            override fun hasForegroundSupport() = false
            override suspend fun nip04Encrypt(plaintext: String, toPublicKey: String) = error("unused")
            override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: String) = error("unused")
            override suspend fun nip44Encrypt(plaintext: String, toPublicKey: String) = error("unused")
            override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: String) = error("unused")
            override suspend fun decryptZapEvent(event: LnZapRequestEvent) = error("unused")
            override suspend fun deriveKey(nonce: String) = error("unused")
        }
        SigningManager::class.java.getDeclaredField("signer").apply { isAccessible = true }.set(signing, refusal)
        tap()
        ui.waitUntil(3_000) { "Reaction not signed" in notices }
        assertTrue(wire.isEmpty())
        assertEquals(0, restoredCount())
    }

    @Test fun exceptionBeforeDispatchIsReportedAsNotSent() {
        val target = "5".repeat(64)
        var fail = false
        val tags = object : AbstractList<List<String>>() {
            override val size get() = if (fail) error("Fixture tag read failed") else 0
            override fun get(index: Int): List<String> = throw IndexOutOfBoundsException()
        }
        store.insert(EventDto(target, owner, 1, "", 1, emptyList(), "").toNostrEvent(relay).copy(tags = tags))
        try {
            fail = true
            ui.runOnUiThread { vm.react(target, owner) }
            ui.waitUntil(3_000) { "Reaction not sent" in notices }
            assertTrue(wire.isEmpty())
        } finally { fail = false }
    }

    @Test fun aThrowingSocketDoesNotHideAnotherTargetsAcceptance() {
        val badRelay = "wss://throwing-fixture.invalid"
        val bad = fixtureConnection(badRelay) { throw IllegalStateException("Fixture send failed") }
        val registry = requireNotNull(connections)
        bad.connect()
        check(registry.putIfAbsent(badRelay, bad) == null)
        try {
            store.insert(EventDto("6".repeat(64), owner, 10002, "", 2,
                listOf(listOf("r", badRelay), listOf("r", relay)), "").toNostrEvent(""))
            tap()
            ack(sent(), true)
            ui.waitUntil(5_000) { note in vm.reactions.value.confirmed && note !in vm.reactions.value.pending }
            assertEquals(1, restoredCount())
        } finally {
            registry.remove(badRelay, bad)
            bad.close()
        }
    }

    @Test fun clearedCredentialsSilenceAnAcknowledgementBeforeTeardownStarts() {
        tap()
        val id = sent()
        ui.waitUntil { note in vm.reactions.value.pending }
        ui.activity.keyManager.clear()
        ack(id, true)
        ui.waitUntil { note !in vm.reactions.value.pending }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }

    @Test fun acknowledgementFromThePreviousSessionCannotCommit() {
        tap()
        val id = sent()
        ui.waitUntil { note in vm.reactions.value.pending }
        gate.invalidateSession()
        ack(id, true)
        ui.waitUntil(5_000) { note !in vm.reactions.value.pending }
        assertNull(store.getNostrEvent(id))
        assertTrue(notices.isEmpty())
    }
}
