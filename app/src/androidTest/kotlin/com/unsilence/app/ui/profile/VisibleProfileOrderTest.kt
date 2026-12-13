package com.unsilence.app.ui.profile

import android.os.Build
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.CardHydrator
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.RelayConnection
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.feed.FeedViewModel
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class VisibleProfileOrderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun firstCardsMentionsDoNotDisplaceTheNextVisibleAuthor() = checkBatch(mentions = true)
    @Test fun freshAuthorsLeaveTheirSlotsForMissingAuthors() = checkBatch(fresh = true)
    @Test fun visibleAuthorWinsOverANearbyAuthorWithAnEarlierIndex() = checkBatch(nearbyFirst = true)

    private fun checkBatch(mentions: Boolean = false, fresh: Boolean = false, nearbyFirst: Boolean = false) {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val feed = ui.runOnUiThread { ViewModelProvider(activity)[FeedViewModel::class.java] }
        fun field(name: String) = FeedViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(feed)
        val memory = field("memoryEventStore") as MemoryEventStore
        val hydrator = field("cardHydrator") as CardHydrator
        val pool = field("relayPool") as RelayPool
        val relay = "wss://cards.invalid"
        val authors = List(3) { NostrSignerInternal(KeyPair()) }
        val tags = Array(4) { arrayOf("p", NostrSignerInternal(KeyPair()).pubKey) }
        fun event(i: Int, kind: Int, text: String) = runBlocking {
            val postTags = if (mentions && i == 0 && kind == 1) tags else emptyArray()
            val event = authors[i].sign(EventTemplate<Event>(110L + i, kind, postTags, text))
            NostrJson.decodeFromString<EventDto>(event.toJson()).toNostrEvent(relay)
        }
        if (fresh) memory.insert(event(0, 0, """{"name":"Cached","picture":"https://photo.invalid/author.png"}"""))
        val rows = authors.indices.map { index ->
            val event = event(index, 1, "Card $index")
            memory.insert(event)
            memory.synthesizeFeedRow(event)
        }
        val wanted = if (fresh || nearbyFirst) rows.drop(1) else rows.take(2)
        val visible = if (nearbyFirst) rows.drop(1) else rows.take(2)
        val batches = CopyOnWriteArrayList<Set<String>>()
        val socket = recordingRelay(relay, batches)
        @Suppress("UNCHECKED_CAST")
        val connections = RelayPool::class.java.getDeclaredMethod("getConnections").apply { isAccessible = true }
            .invoke(pool) as MutableMap<String, RelayConnection>
        socket.connect()
        check(connections.putIfAbsent(relay, socket) == null)
        try {
            hydrator.warmUpcomingAssets(
                rows, 600, maxProfileFetches = 2, fromFeed = true,
                visibleIds = visible.mapTo(mutableSetOf()) { it.id },
            )
            ui.waitUntil("Missing profile batch sent", 10_000) { batches.isNotEmpty() }
            assertEquals(wanted.map { it.pubkey }.toSet(), batches.first())
        } finally {
            connections.remove(relay, socket)
            socket.close()
        }
    }

    private fun recordingRelay(relay: String, batches: MutableList<Set<String>>) =
        RelayConnection(relay, WebSocket.Factory { request, listener ->
            val socket = object : WebSocket {
                override fun request(): Request = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    val frame = JSONArray(text)
                    if (frame.getString(0) != "REQ") return true
                    for (i in 2 until frame.length()) {
                        val filter = frame.getJSONObject(i)
                        val authors = filter.optJSONArray("authors") ?: continue
                        val kinds = filter.optJSONArray("kinds") ?: continue
                        if ((0 until kinds.length()).any { kinds.getInt(it) == 0 }) {
                            batches.add((0 until authors.length()).mapTo(mutableSetOf()) { authors.getString(it) })
                        }
                    }
                    return true
                }
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            socket
        })
}
