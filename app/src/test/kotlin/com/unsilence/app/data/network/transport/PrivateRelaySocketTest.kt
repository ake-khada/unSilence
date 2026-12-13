package com.unsilence.app.data.network.transport

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.relay.*
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.unsilence.app.ui.relays.PrivateRoomNotes
import com.unsilence.app.ui.relays.PrivateRoomViewModel
import com.unsilence.app.ui.relays.RoomStatus
import com.unsilence.app.ui.relays.roomReference
import com.unsilence.app.ui.relays.template
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class PrivateRelaySocketTest {
    @get:Rule val folder = TemporaryFolder()
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sender = ZapCryptoTestFixture().sender
    private val runtime = object : TorRuntime {
        override fun create(id: Long) = 0
        override fun bootstrap(id: Long) = 0
        override fun scopes(id: Long, content: Long, wallet: Long) = 0
        override fun stop(id: Long) = 0
    }
    private val routes = NetworkRouteOwner(worker, { NetworkRoute.Direct }, {}, runtime) { error("unused") }
    private val entries = PrivateRelayStore(PreferenceDataStoreFactory.create(scope = worker) {
        folder.root.resolve("private.preferences_pb")
    }) { sender.pubkey }
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
    private val transport = PrivateRelayTransport(null, routes, entries)

    @After fun stop() { worker.cancel() }

    private fun workers() = Thread.getAllStackTraces().keys.filter { thread ->
        thread.isAlive && listOf("WebSocketConnectReadThread-", "WebSocketWriteThread-", "connectionLostChecker")
            .any { thread.name.startsWith(it) }
    }.toSet()

    private suspend fun direct() {
        routes.selectAccount(sender.pubkey)
        withTimeout(3_000) { while (routes.privateRelayLane(sender.pubkey) == null) delay(10) }
    }

    private fun server(
        received: MutableList<String>,
        closed: CompletableDeferred<Int>? = null,
        onFrame: ((WebSocket, String) -> Unit)? = null,
        accept: (WebSocket) -> Boolean? = { true },
    ) = MockWebServer().apply {
        start(InetAddress.getByAddress(byteArrayOf(127,0,0,1)), 0)
        repeat(5) {
            enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closed?.complete(code)
                    webSocket.close(code, "")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.add(text)
                    if (onFrame != null) return onFrame(webSocket, text)
                    extractEventIdFromRaw(text)?.let {
                        val accepted = accept(webSocket) ?: return
                        webSocket.send("""["OK","$it",$accepted,""]""")
                    }
                }
            }))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun roomRefreshAndComposerUseTheSameIsolatedSessionAndDraft() = runBlocking {
        direct()
        val frames = CopyOnWriteArrayList<String>()
        fun note(at: Long) = EventTemplate<Event>(at, 1, emptyArray(), "message $at")
        val first = sender.signer.sign(note(100))
        val next = sender.signer.sign(note(120))
        val delta = CompletableDeferred<WebSocket>()
        val peer = server(frames, onFrame = { socket, text ->
            when {
                text.startsWith("""["REQ","room",""") -> {
                    socket.send("""["EVENT","room",${toEventJson(first)}]""")
                    socket.send("""["EOSE","room"]""")
                }
                text.startsWith("""["REQ","room-refresh-1",""") -> {
                    delta.complete(socket)
                }
                text.startsWith("""["REQ","room-refresh-2",""") ->
                    socket.send("""["CLOSED","room-refresh-2","restricted: no"]""")
            }
        })
        val target = requireNotNull(PrivateRelayAddress.parse("127.0.0.1:${peer.port}/private/"))
        entries.add(sender.pubkey, target)
        Dispatchers.setMain(Dispatchers.Unconfined)
        val vm = PrivateRoomViewModel(sender.pubkey, entries, routes, transport,
            EventProcessor(store, SignatureVerifier()), store, MutableStateFlow(SensitiveContentMode.BLUR)) { _, _ ->
            error("Opening, editing and refreshing must never sign")
        }
        suspend fun until(done: () -> Boolean) = withTimeout(5_000) {
            while (!done()) delay(10)
        }
        val visiting = launch { vm.visit(target.url) }
        try {
            until { vm.cards.value.size == 1 }
            val row = vm.cards.value.single().row
            vm.reply(row, quote = false)
            assertTrue(vm.composing)
            assertEquals(first.id, vm.editor.reference?.id)
            vm.edit(vm.editor.copy(text = "draft"))
            assertTrue(vm.saveDraft(vm.editor))
            vm.closeComposer()
            assertFalse(vm.composing)
            vm.reply(row, quote = true)
            assertTrue(vm.composing)
            assertEquals("draft", vm.editor.text)
            assertEquals(false, vm.editor.reference?.quote)
            assertEquals("Finish your room draft first", withTimeout(1_000) { vm.notices.receive() })
            vm.closeComposer()
            vm.refresh()
            val active = withTimeout(3_000) { delta.await() }
            vm.refresh()
            active.send("""["EVENT","room-refresh-1",${toEventJson(next)}]""")
            active.send("""["EOSE","room-refresh-1"]""")
            until { vm.cards.value.size == 2 && !vm.refreshing && """["CLOSE","room-refresh-1"]""" in frames }
            val refresh = frames.single { it.startsWith("""["REQ","room-refresh-1",""") }
            assertEquals(2, refresh.split(""""since":40""").size - 1)
            assertEquals(1, frames.count { it.startsWith("""["REQ","room-refresh-""") })
            vm.refresh()
            until { !vm.refreshing }
            assertEquals("Couldn’t refresh room", withTimeout(1_000) { vm.notices.receive() })
            assertEquals(RoomStatus.Online, vm.status.value)
            assertEquals(1, peer.requestCount)
            assertTrue(frames.none { "draft" in it || it.startsWith("""["EVENT"""") || it.startsWith("""["AUTH"""") })
            assertNull(store.getNostrEvent(first.id))
            assertNull(store.getNostrEvent(next.id))
        } finally {
            visiting.cancelAndJoin()
            peer.shutdown()
            Dispatchers.resetMain()
        }
    }

    @Test fun loginReopensOnlyThatRoomAndARejectedPostStillRequiresRetry() = loginAndRetry(cached = true)

    @Test fun missingOwnProfileAddsExactlyOnePrivateReadAfterAcceptance() = loginAndRetry(cached = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun loginAndRetry(cached: Boolean) = runBlocking {
        direct()
        if (cached) {
            val profile = sender.signer.sign(EventTemplate<Event>(
                100, 0, emptyArray(), """{"name":"Sam","picture":"https://photo.example/user.jpg"}""",
            ))
            store.insert(NostrJson.decodeFromString<EventDto>(toEventJson(profile)).toNostrEvent("wss://public.example"))
        }
        val publicFrames = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<String>()
        val signs = AtomicInteger()
        val peer = server(frames, onFrame = { socket, text ->
            val id = extractEventIdFromRaw(text)
            when {
                text.startsWith("""["AUTH"""") -> socket.send("""["OK","$id",true,""]""")
                id != null && frames.size == 2 -> {
                    socket.send("""["AUTH","tap-only"]""")
                    socket.send("""["OK","$id",false,"auth-required: members only"]""")
                }
                id != null -> socket.send("""["OK","$id",true,""]""")
            }
        })
        val target = requireNotNull(PrivateRelayAddress.parse("127.0.0.1:${peer.port}/private/"))
        entries.add(sender.pubkey, target)
        val outside = server(publicFrames)
        val public = RelayConnection("ws://127.0.0.1:${outside.port}", TransportModule.relay(routes.transport))
        val processor = EventProcessor(store, SignatureVerifier())
        processor.registerTap { public.send("unexpected hydration") }
        Dispatchers.setMain(Dispatchers.Unconfined)
        val vm = PrivateRoomViewModel(sender.pubkey, entries, routes, transport, processor, store,
            MutableStateFlow(SensitiveContentMode.BLUR)) { template, account ->
            assertEquals(sender.pubkey, account)
            signs.incrementAndGet()
            sender.signer.sign(template)
        }
        suspend fun until(done: () -> Boolean) = withTimeout(5_000) {
            while (!done()) delay(10)
        }
        val visiting = launch { vm.visit(target.url) }
        try {
            public.connect()
            public.awaitConnected()
            until { vm.status.value == RoomStatus.Online }
            vm.edit(RoomDraft("this room only"))
            vm.send()
            until { vm.pending?.retry != null && vm.access.value == RoomAccess.Required }
            assertEquals(1, signs.get())
            assertEquals(2, frames.size)
            vm.signIn()
            until { vm.access.value == RoomAccess.SignedIn && !vm.signingIn && frames.size >= 4 }
            assertEquals(4, frames.size)
            assertEquals(frames.first(), frames[3])
            assertTrue(frames[2].startsWith("""["AUTH","""))
            assertTrue(frames[2].contains("""["relay","${target.url}"]"""))
            assertTrue(frames[2].contains("""["challenge","tap-only"]"""))
            assertEquals("this room only", vm.editor.text)
            vm.retry()
            until { vm.pending == null && vm.cards.value.size == 1 }
            assertEquals(2, signs.get())
            if (cached) {
                assertEquals("photo.example", vm.cards.value.single().avatar?.url?.host)
                assertEquals(5, frames.size)
            } else {
                until { frames.size >= 6 }
                assertEquals(6, frames.size)
                assertEquals("""["REQ","room-profiles-1",{"kinds":[0],"authors":["${sender.pubkey}"],"limit":1}]""", frames[5])
            }
            assertEquals(frames[1], frames[4])
            assertTrue(publicFrames.isEmpty())
            assertEquals("/private/", peer.takeRequest().path)
            assertNull(store.getNostrEvent(vm.cards.value.single().row.id))
        } finally {
            visiting.cancelAndJoin()
            public.close()
            outside.shutdown()
            peer.shutdown()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun roomKeepsDraftAndSignatureThroughDroppedAckAndDoesNotRetryOnItsOwn() = runBlocking {
        direct()
        val frames = CopyOnWriteArrayList<String>()
        val signs = AtomicInteger()
        val attempts = AtomicInteger()
        val relay = server(frames) { socket ->
            when (attempts.incrementAndGet()) {
                1 -> { socket.close(1000, ""); null }
                2 -> false
                else -> true
            }
        }
        val dest = requireNotNull(PrivateRelayAddress.parse("127.0.0.1:${relay.port}"))
        entries.add(sender.pubkey, dest)
        val draft = RoomDraft("not for the public feed")
        entries.saveDraft(sender.pubkey, dest.url, draft)
        Dispatchers.setMain(Dispatchers.Unconfined)
        val vm = PrivateRoomViewModel(
            sender.pubkey, entries, routes, transport, EventProcessor(store, SignatureVerifier()), store,
            MutableStateFlow(SensitiveContentMode.BLUR),
        ) { template, account ->
            assertEquals(sender.pubkey, account)
            signs.incrementAndGet()
            sender.signer.sign(template)
        }
        suspend fun until(done: () -> Boolean) = withTimeout(5_000) {
            while (!done()) delay(10)
        }
        try {
            val before = workers()
            var visiting = launch { vm.visit(dest.url) }
            until { vm.status.value == RoomStatus.Online }
            assertEquals(draft, vm.editor)
            vm.send()
            until { vm.pending?.retry != null && vm.status.value == RoomStatus.Offline }
            val id = vm.pending!!.retry!!.id
            assertEquals(draft, entries.entries(sender.pubkey).first().single().draft)
            assertTrue(vm.cards.value.isEmpty())
            visiting.cancelAndJoin()
            visiting = launch { vm.visit(dest.url) }
            until { vm.status.value == RoomStatus.Online }
            assertEquals(1, attempts.get())
            vm.retry()
            until { vm.pending?.retry != null && attempts.get() == 2 }
            assertEquals(draft, vm.editor)
            vm.retry()
            until { vm.pending == null && !vm.saving && vm.cards.value.isNotEmpty() }
            assertEquals(id, vm.cards.value.single().row.id)
            assertNull(entries.entries(sender.pubkey).first().single().draft)
            assertEquals(RoomDraft(), vm.editor)
            assertEquals(1, signs.get())
            val writes = frames.filter { it.startsWith("""["EVENT"""") }
            assertEquals(3, writes.size)
            assertEquals(1, writes.distinct().size)
            val count = relay.requestCount
            vm.edit(RoomDraft("unsent"))
            assertTrue(vm.saveDraft(vm.editor))
            assertEquals(count, relay.requestCount)
            assertNull(store.getNostrEvent(id))
            visiting.cancelAndJoin()
            until { (workers() - before).isEmpty() }
            routes.select(NetworkRoute.Tor)
            val inactive = launch { vm.visit(dest.url) }
            until { vm.status.value == RoomStatus.RequiresDirect }
            vm.send()
            assertEquals(count, relay.requestCount)
            assertEquals(1, signs.get())
            inactive.cancelAndJoin()
        } finally {
            Dispatchers.resetMain()
            relay.shutdown()
        }
    }

    @Test fun onlyExactSavedEndpointCanOpenAndWorkerLifetimeIsBoundToOneVisit() = runBlocking {
        direct()
        val closed = CompletableDeferred<Int>()
        server(CopyOnWriteArrayList(), closed).use { relay ->
            val dest = requireNotNull(PrivateRelayAddress.parse("localhost:${relay.port}"))
            suspend fun connect() = transport.connection(sender.pubkey, dest, null)
            assertTrue(runCatching { connect() }.exceptionOrNull() is IOException)
            entries.add(sender.pubkey, dest)
            val removed = connect()
            entries.remove(sender.pubkey, dest.url)
            removed.connect()
            assertTrue(runCatching { removed.awaitConnected() }.isFailure)
            assertEquals(0, relay.requestCount)
            entries.add(sender.pubkey, dest)
            val before = workers()
            for (step in 0..2) {
                val conn = connect()
                conn.connect()
                conn.awaitConnected()
                val running = workers() - before
                assertEquals(3, running.size)
                assertTrue(running.all { it.isDaemon })
                when (step) {
                    0 -> conn.close()
                    1 -> routes.selectAccount("other")
                    2 -> routes.select(NetworkRoute.Tor)
                }
                withTimeout(3_000) { while ((workers() - before).isNotEmpty()) delay(10) }
                if (step == 0) {
                    assertEquals(1000, withTimeout(2_000) { closed.await() })
                    assertEquals(RelayState.DISCONNECTED, conn.state.value)
                }
                assertFalse(conn.send("""["REQ","late",{"kinds":[1]}]"""))
                if (step == 1) direct()
            }
            routes.state.first { it.phase == RoutePhase.Ready && it.route == NetworkRoute.Tor }
            assertTrue(runCatching { connect() }.exceptionOrNull() is IOException)
            assertEquals(3, relay.requestCount)
        }
    }

    @Test fun publicAndPrivateSocketsNeverCross() = runBlocking {
        direct()
        val publicFrames = CopyOnWriteArrayList<String>()
        val privateFrames = CopyOnWriteArrayList<String>()
        server(publicFrames).use { publicRelay -> server(privateFrames).use { privateRelay ->
            val dest = requireNotNull(PrivateRelayAddress.parse("ws://127.0.0.1:${privateRelay.port}"))
            entries.add(sender.pubkey, dest)
            val public = RelayConnection("ws://127.0.0.1:${publicRelay.port}", TransportModule.relay(routes.transport))
            public.connect()
            public.awaitConnected()
            val processor = EventProcessor(store, SignatureVerifier())
            processor.registerTap { public.send("unexpected public hydration") }
            val publicOnly = """["REQ","public",{"kinds":[0]}]"""
            assertTrue(public.send(publicOnly))
            withTimeout(2_000) { while(publicFrames.isEmpty()) delay(10) }
            assertTrue(privateFrames.isEmpty())
            val session = PrivateRoomSession(transport.connection(sender.pubkey, dest, null), processor)
            val ready = CompletableDeferred<Unit>()
            val events = kotlinx.coroutines.channels.Channel<String>(10)
            val notes = PrivateRoomNotes(sender.pubkey) { null }
            val reader = launch(Dispatchers.IO) {
                session.read({ ready.complete(Unit) }) { batch ->
                    notes.add(batch, null)
                    batch.forEach { events.trySend(it.id) }
                }
            }
            try {
                withTimeout(5_000) { ready.await() }
                suspend fun send(e: Event) {
                    assertTrue(session.send(e))
                    assertEquals(e.id, withTimeout(2_000) { events.receive() })
                }
                val post = sender.signer.sign(RoomDraft("local").template(101))
                send(post)
                val note = notes.cards().single()
                send(sender.signer.sign(RoomDraft("reply", note.row.roomReference(false)).template(102)))
                send(sender.signer.sign(RoomDraft("quote", note.row.roomReference(true)).template(103)))
                send(sender.signer.sign(checkNotNull(notes.action(post.id, false, 104))))
                send(sender.signer.sign(checkNotNull(notes.action(post.id, true, 105))))
                assertEquals(listOf(publicOnly), publicFrames)
                assertEquals(6, privateFrames.size)
                assertTrue(privateFrames.none { "private.invalid" in it || dest.url in it || it == publicOnly })
                assertNull(store.getNostrEvent(post.id))
            } finally {
                session.close()
                reader.cancelAndJoin()
                public.close()
            }
        } }
    }
}
