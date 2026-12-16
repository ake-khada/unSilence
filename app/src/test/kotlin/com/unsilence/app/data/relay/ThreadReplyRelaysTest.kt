package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.memory.MemoryEventStore
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealedRumorEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.int
import org.junit.Test

class ThreadReplyRelaysTest {
    private val sender = NostrSignerSync(KeyPair())
    private val viewer = NostrSignerSync(KeyPair())
    private val now = System.currentTimeMillis() / 1000
    private val body = "Confidential text"
    private val inbox = "wss://inbox.example"
    private val peer = AdmissionSocket()
    private val conn = peer.connection("wss://private.invalid")
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
    private val processor = EventProcessor(store, SignatureVerifier())
    private val parent = viewer.sign<Event>(now - 100, 1, emptyArray(), "Hello").local()
    private val audience = requireNotNull(privateReplyAudience(parent))
    private val packets = sealThreadReply(sender, audience, body, now)

    private fun Event.local() = NostrJson.decodeFromString<EventDto>(toEventJson(this)).toNostrEvent(inbox)
    private fun receive(frame: String) = peer.listener.onMessage(peer, frame)
    private fun sub() = NostrJson.parseToJsonElement(peer.sent.last()).jsonArray[1].jsonPrimitive.content
    private fun wrap(id: String, e: Event) = receive("""["EVENT","$id",${toEventJson(e)}]""")

    // Terminate a real live read after its first page to exercise the same control and AUTH handling.
    private suspend fun readPage(
        signer: ReplySigner, budget: InboxBudget, active: () -> Boolean = { true },
    ): Boolean {
        var complete = false
        conn.readWraps(processor, signer, budget, inbox, onLive = { partial ->
            complete = !partial
            receive("""["CLOSED","${sub()}","fixture done"]""")
        }, active = active)
        return complete
    }

    @Test fun onlyNewestSignedInboxListIsEligibleNoPublicRelayFallback() {
        val lists = InboxList(viewer.pubKey)
        val tags = arrayOf(arrayOf("r", "wss://write.example", "write"), arrayOf("r", inbox, "read"))
        lists.accept(viewer.sign<Event>(now, 10002, tags, "").local())
        assertTrue(lists.addresses(emptySet()).isEmpty())
        assertTrue(lists.addresses(setOf("wss://unrelated.example")).isEmpty())
        fun declaration(time: Long, vararg urls: String) =
            viewer.sign<Event>(time, 10050, urls.map { arrayOf("relay", it) }.toTypedArray(), "").local()
        val alternate = "wss://alternate.example"
        val onion = "a".repeat(54) + "yd.onion"
        lists.accept(declaration(now, alternate, "$alternate/", "ws://localhost", "wss://10.0.0.1",
            "ws://$onion", "wss://$onion", "ws://relay.example"))
        lists.accept(declaration(now - 1, inbox))
        lists.accept(declaration(now + 2, inbox).copy(pubkey = sender.pubKey))
        lists.accept(declaration(Long.MAX_VALUE, inbox))
        assertEquals(listOf(alternate), lists.addresses(emptySet()))
        assertTrue(lists.addresses(setOf(alternate)).isEmpty())
        lists.accept(declaration(now + 1))
        assertTrue(lists.addresses(emptySet()).isEmpty())
        lists.accept(declaration(now + 2, *(1..8).map { "wss://r$it.example" }.toTypedArray()))
        assertEquals(3, lists.addresses(emptySet()).size)
        val all = (1..8).map { "wss://r$it.example" }
        assertEquals(all, lists.listed())
        assertEquals(all.drop(2).take(3), lists.addresses(all.take(2).toSet()))
        assertEquals(all, lists.listed())
    }

    @Test fun discoveryVerifiesSignatureAndBypassesPublicDedupAndProfileCaches() = runTest {
        val id = INBOX_SUB_PREFIX + "list"
        val filter = NostrFilter(kinds = listOf(10050), authors = listOf(viewer.pubKey), limit = 1)
        assertTrue(conn.send(threadRequest(id, filter)))
        val accepted = mutableListOf<String>()
        val tap = RelayMessageTap {
            if (it is RelayTapMessage.VerifiedEvent && it.subscriptionId == id) accepted.add(it.event.id)
        }
        processor.registerTap(tap)
        try {
            val meta = viewer.sign<Event>(now, 10050, arrayOf(arrayOf("relay", inbox)), "")
            val raw = """["EVENT","$id",${toEventJson(meta)}]"""
            assertFalse(processor.process(raw.replace("inbox.", "other."), conn))
            assertTrue(processor.process(raw, conn))
            assertEquals(listOf(meta.id), accepted)
            assertFalse(meta.id in processor.seenIds.keys)
            assertNull(store.getNostrEvent(meta.id))
            assertTrue(store.readRelaysFor(viewer.pubKey).isEmpty())
        } finally {
            processor.unregisterTap(tap)
        }
    }

    @Test fun oneConnectionPerDestinationRetrySkipsAcceptedLegAndIgnoresChallenges() = runTest {
        val copies = PendingCopies(sender.pubKey, packets, listOf(inbox), listOf(inbox, "wss://mine.example"))
        val plan = copies.remaining()
        assertEquals(2, plan.size)
        assertEquals(listOf(packets.recipient, packets.sender), plan[inbox])
        assertEquals(listOf(packets.sender), plan["wss://mine.example"])
        receive("""["AUTH","no"]""")
        receive("""["OK","${parent.id}",true,""]""")
        receive("""["OK","${packets.recipient.id}",true,""]""")
        receive("""["OK","${packets.sender.id}",false,""]""")
        conn.deliverWraps(inbox, plan.getValue(inbox), { true }, onResult = copies::acknowledge)
        assertTrue(copies.recipientAccepted)
        assertFalse(copies.senderAccepted)
        assertEquals(2, peer.sent.size)
        assertTrue(peer.sent.all { it.startsWith("[\"EVENT\"") && body !in it && parent.id !in it })
        val retry = copies.remaining().getValue(inbox)
        receive("""["OK","${packets.sender.id}",true,""]""")
        conn.deliverWraps(inbox, retry, { true }, onResult = copies::acknowledge)
        assertEquals(peer.sent[1], peer.sent.last())
        assertTrue(copies.complete)
        assertTrue(copies.remaining().isEmpty())
    }

    @Test fun malformedOkCannotConsumeTheRealAcknowledgement() = runTest {
        val accepted = mutableListOf<String>()
        receive("""["OK","${packets.sender.id}","true",""]""")
        receive("""["OK","${packets.sender.id}",true,""]""")
        conn.deliverWraps(inbox, listOf(packets.sender), { true }) { id, result ->
            assertEquals(InboxWrite.Accepted, result)
            accepted.add(id)
        }
        assertEquals(listOf(packets.sender.id), accepted)
    }

    private fun shared() = PendingCopies(sender.pubKey, packets, listOf(inbox), listOf(inbox))

    @Test fun sharedInboxNeedsOnlyOneOptedInProofBeforeEitherCopy() = runTest {
        val copies = shared()
        val auth = InboxWriteAuth(copies, setOf(inbox), LocalReplySigner(sender))
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { true }, auth, copies::acknowledge)
        }
        assertTrue(peer.sent.isEmpty())
        receive("""["NOTICE","hello"]""")
        receive("""["AUTH","this connection"]""")
        yield()
        val command = NostrJson.parseToJsonElement(peer.sent.single()).jsonArray
        assertEquals("AUTH", command[0].jsonPrimitive.content)
        val proof = NostrJson.decodeFromString<EventDto>(command[1].toString())
        assertTrue(proof.hasValidCanonicalSignature())
        assertEquals(sender.pubKey, proof.pubkey)
        assertEquals(22242, proof.kind)
        assertEquals(setOf(listOf("relay", "$inbox/"), listOf("challenge", "this connection")), proof.tags.toSet())
        assertEquals("", proof.content)
        receive("""["OK","${packets.sender.id}",true,""]""")
        yield()
        assertEquals(1, peer.sent.size)
        assertFalse(copies.senderAccepted)
        receive("""["OK","${proof.id}",true,""]""")
        yield()
        assertEquals(listOf(packets.recipient, packets.sender).map { """["EVENT",${toEventJson(it)}]""" }, peer.sent.drop(1))
        assertFalse(copies.recipientAccepted || copies.senderAccepted)
        receive("""["AUTH","do not sign again"]""")
        receive("""["OK","${packets.sender.id}",true,""]""")
        receive("""["OK","${packets.recipient.id}",true,""]""")
        sending.await()
        assertTrue(copies.complete)
        assertEquals(3, peer.sent.size)
    }

    @Test fun recipientOnlyAndUnselectedOwnInboxesCannotPromptAProof() = runTest {
        val mine = "wss://mine.example"
        val other = "wss://mine.example/other"
        val copies = PendingCopies(sender.pubKey, packets, listOf(other), listOf(mine, inbox))
        val auth = InboxWriteAuth(copies, setOf(mine, other), LocalReplySigner(sender))
        assertEquals(setOf(mine), auth.relays)
        for (url in listOf(other, inbox)) {
            val wraps = copies.remaining().getValue(url)
            receive("""["AUTH","temptation"]""")
            receive("""["OK","${wraps.single().id}",false,"auth-required: sign in"]""")
            conn.deliverWraps(url, wraps, { true }, auth, copies::acknowledge)
        }
        assertEquals(2, peer.sent.size)
        assertTrue(peer.sent.all { it.startsWith("[\"EVENT\"") })
        assertEquals(InboxWrite.AuthRequired, copies.failure)
        assertEquals(3, copies.remaining().size)
    }

    @Test fun amberSharedInboxNeedsOneApprovedProofAndNoSecondSignatureOnPartialAcceptance() = runTest {
        val amber = DisposableAmber(sender)
        val copies = shared()
        suspend fun deliver(selected: Set<String>) {
            val auth = InboxWriteAuth(copies, selected, amber.signer)
            conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { true }, auth, copies::acknowledge)
        }
        receive("""["AUTH","one"]""")
        val sending = async(start = CoroutineStart.UNDISPATCHED) { deliver(setOf(inbox)) }
        val proof = NostrJson.decodeFromString<EventDto>(NostrJson.parseToJsonElement(peer.sent.single()).jsonArray[1].toString())
        assertEquals(22242, proof.kind)
        assertTrue(proof.hasValidCanonicalSignature())
        assertTrue(listOf("challenge", "one") in proof.tags)
        assertTrue(listOf("relay", "$inbox/") in proof.tags)
        receive("""["OK","${proof.id}",true,""]""")
        yield()
        assertEquals(3, peer.sent.size)
        receive("""["OK","${packets.sender.id}",true,""]""")
        receive("""["OK","${packets.recipient.id}",false,"restricted: reject"]""")
        sending.await()
        assertTrue(copies.senderAccepted && !copies.recipientAccepted)
        receive("""["AUTH","next"]""")
        receive("""["OK","${packets.recipient.id}",true,""]""")
        deliver(emptySet())
        assertTrue(copies.complete)
        assertEquals(1, amber.calls.size)
        assertEquals("""["EVENT",${toEventJson(packets.recipient)}]""", peer.sent.last())
    }

    @Test fun amberProofDoesNotOutliveItsChallengeOrConnection() = runTest {
        for (closed in listOf(false, true)) {
            val amber = DisposableAmber(sender)
            val copies = shared()
            amber.transform = { response ->
                if (closed) conn.close() else receive("""["AUTH","replacement"]""")
                response
            }
            receive("""["AUTH","old"]""")
            val auth = InboxWriteAuth(copies, setOf(inbox), amber.signer)
            conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { true }, auth, copies::acknowledge)
            assertEquals(1, amber.calls.size)
            assertTrue(peer.sent.isEmpty())
            assertEquals(InboxWrite.AuthFailed, copies.failure)
        }
    }

    @Test fun amberRefusalLeavesOtherCopiesAccountedForAndDoesNotAskTwice() = runTest {
        val mine = "wss://other.invalid"
        val theirs = "wss://theirs.invalid"
        val copies = PendingCopies(sender.pubKey, packets, listOf(theirs), listOf(mine, inbox))
        val signer = DisposableAmber(sender).apply { transform = { null } }
        val auth = InboxWriteAuth(copies, setOf(mine, inbox, theirs), signer.signer)
        for (url in listOf(mine, inbox)) {
            receive("""["AUTH","one"]""")
            conn.deliverWraps(url, listOf(packets.sender), { true }, auth, copies::acknowledge)
        }
        assertTrue(peer.sent.isEmpty())
        assertEquals(1, signer.calls.size)
        receive("""["AUTH","recipient only"]""")
        receive("""["OK","${packets.recipient.id}",true,""]""")
        conn.deliverWraps(theirs, listOf(packets.recipient), { true }, auth, copies::acknowledge)
        assertEquals(1, signer.calls.size)
        assertEquals(InboxWrite.AmberUnavailable, copies.failure)
        assertTrue(copies.recipientAccepted)
        assertFalse(copies.senderAccepted)
        assertFalse(copies.remaining().containsKey(theirs))
    }

    @Test fun missingChallengeWrongOwnerAndInvalidChallengesNeverSend() = runTest {
        val copies = shared()
        suspend fun attempt(signer: NostrSignerSync?) {
            val auth = InboxWriteAuth(copies, setOf(inbox), signer?.let(::LocalReplySigner))
            copies.beginAttempt()
            conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { true }, auth, copies::acknowledge)
            assertEquals(InboxWrite.AuthFailed, copies.failure)
            assertTrue(peer.sent.isEmpty())
        }
        attempt(null)
        attempt(viewer)
        attempt(sender) // No challenge within the bounded wait.
        for (challenge in listOf("""["AUTH",""]""", """["AUTH","x",1]""", """["AUTH","${"x".repeat(1025)}"]""")) {
            receive(challenge)
            attempt(sender)
        }
        repeat(8) { receive("malformed") }
        receive("""["AUTH","over budget"]""")
        attempt(sender)
    }

    @Test fun refusedStaleOrReplacedProofNeverPublishesOrSignsAgain() = runTest {
        for (failure in listOf("denied", "replaced", "wrong type", "timeout", "session changed", "late denial")) {
            peer.sent.clear()
            var active = true
            val copies = shared()
            val auth = InboxWriteAuth(copies, setOf(inbox), LocalReplySigner(sender))
            receive("""["AUTH","one"]""")
            val sending = async(start = CoroutineStart.UNDISPATCHED) {
                conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { active }, auth, copies::acknowledge)
            }
            val proof = NostrJson.parseToJsonElement(peer.sent.single()).jsonArray[1].jsonObject
            val id = proof.getValue("id").jsonPrimitive.content
            when (failure) {
                "denied" -> receive("""["OK","$id",false,"restricted: no"]""")
                "replaced" -> receive("""["AUTH","two"]""")
                "wrong type" -> receive("""["OK","$id","true",""]""")
                "session changed", "late denial" -> {
                    active = false
                    receive("""["OK","$id",${failure == "session changed"},""]""")
                }
            }
            sending.await()
            assertEquals(1, peer.sent.size)
            assertFalse(copies.senderAccepted || copies.recipientAccepted)
            if (active) assertEquals(InboxWrite.AuthFailed, copies.failure) else assertNull(copies.failure)
        }
    }

    @Test fun optionalOkParameterStillReportsTheRefusalWithoutRetry() = runTest {
        val copies = shared()
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            conn.deliverWraps(inbox, listOf(packets.sender), { true }, onResult = copies::acknowledge)
        }
        receive("""["OK","${packets.sender.id}",true]""")
        receive("""["OK","${packets.sender.id}",false,"rate-limited: wait","2500"]""")
        conn.close()
        sending.await()
        assertEquals(InboxWrite.Rejected, copies.failure)
        assertFalse(copies.senderAccepted)
        assertEquals(1, peer.sent.size)
    }

    @Test fun onlyMatchingWriteRejectionsAreClassifiedAndNeverResent() = runTest {
        for ((reason, failure) in listOf("auth-required: x" to InboxWrite.AuthRequired,
            "restricted: x" to InboxWrite.Restricted, "other" to InboxWrite.Rejected)) {
            peer.sent.clear()
            val copies = shared()
            receive("""["OK","${parent.id}",false,"auth-required: irrelevant"]""")
            receive("""["OK","${packets.sender.id}",false,"$reason"]""")
            receive("""["OK","${packets.recipient.id}",true,""]""")
            conn.deliverWraps(inbox, copies.remaining().getValue(inbox), { true }, onResult = copies::acknowledge)
            assertEquals(failure, copies.failure)
            assertEquals(listOf(packets.sender), copies.remaining().getValue(inbox))
            assertEquals(2, peer.sent.size)
        }
    }

    @Test fun foregroundReadsDeduplicateAndDoNotTouchPublicState() = runTest {
        val replies = mutableListOf<ThreadRumor>()
        val budget = InboxBudget { replies.add(it) }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), budget)
        }
        val id = sub()
        assertFalse(peer.sent.single().contains(parent.id))
        assertFalse(peer.sent.single().contains(sender.pubKey))
        assertTrue(peer.sent.single().contains(viewer.pubKey))
        val other = sealThreadReply(sender, audience, "Other", now).recipient
        wrap(id, other)
        wrap(id, other)
        wrap("unrequested", packets.recipient)
        wrap(id, packets.sender)
        val invalid = toEventJson(packets.recipient).replace(packets.recipient.sig, "00".repeat(64))
        receive("""["EVENT","$id",$invalid]""")
        yield()
        assertFalse(result.isCompleted)
        wrap(id, packets.recipient)
        wrap(id, sealThreadReply(sender, audience, body, now).recipient)
        receive("""["EOSE","$id"]""")
        assertTrue(result.await())
        // Distinct gift wraps of one rumor are deduplicated at the shared UI buffer.
        assertEquals(listOf("Other", body, body), replies.map { it.content })
        assertEquals(replies[1].id, replies[2].id)
        assertFalse(budget.first(other.id))
        assertFalse(budget.first(packets.recipient.id))
        assertTrue(processor.seenIds.isEmpty())
        assertNull(store.getNostrEvent(packets.recipient.id))
        assertEquals(1, peer.sent.size)
    }

    @Test fun oneReadAuthenticationForOwnerOnlyInEitherChallengeOrder() = runTest {
        for (closedFirst in listOf(true, false)) {
            peer.sent.clear()
            val replies = mutableListOf<ThreadRumor>()
            val budget = InboxBudget { replies.add(it) }
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                readPage(LocalReplySigner(viewer), budget)
            }
            val id = sub()
            val close = """["CLOSED","$id","auth-required: restricted"]"""
            val auth = """["AUTH","verify"]"""
            receive(if (closedFirst) close else auth)
            yield()
            assertEquals(1, peer.sent.size)
            receive(if (closedFirst) auth else close)
            yield()
            val command = NostrJson.parseToJsonElement(peer.sent.last()).jsonArray
            assertEquals("AUTH", command[0].jsonPrimitive.content)
            val proof = NostrJson.decodeFromString<EventDto>(command[1].toString())
            assertEquals(viewer.pubKey, proof.pubkey)
            assertTrue(proof.hasValidCanonicalSignature())
            assertEquals(22242, proof.kind)
            assertTrue(listOf("relay", "$inbox/") in proof.tags)
            receive("""["OK","${parent.id}",true,""]""")
            yield()
            assertEquals(2, peer.sent.size)
            receive("""["OK","${proof.id}",true,""]""")
            yield()
            assertEquals(3, peer.sent.size)
            assertNotEquals(id, sub())
            wrap(sub(), packets.recipient)
            receive("""["EOSE","${sub()}"]""")
            assertTrue(result.await())
            assertEquals(body, replies.single().content)
        }
    }

    @Test fun amberClosesTheOriginalSubscriptionBeforeAuthenticatedLiveReading() = runTest {
        val amber = DisposableAmber(viewer)
        val replies = mutableListOf<ThreadRumor>()
        val page = InboxBudget(16) { replies.add(it) }
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            conn.readWraps(processor, amber.signer, page, inbox, onLive = { assertFalse(it) }) { true }
        }
        val first = sub()
        receive("""["AUTH","this challenge"]""")
        receive("""["EOSE","$first"]""")
        yield()
        assertEquals("""["CLOSE","$first"]""", peer.sent[1])
        assertNull(conn.requests.request(first))
        val proof = NostrJson.decodeFromString<EventDto>(NostrJson.parseToJsonElement(peer.sent[2]).jsonArray[1].toString())
        assertTrue(proof.hasValidCanonicalSignature())
        assertEquals(22242, proof.kind)
        assertTrue(listOf("relay", "$inbox/") in proof.tags)
        assertTrue(listOf("challenge", "this challenge") in proof.tags)
        receive("""["OK","${proof.id}",true,""]""")
        yield()
        val second = sub()
        assertNotEquals(first, second)
        receive("""["EOSE","$second"]""")
        val incoming = sealThreadReply(sender, audience, "live", System.currentTimeMillis() / 1000).recipient
        wrap(first, incoming)
        yield()
        assertTrue(replies.isEmpty())
        wrap(second, incoming)
        yield()
        assertEquals("live", replies.single().content)
        assertEquals(3, amber.calls.size)
        assertEquals(4, peer.sent.size)
        read.cancel()
        read.join()
    }

    @Test fun liveSubscriptionStaysOpenPastEoseAndSkipsSeenWrapsAndForeignEvents() = runTest {
        val amber = DisposableAmber(viewer)
        val rows = mutableListOf<ThreadRumor>()
        val page = InboxBudget(16) { rows.add(it) }
        val time = System.currentTimeMillis() / 1000
        val initial = sealThreadReply(sender, audience, "First", time).recipient
        val incoming = sealThreadReply(sender, audience, "Later", time).recipient
        val status = mutableListOf<Boolean>()
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            conn.readWraps(processor, amber.signer, page, inbox, onLive = { status += it }) { true }
        }
        val id = sub()
        val request = peer.sent.single()
        assertTrue(viewer.pubKey in request)
        assertFalse(parent.id in request || sender.pubKey in request || "until" in request)
        val filter = NostrJson.parseToJsonElement(request).jsonArray[2].jsonObject
        val since = filter.getValue("since").jsonPrimitive.long
        assertEquals(0L, since % 86_400L)
        assertTrue(time - since in 7 * 86_400L..8 * 86_400L)
        assertEquals(16, filter.getValue("limit").jsonPrimitive.int)
        // An older signed packet must be rejected before either of the two Amber decryptions.
        wrap(id, sealThreadReply(sender, audience, "outside the window", time - 9 * 86_400L).recipient)
        wrap(id, initial)
        receive("""["EOSE","$id"]""")
        yield()
        assertEquals(listOf(false), status)
        assertEquals(listOf("First"), rows.map { it.content })
        assertFalse(read.isCompleted)
        wrap(id, initial)
        wrap("unrequested", incoming)
        wrap(id, incoming)
        yield()
        assertEquals(listOf("First", "Later"), rows.map { it.content })
        assertEquals(4, amber.calls.size)
        assertTrue(processor.seenIds.isEmpty())
        assertNull(store.getNostrEvent(incoming.id))
        assertTrue(rows.all { store.getNostrEvent(it.id) == null })
        assertEquals(1, peer.sent.size)
        read.cancel()
        read.join()
    }

    @Test fun foregroundReplayReopensRepliesButSkipsOrdinaryMessagesWithoutAnotherAmberCall() = runTest {
        val amber = DisposableAmber(viewer)
        val ordinary = sender.sign<Event>(now, 14, arrayOf(arrayOf("p", viewer.pubKey)), "not a reply")
        val seal = SealedRumorEvent.create(ordinary, viewer.pubKey, NostrSignerInternal(sender.keyPair))
        val chat = GiftWrapEvent.create(seal, viewer.pubKey).local()
        val skipped = SkippedWraps()
        repeat(2) {
            val rows = mutableListOf<ThreadRumor>()
            val page = InboxBudget(16, skipped = skipped) { rows.add(it) }
            page.collect(amber.signer, chat)
            page.collect(amber.signer, packets.recipient.local())
            assertEquals(body, rows.single().content)
            assertTrue(chat.id in skipped)
            assertFalse(packets.recipient.id in skipped)
            assertEquals(if (it == 0) 4 else 6, amber.calls.size)
        }
        repeat(96) { skipped.remember(it.toString()) }
        assertFalse(chat.id in skipped)
    }

    @Test fun liveBudgetUsesSeparateBurstLimitAndDeduplicatesAcrossTheBoundary() = runTest {
        var clock = 0L
        val page = InboxBudget(2, { clock }) { fail() }
        assertTrue(page.first("a"))
        assertTrue(page.first("b"))
        assertTrue(page.exhausted)
        assertTrue(page.admit("EOSE"))
        assertTrue(page.admit("next", live = true))
        assertFalse(page.first("a", live = true))
        assertTrue(page.first("c", live = true))
        assertTrue(page.first("d", live = true))
        assertTrue(page.liveLimitReached)
        assertFalse(page.first("e", live = true))
        clock += 60_000_000_000L
        assertTrue(page.admit("later", live = true))
        assertFalse(page.liveLimitReached)
        assertFalse(page.first("d", live = true))
        assertTrue(page.first("e", live = true))
    }

    @Test fun refusalStopsTheAmberBatchAndOnlyMySignedListAllowsWriteAuthentication() = runTest {
        val amber = DisposableAmber(viewer)
        amber.transform = { null }
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { readPage(amber.signer, InboxBudget(16) { fail() }) }
        }
        val id = sub()
        wrap(id, packets.recipient)
        wrap(id, sealThreadReply(sender, audience, "another", now).recipient)
        receive("""["EOSE","$id"]""")
        assertTrue(read.await().exceptionOrNull() is AmberReplyUnavailable)
        assertEquals(1, amber.calls.size)
        val onlyTheirs = "wss://other.invalid"
        val copies = PendingCopies(sender.pubKey, packets, listOf(onlyTheirs), listOf(inbox))
        val mine = DisposableAmber(sender)
        assertTrue(InboxWriteAuth(copies, setOf(onlyTheirs), mine.signer).relays.isEmpty())
        assertTrue(mine.calls.isEmpty())
    }

    @Test fun eoseAtThePageLimitDoesNotGuaranteeCompleteHistory() = runTest {
        val replies = mutableListOf<ThreadRumor>()
        val budget = InboxBudget { replies.add(it) }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), budget)
        }
        val id = sub()
        repeat(32) { wrap(id, packets.recipient) }
        receive("""["EOSE","$id"]""")
        assertFalse(result.await())
        assertEquals(body, replies.single().content)
    }

    @Test fun countInvalidFramesForTheActivePageButNotOtherSubscriptions() = runTest {
        val replies = mutableListOf<ThreadRumor>()
        val budget = InboxBudget { replies.add(it) }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), budget)
        }
        val id = sub()
        repeat(31) { wrap(id, packets.recipient) }
        receive("""["EVENT","$id",{}]""")
        receive("""["EOSE","$id"]""")
        assertFalse(result.await())
        assertEquals(1, replies.size)

        val next = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), budget)
        }
        repeat(32) { receive("""["EVENT","$id",{}]""") }
        val active = sub()
        assertNotEquals(active, id)
        receive("""["EOSE","$active"]""")
        assertTrue(next.await())
    }

    @Test fun inboxFilterDoesNotDiscloseTheExactTimeOfThePublicNote() = runTest {
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), InboxBudget { fail() }) { true }
        }
        val query = NostrJson.parseToJsonElement(peer.sent.single()).jsonArray[2].jsonObject
        val since = query.getValue("since").jsonPrimitive.long
        assertTrue(System.currentTimeMillis() / 1000 - since in 7 * 86_400L..8 * 86_400L)
        assertFalse(peer.sent.single().contains(parent.id))
        assertEquals(0L, since % 86_400L)
        assertEquals(setOf("kinds", "#p", "since", "limit"), query.keys)
        assertEquals(32, query.getValue("limit").jsonPrimitive.int)
        receive("""["EOSE","${sub()}"]""")
        assertTrue(read.await())
    }

    @Test fun receiveLongerNotesFromOtherClientsWithinTheNormalContentBound() = runTest {
        val content = "x".repeat(4_001)
        val note = sender.sign<Event>(now, 1, audience.tags().map { it.toTypedArray() }.toTypedArray(), content)
        val seal = SealedRumorEvent.create(note, viewer.pubKey, NostrSignerInternal(sender.keyPair))
        val envelope = GiftWrapEvent.create(seal, viewer.pubKey)
        assertEquals(content, openVerifiedThreadReply(viewer, envelope.local(), parent.id)?.content)
    }

    @Test fun ownerChangeStopsRequestsDecryptionAndPublish() = runTest {
        var active = true
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), InboxBudget { fail() }) { active }
        }
        active = false
        wrap(sub(), packets.recipient)
        assertFalse(read.await())
        conn.deliverWraps(inbox, listOf(packets.sender), { active }) { _, _ -> fail() }
        assertFalse(readPage(LocalReplySigner(sender), InboxBudget { fail() }) { active })
        assertEquals(1, peer.sent.size)
    }

    @Test fun rejectRechallengeAndBoundMalformedFramesAcrossRelays() = runTest {
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            readPage(LocalReplySigner(viewer), InboxBudget { fail() }) { true }
        }
        receive("""["AUTH","verify"]""")
        receive("""["CLOSED","${sub()}","auth-required: restricted"]""")
        receive("""["AUTH","new"]""")
        assertFalse(read.await())
        assertEquals(2, peer.sent.size)
        val budget = InboxBudget { fail() }
        assertTrue(budget.admit("a".repeat(1_048_575)))
        assertFalse(budget.admit("é"))
        assertTrue(budget.exhausted)
        val another = InboxBudget { fail() }
        repeat(48) { another.first("$it") }
        assertTrue(another.exhausted)
        assertFalse(another.first("more"))
        assertTrue("control frames still needed for a live subscription", another.admit("EOSE"))
    }
}
