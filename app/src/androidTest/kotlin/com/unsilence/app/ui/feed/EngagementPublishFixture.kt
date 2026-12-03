package com.unsilence.app.ui.feed

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

abstract class EngagementPublishFixture {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    protected val relay = "wss://reaction-fixture.invalid"
    protected val note = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
    protected val wire = CopyOnWriteArrayList<String>()
    protected val notices = CopyOnWriteArrayList<String>()
    protected lateinit var vm: NoteActionsViewModel
    protected lateinit var store: MemoryEventStore
    protected lateinit var gate: InitGate
    protected lateinit var pool: RelayPool
    protected lateinit var conn: RelayConnection
    protected lateinit var owner: String
    @Volatile protected var socketAccepts = true
    protected var connections: MutableMap<String, RelayConnection>? = null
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
            collector = activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) { vm.reposts.collect {} }
                launch(start = CoroutineStart.UNDISPATCHED) { vm.actionConfirmed.collect { it?.let(notices::add) } }
                vm.actionError.collect { notices.add(it) }
            }
        }
    }

    protected fun refuseSigning() {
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
    }

    protected fun fixtureConnection(url: String, sendText: (String) -> Boolean) =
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

    protected fun tap(emoji: String = "+") = ui.runOnUiThread { vm.react(note, owner, emoji) }

    protected fun sent(index: Int = 0): String {
        ui.waitUntil("waiting for queued event $index", 10_000) { wire.size > index }
        return JSONArray(wire[index]).getJSONObject(1).getString("id")
    }

    protected fun ack(id: String, accepted: Boolean, from: RelayConnection = conn) {
        RelayPool::class.java.getDeclaredMethod("handleOk", RelayConnection::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(pool, from, """["OK","$id",$accepted,"fixture"]""")
    }

    protected fun restoredCount(target: String = note, boost: Boolean = false): Int =
        restoredStore().let { if (boost) it.repostCount(target) else it.reactionCount(target) }

    protected fun restoredStore(): MemoryEventStore = runBlocking {
        val file = File.createTempFile("reaction-", ".bin", ui.activity.cacheDir)
        try {
            file.outputStream().use { store.saveSnapshotBinary(it) }
            val timeline = TimelineService((ui.activity.application as UnsilenceApp).subscription, object : TimelineEventLoader {
                override suspend fun getEvents(ids: List<String>): TimelineEventResolution = error("Unexpected lookup")
            })
            val fresh = MemoryEventStore(object : MuteKeyProvider {}, { timeline })
            fresh.ownPubkey = owner
            DataInputStream(file.inputStream().buffered()).use { fresh.restoreSnapshotBinary(it) }
            fresh
        } finally { file.delete() }
    }
}
