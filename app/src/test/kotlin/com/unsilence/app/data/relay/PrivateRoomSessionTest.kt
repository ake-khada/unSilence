package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.copySnapshotForTest
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.unsilence.app.ui.relays.PrivateRoomNotes
import com.unsilence.app.ui.relays.roomReference
import com.unsilence.app.ui.relays.template
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class PrivateRoomSessionTest {
    private val sender = ZapCryptoTestFixture().sender
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
    private val processor = EventProcessor(store, SignatureVerifier())
    private val peer = AdmissionSocket()
    private val public = AdmissionSocket()
    private val notes = PrivateRoomNotes(sender.pubkey) { null }

    private fun session(onAccess: (RoomAccess) -> Unit = {}): PrivateRoomSession {
        val factory = WebSocket.Factory { req, listener ->
            peer.listener = listener
            listener.onOpen(peer, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("OK").build())
            peer
        }
        return PrivateRoomSession(RelayConnection("wss://private.invalid", factory), processor, onAccess)
    }

    private fun receive(frame: String) = peer.listener.onMessage(peer, frame)
    private fun read(event: Event) = receive("""["EVENT","room",${toEventJson(event)}]""")

    @Test fun roomProfileUpdatesExistingAndLaterCardsWithoutEnteringPublicIdentityFields() = runTest {
        fun Event.local() = NostrJson.decodeFromString<EventDto>(toEventJson(this)).toNostrEvent("wss://private.invalid")
        val note = sender.signer.sign(RoomDraft("first").template(120)).local()
        val next = sender.signer.sign(RoomDraft("second").template(121)).local()
        suspend fun profile(time: Long, name: String) = sender.signer.sign(EventTemplate<Event>(
            time, 0, emptyArray(), """{"display_name":"$name","picture":"https://photo.example/a.gif","nip05":"a@example.org"}""",
        )).local()
        notes.add(listOf(note), null)
        assertNull(notes.cards().single().row.authorDisplayName)
        notes.add(listOf(profile(123, "Alice"), profile(122, "Old"), next), null)
        assertEquals(listOf("Alice", "Alice"), notes.cards().map { it.row.authorDisplayName })
        for (card in notes.cards()) {
            assertEquals("photo.example", card.avatar?.url?.host)
            assertNull(card.row.authorPicture)
            assertNull(card.row.authorNip05)
            assertTrue(card.media.isEmpty())
        }
    }

    @Test fun onlyMissingNoteAuthorsGoToTheRoomSocketAndOnlyTheirSignedProfilesCanReturn() = runTest {
        processor.setTestScope(backgroundScope)
        val publicConnection = public.connection()
        processor.registerTap { publicConnection.send("unexpected public hydration") }
        val member = ZapCryptoTestFixture().recipient
        val local = PrivateRoomNotes(sender.pubkey) {
            if (it == sender.pubkey) UserEntity(it, name = "Mira", picture = "https://cached.example/mira") else null
        }
        val room = session()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            room.read({}) { local.add(it, null) }
        }
        read(sender.signer.sign(RoomDraft("mine").template(120)))
        read(member.signer.sign(RoomDraft("first").template(121)))
        read(member.signer.sign(RoomDraft("second").template(122)))
        yield()
        assertEquals("cached.example", local.cards().last().avatar?.url?.host)
        repeat(2) { room.requestProfiles(local.missingAuthors()) }
        assertEquals(2, peer.sent.size)
        val sub = checkNotNull(extractSubscriptionIdFromRaw(peer.sent.last()))
        assertEquals("""["REQ","$sub",{"kinds":[0],"authors":["${member.pubkey}"],"limit":1}]""", peer.sent.last())
        val template = EventTemplate<Event>(127, 0, emptyArray(), """{"name":"Sam","picture":"https://photo.example/a.png"}""")
        val profile = member.signer.sign(template)
        val valid = """["EVENT","$sub",${toEventJson(profile)}]"""
        read(profile)
        receive(valid.replace("Sam", "Tampered"))
        receive("""["EVENT","$sub",${toEventJson(sender.signer.sign(template))}]""")
        yield()
        assertEquals(listOf(null, null, "Mira"), local.cards().map { it.row.authorName })
        receive(valid)
        receive("""["EOSE","$sub"]""")
        yield()
        assertEquals("""["CLOSE","$sub"]""", peer.sent.last())
        val newer = member.signer.sign(EventTemplate<Event>(128, 0, emptyArray(), """{"name":"Late"}"""))
        receive("""["EVENT","$sub",${toEventJson(newer)}]""")
        read(member.signer.sign(RoomDraft("after completion").template(144)))
        yield()
        assertEquals(listOf("Sam", "Sam", "Sam", "Mira"), local.cards().map { it.row.authorName })
        assertTrue(local.missingAuthors().none())
        assertTrue(public.sent.isEmpty())
        assertNull(store.getUserEntity(member.pubkey))
        assertNull(store.getNostrEvent(profile.id))
        room.close()
        reader.join()
        publicConnection.close()
    }

    @Test fun profileLookupIsBoundedAndRefusalLeavesTheTimelineOpen() = runTest {
        val room = session()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}) { notes.add(it, null) } }
        val authors = (0..110).map { it.toString(16).padStart(64, '0') }
        room.requestProfiles(authors.asSequence())
        val sub = checkNotNull(extractSubscriptionIdFromRaw(peer.sent.last()))
        assertTrue(peer.sent.last().contains(authors[99]))
        assertFalse(peer.sent.last().contains(authors[100]))
        receive("""["CLOSED","$sub","restricted: profiles unavailable"]""")
        read(sender.signer.sign(RoomDraft("hello").template(120)))
        yield()
        assertEquals("hello", notes.cards().single().row.content)
        room.requestProfiles(authors.asSequence())
        assertEquals(2, peer.sent.size)
        room.close()
        reader.join()
    }

    @Test fun loginWaitsForChallengeAndTapAndResubscribesOnlyAfterMatchingAcceptance() = runTest {
        var access = RoomAccess.Open
        val room = session { access = it }
        val address = requireNotNull(PrivateRelayAddress.parse("umbrel:4848/room/"))
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}) { error("AUTH in timeline") } }
        val read = peer.sent.single()
        receive("""["CLOSED","room","auth-required: members only"]""")
        receive("""["AUTH",123]""")
        receive("""["AUTH","${"a".repeat(1025)}"]""")
        yield()
        assertNull(room.challenge)
        assertEquals(RoomAccess.WaitingForChallenge, access)
        receive("""["AUTH","new"]""")
        yield()
        assertEquals(RoomAccess.Required, access)
        assertEquals(listOf(read), peer.sent)
        val prompt = checkNotNull(room.challenge)
        val login = async(start = CoroutineStart.UNDISPATCHED) {
            room.signIn(prompt, address, sender.pubkey) { sender.signer.sign(it) }
        }
        val proof = peer.sent.last()
        assertTrue(proof.startsWith("""["AUTH","""))
        assertTrue(proof.contains(""""kind":22242"""))
        assertTrue(proof.contains("""["relay","${address.url}"]"""))
        assertTrue(proof.contains("""["challenge","new"]"""))
        val id = checkNotNull(extractEventIdFromRaw(proof))
        receive("""["OK","other",true,""]""")
        receive("""["OK","$id","true",""]""")
        yield()
        assertFalse(login.isCompleted)
        assertEquals(listOf(read, proof), peer.sent)
        receive("""["OK","$id",true,""]""")
        assertTrue(login.await())
        assertEquals(RoomAccess.SignedIn, access)
        assertEquals(listOf(read, proof, read), peer.sent)
        assertNull(store.getNostrEvent(id))
        assertFalse(room.signIn(prompt, address, sender.pubkey) { error("Consent reused") })
        receive("""["CLOSED","room","blocked: owner only"]""")
        reader.join()
    }

    @Test fun changedChallengeRefusedProofAndThreeClosuresNeverTriggerAutomaticSigning() = runTest {
        var access = RoomAccess.Open
        val room = session { access = it }
        val address = requireNotNull(PrivateRelayAddress.parse("127.0.0.1:4869"))
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}, {}) }
        receive("""["AUTH","earlier"]""")
        yield()
        assertEquals(RoomAccess.Offered, access)
        val earlier = checkNotNull(room.challenge)
        assertFalse(room.signIn(earlier, address, sender.pubkey) {
            receive("""["AUTH","latest"]""")
            yield()
            sender.signer.sign(it)
        })
        assertEquals(1, peer.sent.size)
        val latest = checkNotNull(room.challenge)
        assertFalse(room.signIn(latest, address, "another account") { sender.signer.sign(it) })
        assertEquals(1, peer.sent.size)
        val login = async(start = CoroutineStart.UNDISPATCHED) {
            room.signIn(latest, address, sender.pubkey) { sender.signer.sign(it) }
        }
        assertTrue(peer.sent.last().contains("""["relay","${address.url}/"]"""))
        val id = checkNotNull(extractEventIdFromRaw(peer.sent.last()))
        receive("""["OK","$id",false,"invalid relay"]""")
        assertFalse(login.await())
        assertEquals("invalid relay", room.refusal)
        assertEquals(RoomAccess.Offered, access)
        repeat(3) { receive("""["CLOSED","room","auth-required: restricted"]""") }
        reader.join()
        assertNull(room.challenge)
        assertEquals(RoomAccess.Denied, access)
        assertEquals(2, peer.sent.size)
    }

    @Test fun noPreOpenQueueAndNoSendAfterLocalClose() = runTest {
        val room = session()
        val event = sender.signer.sign(RoomDraft("local").template(120))
        assertFalse(room.send(event))
        assertTrue(peer.sent.isEmpty())
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}, {}) }
        assertEquals(1, peer.sent.size)
        room.close()
        reader.join()
        assertFalse(room.send(event))
        assertEquals(1, peer.sent.size)
    }

    @Test fun roomHonorsTheSameExpiryAndBroadcastExclusionsAsPublicIngestion() = runTest {
        val room = session()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}) { notes.add(it, null) } }
        read(sender.signer.sign(EventTemplate<Event>(120, 1, arrayOf(arrayOf("expiration", "121")), "past")))
        read(sender.signer.sign(RoomDraft("xitchat-broadcast-v1-sample").template(120)))
        read(sender.signer.sign(RoomDraft("{normal prose}").template(120)))
        yield()
        assertEquals("{normal prose}", notes.cards().single().row.content)
        room.close()
        reader.join()
    }

    @Test fun roomSubscriptionAndActionsStayOutOfPublicTapsAndSnapshot() = runTest {
        processor.setTestScope(backgroundScope)
        val publicConnection = public.connection()
        processor.registerTap { publicConnection.send("unexpected public hydration") }
        val room = session()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            room.read({}) { notes.add(it, null) }
        }
        assertEquals(1, peer.sent.size)
        val note = sender.signer.sign(RoomDraft("local text https://image.example/a.jpg").template(120))
        val json = toEventJson(note)
        receive("""["EVENT","unrelated",$json]""")
        receive("""["EVENT","room",${json.replace("local text", "tampered")}]""")
        yield()
        assertTrue(notes.cards().isEmpty())
        read(note)
        yield()
        val card = notes.cards().single()
        assertTrue(card.model.segments.single() is Segment.Text)
        assertTrue(card.model.media.images.isEmpty())
        assertNull(card.model.media.ogCandidate)
        assertEquals("", card.row.relayUrl)
        val results = mutableListOf(note)
        suspend fun publish(event: Event) {
            val result = async(start = CoroutineStart.UNDISPATCHED) { room.send(event) }
            assertEquals("""["EVENT",${toEventJson(event)}]""", peer.sent.last())
            receive("""["OK","${event.id}",true,""]""")
            assertTrue(result.await())
            results.add(event)
        }
        publish(sender.signer.sign(RoomDraft("reply", card.row.roomReference(false)).template(121)))
        publish(sender.signer.sign(RoomDraft("quote", card.row.roomReference(true)).template(122)))
        val reply = notes.cards().single { it.row.content == "reply" }
        assertTrue(reply.context.orEmpty().startsWith("Replying to ${sender.pubkey.take(8)}"))
        publish(sender.signer.sign(checkNotNull(notes.action(note.id, boost = false, now = 123))))
        publish(sender.signer.sign(checkNotNull(notes.action(note.id, boost = true, now = 124))))
        val updated = notes.cards().single { it.row.id == note.id }
        assertEquals(1, updated.row.replyCount)
        assertTrue(updated.reacted)
        assertTrue(updated.boosted)
        publish(sender.signer.sign(checkNotNull(notes.action(note.id, boost = false, now = 125))))
        publish(sender.signer.sign(checkNotNull(notes.action(note.id, boost = true, now = 126))))
        val undone = notes.cards().single { it.row.id == note.id }
        assertFalse(undone.reacted)
        assertFalse(undone.boosted)
        assertTrue(peer.sent.none { "private.invalid" in it })
        assertEquals(7, peer.sent.size)
        assertEquals(emptyList<String>(), public.sent)
        val bytes = ByteArrayOutputStream()
        store.copySnapshotForTest(DataOutputStream(bytes))
        val snapshot = bytes.toString(Charsets.ISO_8859_1.name())
        assertFalse(snapshot.contains("local text"))
        assertFalse(snapshot.contains(sender.pubkey))
        results.forEach {
            assertNull(store.getNostrEvent(it.id))
            assertFalse(snapshot.contains(it.id))
        }
        room.close()
        reader.join()
        publicConnection.close()
    }

    @Test fun onlyMatchingAcceptanceConfirmsAndRetryReusesTheSameSignedEvent() = runTest {
        processor.setTestScope(backgroundScope)
        val room = session()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { room.read({}) { notes.add(it, null) } }
        val event = sender.signer.sign(RoomDraft("private note").template(100))
        val send = async(start = CoroutineStart.UNDISPATCHED) { room.send(event) }
        val frame = peer.sent.last()
        read(event)
        receive("""["OK","unrelated",true,""]""")
        receive("""["OK","${event.id}","true",""]""")
        yield()
        assertFalse(send.isCompleted)
        assertTrue(notes.cards().isEmpty())
        receive("""["OK","${event.id}",false,"refused"]""")
        assertFalse(send.await())
        assertFalse(room.send(event, 100))
        val retry = async(start = CoroutineStart.UNDISPATCHED) { room.send(event) }
        receive("""["OK","${event.id}",true,""]""")
        assertTrue(retry.await())
        assertEquals(listOf(frame, frame, frame), peer.sent.drop(1))
        assertEquals(event.id, notes.cards().single().row.id)
        val inFlight = async(start = CoroutineStart.UNDISPATCHED) { room.send(event) }
        room.close()
        assertFalse(inFlight.await())
        assertFalse(room.send(event))
        reader.join()
    }
}
