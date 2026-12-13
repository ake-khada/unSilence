package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class TimelineServiceTest {

    private lateinit var transport: FakeRelayTransport
    private lateinit var tapRegistry: FakeTapRegistration
    private lateinit var eventLoader: FakeEventLoader
    private lateinit var subscription: Subscription
    private lateinit var service: TimelineService

    @Before
    fun setUp() {
        transport = FakeRelayTransport()
        tapRegistry = FakeTapRegistration()
        eventLoader = FakeEventLoader()
        subscription = Subscription(
            transport,
            tapRegistry,
            FakeReconnectSource(),
            FakeRelayCapabilitiesStore(),
        )
        service = TimelineService(subscription, eventLoader)
        service.subscribeDispatcher = Dispatchers.Unconfined
    }

    @Test
    fun `single subRequest pre-EOSE buffers events sorted desc by createdAt`() = runTest {
        val emitted = CopyOnWriteArrayList<Pair<List<NostrEvent>, Boolean>>()
        val subRequest = SubRequest(
            urls = listOf("wss://a.example"),
            filter = NostrFilter(kinds = listOf(1), limit = 10),
        )
        service.subscribeTimeline(
            subRequests = listOf(subRequest),
            onEvents = { events, eosed -> emitted.add(events to eosed) },
        )
        val subId = transport.lastReqSubId()
        tapRegistry.fire(eventMessage(subId, id = "a".repeat(64), createdAt = 100), "wss://a.example")
        tapRegistry.fire(eventMessage(subId, id = "b".repeat(64), createdAt = 200), "wss://a.example")
        tapRegistry.fire(eventMessage(subId, id = "c".repeat(64), createdAt = 150), "wss://a.example")
        tapRegistry.fire("""["EOSE","$subId"]""", "wss://a.example")
        val (lastEvents, lastEosed) = emitted.last()
        assertTrue("should be eosed", lastEosed)
        assertEquals(3, lastEvents.size)
        assertEquals(200L, lastEvents[0].createdAt)
        assertEquals(150L, lastEvents[1].createdAt)
        assertEquals(100L, lastEvents[2].createdAt)
    }

    @Test
    fun `post-EOSE event newer than eosedAt fires onNew`() = runTest {
        val news = CopyOnWriteArrayList<NostrEvent>()
        service.subscribeTimeline(
            subRequests = listOf(SubRequest(listOf("wss://a.example"), NostrFilter(kinds = listOf(1), limit = 10))),
            onEvents = { _, _ -> },
            onNew = { news.add(it) },
        )
        val subId = transport.lastReqSubId()
        tapRegistry.fire(eventMessage(subId, id = "a".repeat(64), createdAt = 100), "wss://a.example")
        tapRegistry.fire("""["EOSE","$subId"]""", "wss://a.example")
        // eosedAt is set to System.currentTimeMillis()/1000 — 30s in the future is past eosedAt
        // but within the 60s poisoned-since grace window in Subscription.parseEvent()
        tapRegistry.fire(eventMessage(subId, id = "b".repeat(64), createdAt = System.currentTimeMillis() / 1000 + 30), "wss://a.example")
        assertEquals(1, news.size)
        assertEquals("b".repeat(64), news[0].id)
    }

    @Test
    fun `post-EOSE event older than eosedAt is dropped`() = runTest {
        val news = CopyOnWriteArrayList<NostrEvent>()
        service.subscribeTimeline(
            subRequests = listOf(SubRequest(listOf("wss://a.example"), NostrFilter(kinds = listOf(1)))),
            onEvents = { _, _ -> },
            onNew = { news.add(it) },
        )
        val subId = transport.lastReqSubId()
        tapRegistry.fire("""["EOSE","$subId"]""", "wss://a.example")
        tapRegistry.fire(eventMessage(subId, id = "a".repeat(64), createdAt = 1L), "wss://a.example")
        assertEquals(0, news.size)
    }

    @Test
    fun `multi subRequest emits on each per-sub update`() = runTest {
        val emissions = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val subRequests = listOf("a", "b", "c", "d").map {
            SubRequest(urls = listOf("wss://$it.example"), filter = NostrFilter(kinds = listOf(1), limit = 100))
        }
        service.subscribeTimeline(
            subRequests = subRequests,
            onEvents = { events, eosed -> emissions.add(events.size to eosed) },
        )
        val reqSubIds = transport.sends
            .filter { it.msg.startsWith("[\"REQ\"") }
            .map { extractSubId(it.msg) }
        assertEquals(4, reqSubIds.size)
        // First sub gets an event + EOSE — emits immediately (no threshold gate)
        tapRegistry.fire(eventMessage(reqSubIds[0], id = "a".repeat(64), createdAt = 100), "wss://a.example")
        tapRegistry.fire("""["EOSE","${reqSubIds[0]}"]""", "wss://a.example")
        assertTrue("should emit on first per-sub EOSE with events", emissions.isNotEmpty())
        assertEquals("merged has 1 event", 1, emissions.last().first)
        assertTrue("not all subs done yet", !emissions.last().second)
        // Complete remaining (no events — merged still non-empty from sub a)
        tapRegistry.fire("""["EOSE","${reqSubIds[1]}"]""", "wss://b.example")
        tapRegistry.fire("""["EOSE","${reqSubIds[2]}"]""", "wss://c.example")
        tapRegistry.fire("""["EOSE","${reqSubIds[3]}"]""", "wss://d.example")
        assertTrue("final emission should be eosed=true", emissions.last().second)
    }

    @Test
    fun `empty initial cycle completes loading and reconnect backfills history`() = runTest {
        val url = "wss://a.example"
        val emitted = CopyOnWriteArrayList<Pair<List<NostrEvent>, Boolean>>()
        service.subscribeTimeline(
            subRequests = listOf(
                SubRequest(
                    urls = listOf(url),
                    filter = NostrFilter(kinds = listOf(1), limit = 10),
                ),
            ),
            onEvents = { events, eosed -> emitted.add(events to eosed) },
        )
        val initialSubId = transport.lastReqSubId()
        tapRegistry.fire("""["EOSE","$initialSubId"]""", url)

        assertEquals(listOf(emptyList<NostrEvent>() to true), emitted)

        transport.sends.clear()
        subscription.resumeRelay(url, nowMs = 1_000L)
        val subId = transport.lastReqSubId()
        val recoveredId = "d".repeat(64)
        tapRegistry.fire(eventMessage(subId, recoveredId, createdAt = 100L), url)
        tapRegistry.fire("""["EOSE","$subId"]""", url)

        val (events, eosed) = emitted.last()
        assertTrue(eosed)
        assertEquals(listOf(recoveredId), events.map { it.id })
    }

    @Test
    fun `replay cycle does not double-count a subRequest as complete`() = runTest {
        val firstUrl = "wss://a.example"
        val secondUrl = "wss://b.example"
        val emitted = CopyOnWriteArrayList<Pair<List<NostrEvent>, Boolean>>()
        service.subscribeTimeline(
            subRequests = listOf(firstUrl, secondUrl).map { url ->
                SubRequest(
                    urls = listOf(url),
                    filter = NostrFilter(kinds = listOf(1), limit = 10),
                )
            },
            onEvents = { events, eosed -> emitted.add(events to eosed) },
        )
        val initialSubIds = transport.sends
            .filter { it.msg.startsWith("[\"REQ\"") }
            .associate { sent -> sent.url to extractSubId(sent.msg) }
        tapRegistry.fire("""["EOSE","${initialSubIds.getValue(firstUrl)}"]""", firstUrl)

        transport.sends.clear()
        subscription.resumeRelay(firstUrl, nowMs = 1_000L)
        val replaySubId = transport.lastReqSubId()
        val recoveredId = "e".repeat(64)
        tapRegistry.fire(eventMessage(replaySubId, recoveredId, createdAt = 100L), firstUrl)
        tapRegistry.fire("""["EOSE","$replaySubId"]""", firstUrl)

        assertTrue("second subRequest is still pending", !emitted.last().second)
        tapRegistry.fire("""["EOSE","${initialSubIds.getValue(secondUrl)}"]""", secondUrl)
        assertTrue("both subRequests have now completed", emitted.last().second)
    }

    @Test
    fun `leaving during the last callback retains the delivered rows for immediate return`() = runTest {
        val url = "wss://a.example"
        val request = SubRequest(listOf(url), NostrFilter(kinds = listOf(1), limit = 10))
        val older = "a".repeat(64)
        val newer = "b".repeat(64)
        eventLoader.put(makeEvent(older, 100))
        eventLoader.put(makeEvent(newer, 200))
        lateinit var handle: TimelineService.TimelineHandle
        handle = service.subscribeTimeline(listOf(request), onEvents = { _, complete ->
            if (complete) handle.close()
        })
        val id = transport.lastReqSubId()
        tapRegistry.fire(eventMessage(id, older, 100), url)
        tapRegistry.fire(eventMessage(id, newer, 200), url)
        tapRegistry.fire("""["EOSE","$id"]""", url)

        val restored = mutableListOf<String>()
        val next = service.subscribeTimeline(listOf(request), onEvents = { rows, _ ->
            restored.addAll(rows.map { it.id })
        })
        try {
            assertEquals(listOf(newer, older), restored)
        } finally {
            next.close()
        }
    }

    @Test
    fun `closing a joined timeline at delivery retains both pages without certifying a partial visit`() = runTest {
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val requests = listOf("wss://a.example", "wss://b.example").map { SubRequest(listOf(it), filter) }
        val keys = requests.map { service.generateTimelineKey(it.urls, filter) }
        lateinit var handle: TimelineService.TimelineHandle
        handle = service.subscribeTimeline(requests, onEvents = { _, complete ->
            if (complete) handle.close()
        })
        val ids = transport.sends.filter { it.msg.startsWith("[\"REQ\"") }.associate { it.url to extractSubId(it.msg) }
        for ((index, request) in requests.withIndex()) {
            val url = request.urls.single()
            val id = ids.getValue(url)
            val note = if (index == 0) "a".repeat(64) else "b".repeat(64)
            tapRegistry.fire(eventMessage(id, note, 100L + index), url)
            tapRegistry.fire("""["EOSE","$id"]""", url)
            assertEquals(note, service.timelineForTest(keys[index])?.singleOrNull()?.id)
        }
        for (key in keys) {
            assertTrue(service.timelineStateForTest(key)!!.coverage.values.all { it.head == null })
        }
    }

    @Test
    fun `cache hit on second subscribe injects since`() = runTest {
        val sr = SubRequest(listOf("wss://a.example"), NostrFilter(kinds = listOf(1), limit = 10))
        val handle1 = service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val subId1 = transport.lastReqSubId()
        eventLoader.put(makeEvent("a".repeat(64), 100))
        tapRegistry.fire(eventMessage(subId1, id = "a".repeat(64), createdAt = 100), "wss://a.example")
        tapRegistry.fire("""["EOSE","$subId1"]""", "wss://a.example")
        handle1.close()
        transport.sends.clear()
        service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val secondReq = transport.sends.first { it.msg.startsWith("[\"REQ\"") }.msg
        assertTrue("second REQ retains the confirmed boundary second: $secondReq", secondReq.contains("\"since\":100"))
    }

    @Test
    fun `mergeTimelines merges sorted lists deduped`() {
        val a = listOf(makeEvent("a".repeat(64), 200), makeEvent("c".repeat(64), 100))
        val b = listOf(makeEvent("b".repeat(64), 150), makeEvent("c".repeat(64), 100))
        val merged = mergeTimelines(listOf(a, b))
        assertEquals(3, merged.size)
        assertEquals(200L, merged[0].createdAt)
        assertEquals(150L, merged[1].createdAt)
        assertEquals(100L, merged[2].createdAt)
    }

    @Test
    fun `mergeTimelines respects limit`() {
        val a = listOf(makeEvent("a".repeat(64), 300), makeEvent("b".repeat(64), 200))
        val b = listOf(makeEvent("c".repeat(64), 250))
        val merged = mergeTimelines(listOf(a, b), limit = 2)
        assertEquals(2, merged.size)
        assertEquals(300L, merged[0].createdAt)
        assertEquals(250L, merged[1].createdAt)
    }

    @Test
    fun `Handle close fires CLOSE for each underlying sub`() = runTest {
        val handle = service.subscribeTimeline(
            subRequests = listOf(
                SubRequest(listOf("wss://a.example"), NostrFilter()),
                SubRequest(listOf("wss://b.example"), NostrFilter()),
            ),
            onEvents = { _, _ -> },
        )
        val sendsBeforeClose = transport.sends.size
        handle.close()
        val newSends = transport.sends.drop(sendsBeforeClose)
        assertTrue("at least 2 CLOSE messages", newSends.count { it.msg.startsWith("[\"CLOSE\"") } >= 2)
    }

    @Test
    fun `timeline cache is populated after EOSE`() = runTest {
        val sr = SubRequest(listOf("wss://a.example"), NostrFilter(limit = 10))
        service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val subId = transport.lastReqSubId()
        tapRegistry.fire(eventMessage(subId, "a".repeat(64), 100), "wss://a.example")
        tapRegistry.fire(eventMessage(subId, "b".repeat(64), 200), "wss://a.example")
        tapRegistry.fire(eventMessage(subId, "c".repeat(64), 300), "wss://a.example")
        tapRegistry.fire("""["EOSE","$subId"]""", "wss://a.example")
        val refs = service.timelineForTest(
            service.generateTimelineKey(sr.urls, sr.filter)
        )
        assertTrue("cache populated", refs != null)
        assertEquals(3, refs!!.size)
        assertEquals(300L, refs[0].createdAt)
        assertEquals(200L, refs[1].createdAt)
        assertEquals(100L, refs[2].createdAt)
    }

    @Test
    fun `loadMoreTimeline returns events older than until`() = runTest {
        val sr = SubRequest(listOf("wss://a.example"), NostrFilter(limit = 10))
        val handle = service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val subId = transport.lastReqSubId()
        listOf(100L, 200L, 300L, 400L, 500L).forEachIndexed { i, ts ->
            val id = "e$i".padEnd(64, '0').take(64)
            eventLoader.put(makeEvent(id, ts))
            tapRegistry.fire(eventMessage(subId, id, ts), "wss://a.example")
        }
        tapRegistry.fire("""["EOSE","$subId"]""", "wss://a.example")
        val older = service.loadMoreTimeline(handle.timelineKey, until = 300L, limit = 10)
        assertEquals(2, older.size)
        assertTrue(older.all { it.createdAt < 300L })
    }

    @Test
    fun `fetchOlderTimeline repairs unresolved refs by id without a time-window redownload`() = runTest {
        val relayUrl = "wss://a.example"
        val sr = SubRequest(listOf(relayUrl), NostrFilter(kinds = listOf(1), limit = 10))
        val handle = service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val subId = transport.lastReqSubId()
        val events = listOf(
            makeEvent("a".repeat(64), 100L),
            makeEvent("b".repeat(64), 200L),
            makeEvent("c".repeat(64), 300L),
        )
        for (event in events) {
            eventLoader.putRemote(event)
            tapRegistry.fire(eventMessage(subId, event.id, event.createdAt), relayUrl)
        }
        tapRegistry.fire("""["EOSE","$subId"]""", relayUrl)
        val wireSendsBeforeRepair = transport.sends.size

        val older = service.fetchOlderTimeline(
            timelineKey = handle.timelineKey,
            until = 400L,
            limit = 3,
        )

        assertEquals(listOf(300L, 200L, 100L), older.map { it.createdAt })
        assertEquals(1, eventLoader.repairCalls.size)
        assertEquals(
            listOf("c".repeat(64), "b".repeat(64), "a".repeat(64)),
            eventLoader.repairCalls.single().first,
        )
        assertEquals(listOf(relayUrl), eventLoader.repairCalls.single().second)
        assertEquals(
            "ID repair must not fall through to a duplicate time-window REQ",
            wireSendsBeforeRepair,
            transport.sends.size,
        )
    }

    @Test
    fun `sparse repaired page stops at first unresolved ref`() = runTest {
        val relayUrl = "wss://a.example"
        val sr = SubRequest(listOf(relayUrl), NostrFilter(kinds = listOf(1), limit = 10))
        val handle = service.subscribeTimeline(
            subRequests = listOf(sr),
            onEvents = { _, _ -> },
        )
        val subId = transport.lastReqSubId()
        val newest = makeEvent("d".repeat(64), 300L)
        val middle = makeEvent("e".repeat(64), 200L)
        val oldest = makeEvent("f".repeat(64), 100L)
        eventLoader.putRemote(newest)
        eventLoader.putRemote(middle)
        for (event in listOf(oldest, middle, newest)) {
            tapRegistry.fire(eventMessage(subId, event.id, event.createdAt), relayUrl)
        }
        tapRegistry.fire("""["EOSE","$subId"]""", relayUrl)
        val wireSendsBeforeRepair = transport.sends.size

        val older = service.fetchOlderTimeline(handle.timelineKey, until = 400L, limit = 3)

        assertEquals(listOf(300L, 200L), older.map { it.createdAt })
        assertEquals(
            "Returning a later resolved event would advance pagination across the hole",
            wireSendsBeforeRepair,
            transport.sends.size,
        )
    }

    @Test
    fun `initial cache emit never crosses an unresolved persisted ref`() = runTest {
        val relayUrl = "wss://a.example"
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val key = service.generateTimelineKey(listOf(relayUrl), filter)
        val newest = makeEvent("1".repeat(64), 300L)
        val oldest = makeEvent("3".repeat(64), 100L)
        eventLoader.put(newest)
        eventLoader.put(oldest)
        service.restoreFromSnapshot(
            mapOf(
                key to TimelineService.Timeline(
                    refs = listOf(
                        TimelineRef(newest.id, newest.createdAt),
                        TimelineRef("2".repeat(64), 200L),
                        TimelineRef(oldest.id, oldest.createdAt),
                    ),
                    filter = filter,
                    urls = listOf(relayUrl),
                ),
            ),
        )
        val emitted = CopyOnWriteArrayList<List<NostrEvent>>()

        service.subscribeTimeline(
            subRequests = listOf(SubRequest(listOf(relayUrl), filter)),
            onEvents = { events, _ -> emitted += events },
        )

        assertEquals(listOf(newest.id), emitted.first().map { it.id })
    }

    @Test
    fun `snapshot trims refs at the first uncovered payload`() {
        val relayUrl = "wss://a.example"
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val key = service.generateTimelineKey(listOf(relayUrl), filter)
        val refs = listOf(
            TimelineRef("1".repeat(64), 300L),
            TimelineRef("2".repeat(64), 200L),
            TimelineRef("3".repeat(64), 100L),
        )
        service.restoreFromSnapshot(
            mapOf(key to TimelineService.Timeline(refs, filter, listOf(relayUrl))),
        )

        val snapshot = service.snapshotData(setOf(refs[0].id, refs[2].id))

        assertEquals(listOf(refs[0]), snapshot.getValue(key).refs)
    }

    @Test
    fun `snapshot leaves a fully covered timeline unchanged`() {
        val relayUrl = "wss://a.example"
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val key = service.generateTimelineKey(listOf(relayUrl), filter)
        val refs = listOf(
            TimelineRef("1".repeat(64), 300L),
            TimelineRef("2".repeat(64), 200L),
        )
        service.restoreFromSnapshot(
            mapOf(key to TimelineService.Timeline(refs, filter, listOf(relayUrl))),
        )

        val snapshot = service.snapshotData(refs.mapTo(mutableSetOf()) { it.id })

        assertEquals(refs, snapshot.getValue(key).refs)
    }

    @Test
    fun `snapshot writes no refs when payload coverage is empty`() {
        val relayUrl = "wss://a.example"
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val key = service.generateTimelineKey(listOf(relayUrl), filter)
        service.restoreFromSnapshot(
            mapOf(
                key to TimelineService.Timeline(
                    refs = listOf(TimelineRef("1".repeat(64), 300L)),
                    filter = filter,
                    urls = listOf(relayUrl),
                ),
            ),
        )

        val snapshot = service.snapshotData(emptySet())

        assertTrue(snapshot.getValue(key).refs.isEmpty())
    }

    @Test
    fun `one multi URL request replays each confirmed head inclusively`() = runTest {
        val urls = listOf("wss://a.example", "wss://b.example")
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val handle = service.subscribeTimeline(listOf(SubRequest(urls, filter)), { _, _ -> })
        try {
            val initial = transport.sends.filter { it.msg.startsWith("[\"REQ\"") }
            assertEquals(2, initial.size)
            assertEquals(initial[0].msg, initial[1].msg)
            val id = transport.lastReqSubId()
            urls.forEachIndexed { index, url ->
                tapRegistry.fire(eventMessage(id, "${index + 1}", 100L * (index + 1)), url)
                tapRegistry.fire("""["EOSE","$id"]""", url)
            }
            subscription.pauseAll()
            subscription.resumeAll()
            urls.forEachIndexed { index, url ->
                val req = NostrJson.parseToJsonElement(transport.sends.last {
                    it.url == url && it.msg.startsWith("[\"REQ\"")
                }.msg).jsonArray
                assertEquals(id, req[1].jsonPrimitive.content)
                assertEquals(filter.copy(since = 100L * (index + 1)).toWireJsonObject(), req[2])
            }
        } finally { handle.close(); subscription.resetForTest(); service.clear() }
    }

    @Test
    fun `pending confirmed coverage replays head while unknown coverage uses original filter`() = runTest {
        val url = "wss://a.example"
        val original = NostrFilter(kinds = listOf(1), since = 7, limit = 10)
        val key = service.generateTimelineKey(listOf(url), original)
        fun restore(head: Long?) = service.restoreFromSnapshot(mapOf(key to TimelineService.Timeline(
            listOf(TimelineRef("a".repeat(64), 900)), original, listOf(url),
            mapOf(url to TimelineCoverage(head = head, pending = true, floor = 20, until = 50, targetHead = 800)),
        )))
        restore(100)
        val handle = service.subscribeTimeline(listOf(SubRequest(listOf(url), original)), { _, _ -> })
        try {
            assertEquals(original.copy(since = 100).toWireJsonObject(), lastReplayFilter())
            subscription.pauseAll(); subscription.resumeAll()
            assertEquals(original.copy(since = 100).toWireJsonObject(), lastReplayFilter())
            restore(null)
            subscription.pauseAll(); subscription.resumeAll()
            assertEquals(original.toWireJsonObject(), lastReplayFilter())
            assertEquals(null, service.timelineStateForTest(key)!!.coverage.getValue(url).head)
            assertTrue(eventLoader.repairCalls.isEmpty())
        } finally { handle.close(); subscription.resetForTest(); service.clear() }
    }

    @Test
    fun `replay retains later caller since and caps confirmed future head`() = runTest {
        val url = "wss://a.example"
        for (originalSince in listOf(300L, null)) {
            val original = NostrFilter(kinds = listOf(1), since = originalSince, limit = 10)
            val key = service.generateTimelineKey(listOf(url), original)
            val head = if (originalSince != null) 100L else System.currentTimeMillis() / 1000 + 600
            service.restoreFromSnapshot(mapOf(key to TimelineService.Timeline(emptyList(), original,
                listOf(url), mapOf(url to TimelineCoverage(head = head)))))
            val handle = service.subscribeTimeline(listOf(SubRequest(listOf(url), original)), { _, _ -> })
            try {
                val before = System.currentTimeMillis() / 1000
                subscription.pauseAll(); subscription.resumeAll()
                val since = lastReplayFilter()["since"]!!.jsonPrimitive.longOrNull!!
                if (originalSince != null) assertEquals(originalSince, since)
                else assertTrue(since in before..System.currentTimeMillis() / 1000)
            } finally { handle.close(); subscription.resetForTest(); service.clear() }
        }
    }

    @Test
    fun `stale timeline session replays original filter rather than replacement head`() = runTest {
        val url = "wss://a.example"
        val original = NostrFilter(kinds = listOf(1), limit = 10)
        val request = SubRequest(listOf(url), original)
        val first = service.subscribeTimeline(listOf(request), { _, _ -> })
        val oldId = transport.lastReqSubId()
        tapRegistry.fire(eventMessage(oldId, "a", 100), url)
        tapRegistry.fire("""["EOSE","$oldId"]""", url)
        val second = service.subscribeTimeline(listOf(request), { _, _ -> })
        try {
            subscription.pauseAll(); subscription.resumeAll()
            val oldReplay = transport.sends.last { it.msg.startsWith("[\"REQ\"") && extractSubId(it.msg) == oldId }
            assertEquals(original.toWireJsonObject(), NostrJson.parseToJsonElement(oldReplay.msg).jsonArray[2])
        } finally { first.close(); second.close(); subscription.resetForTest(); service.clear() }
    }

    @Test
    fun `normalized subscription URL finds confirmed coverage on resume and reconnect`() = runTest {
        // The shared normalizer strips the slash but intentionally preserves host case.
        val coverageUrl = "wss://Relay.Example"
        val subscriptionUrl = "$coverageUrl/"
        assertEquals(coverageUrl, normalizeRelayUrl(subscriptionUrl))
        val filter = NostrFilter(kinds = listOf(1), limit = 10)
        val handle = service.subscribeTimeline(listOf(SubRequest(listOf(subscriptionUrl), filter)), { _, _ -> })
        try {
            val id = transport.lastReqSubId()
            tapRegistry.fire(eventMessage(id, "a", 123), coverageUrl)
            tapRegistry.fire("""["EOSE","$id"]""", coverageUrl)
            val key = service.generateTimelineKey(listOf(subscriptionUrl), filter)
            assertEquals(setOf(coverageUrl), service.timelineStateForTest(key)!!.coverage.keys)
            assertEquals(123L, service.timelineStateForTest(key)!!.coverage.getValue(coverageUrl).head)
            subscription.pauseAll(); subscription.resumeAll()
            assertEquals(filter.copy(since = 123).toWireJsonObject(), lastReplayFilter())
            subscription.resumeRelay(subscriptionUrl, 1000)
            assertEquals(coverageUrl, transport.sends.last().url)
            assertEquals(filter.copy(since = 123).toWireJsonObject(), lastReplayFilter())
        } finally { handle.close(); subscription.resetForTest(); service.clear() }
    }

    private fun lastReplayFilter() = NostrJson.parseToJsonElement(transport.sends.last {
        it.msg.startsWith("[\"REQ\"")
    }.msg).jsonArray[2].jsonObject

    // ── helpers ───────────────────────────────────────────────────────────

    private fun makeEvent(id: String, createdAt: Long): NostrEvent {
        val padded = id.padEnd(64, '0').take(64)
        return NostrEvent(
            id = padded,
            pubkey = "p".repeat(64),
            kind = 1,
            createdAt = createdAt,
            content = "",
            tags = emptyList(),

            sig = "s".repeat(128),
            relayUrl = "wss://test.example",
            replyToId = null,
            rootId = null,
            hasContentWarning = false,
            contentWarningReason = null,
            firstSeenAt = System.currentTimeMillis(),
            relaysSeen = ConcurrentHashMap.newKeySet(),
        )
    }

    private fun eventMessage(subId: String, id: String, createdAt: Long): String {
        val paddedId = id.padEnd(64, '0').take(64)
        return """["EVENT","$subId",{"id":"$paddedId","pubkey":"${"p".repeat(64)}","kind":1,"created_at":$createdAt,"content":"","tags":[],"sig":"${"c".repeat(128)}"}]"""
    }

    private fun extractSubId(reqMsg: String): String {
        val firstQuote = reqMsg.indexOf('"', 1)
        val secondQuote = reqMsg.indexOf('"', firstQuote + 1)
        val thirdQuote = reqMsg.indexOf('"', secondQuote + 1)
        val fourthQuote = reqMsg.indexOf('"', thirdQuote + 1)
        return reqMsg.substring(thirdQuote + 1, fourthQuote)
    }

    private fun FakeRelayTransport.lastReqSubId(): String {
        return extractSubId(this.sends.last { it.msg.startsWith("[\"REQ\"") }.msg)
    }
}

class FakeEventLoader : TimelineEventLoader {
    private val store = ConcurrentHashMap<String, NostrEvent>()
    private val remote = ConcurrentHashMap<String, NostrEvent>()
    val repairCalls = CopyOnWriteArrayList<Pair<List<String>, List<String>>>()

    fun put(evt: NostrEvent) { store[evt.id] = evt }
    fun putRemote(evt: NostrEvent) { remote[evt.id] = evt }

    override suspend fun getEvents(ids: List<String>): TimelineEventResolution =
        timelineEventResolution(ids, ids.mapNotNull { store[it] })

    override suspend fun repairEvents(
        ids: List<String>,
        relayHints: List<String>,
    ): TimelineEventResolution {
        repairCalls += ids to relayHints
        ids.mapNotNull(remote::get).forEach { store[it.id] = it }
        return getEvents(ids)
    }
}
