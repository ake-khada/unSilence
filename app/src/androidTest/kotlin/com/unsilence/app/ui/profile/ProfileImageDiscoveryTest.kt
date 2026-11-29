package com.unsilence.app.ui.profile

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import com.unsilence.app.MainActivity
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.auth.SignatureVerifier
import com.unsilence.app.data.blossom.AvatarNetworkClient
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.network.Nip05HttpClient
import com.unsilence.app.data.network.Nip05ResolutionCoordinator
import com.unsilence.app.data.network.Nip05VerificationStatus
import com.unsilence.app.data.relay.CardHydrator
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.EventProcessor
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.RelayConnection
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.feed.FeedViewModel
import com.unsilence.app.ui.navigation.DeepLinkTarget
import com.unsilence.app.ui.navigation.resolveDeepLink
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProfileImageDiscoveryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private enum class Route { LATE_IDENTITY, CACHED_IDENTITY, SIGNED_OUTBOX }

    @Test fun bareKeyRecoversBothImagesFromLateVerifiedIdentityHint() = openProfile(Route.LATE_IDENTITY)

    @Test fun bareKeyRefreshesStaleImagesFromCachedVerifiedRelay() = openProfile(Route.CACHED_IDENTITY)

    @Test fun bareKeyRefreshesStaleImagesFromSignedWriteRelay() = openProfile(Route.SIGNED_OUTBOX)

    private fun openProfile(route: Route) {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val signer = NostrSignerInternal(KeyPair())
        val link = resolveDeepLink("nostr:" + signer.pubKey.hexToByteArray().toNpub()) as DeepLinkTarget.Profile
        assertTrue(link.relayHints.isEmpty())
        val relay = "wss://identity-relay.invalid"
        val name = "Profile image fixture"
        val address = "alice@identity.invalid"
        val requests = CopyOnWriteArrayList<String>()
        val blocked = "wss://blocked-relay.invalid"
        val blockedRequests = CopyOnWriteArrayList<String>()
        val hintSocket = recordingRelay(relay, link.pubkey, requests)
        val blockedSocket = recordingRelay(blocked, link.pubkey, blockedRequests)
        val calls = AtomicInteger()
        val http = Nip05HttpClient(OkHttpClient.Builder().addInterceptor { chain ->
            check(chain.request().url.host == "identity.invalid")
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"names":{"alice":"${link.pubkey}"},"relays":{"${link.pubkey}":["$blocked","$relay"]}}""".toResponseBody()).build()
        }.build())
        val vm = ui.runOnUiThread { ViewModelProvider(activity)[UserProfileViewModel::class.java] }
        fun field(name: String) = UserProfileViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)
        val memory = field("memoryEventStore") as MemoryEventStore
        val pool = field("relayPool") as RelayPool
        @Suppress("UNCHECKED_CAST")
        val pooled = RelayPool::class.java.getDeclaredMethod("getConnections").apply { isAccessible = true }
            .invoke(pool) as MutableMap<String, RelayConnection>
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val verification = Nip05ResolutionCoordinator(memory, http::resolve, {}, scope)
        val previousBlocks = pool.getBlockedUrls()
        val previousOwner = memory.ownPubkey
        val avatar = File(activity.cacheDir, "hint-avatar.jpg")
        val banner = File(activity.cacheDir, "hint-banner.jpg")
        val processor = EventProcessor(memory, SignatureVerifier())
        fun signed(time: Long, fields: String) = runBlocking {
            signer.sign(EventTemplate<Event>(time, 0, emptyArray(), """{"name":"$name","nip05":"$address"$fields}"""))
        }
        try {
            fun jpeg(file: File, color: Int) {
                val bmp = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(color)
                file.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                bmp.recycle()
            }
            jpeg(avatar, Color.RED)
            jpeg(banner, Color.BLUE)
            val stale = route != Route.LATE_IDENTITY
            val oldPicture = if (stale) Uri.fromFile(File(activity.cacheDir, "obsolete-picture.jpg")).toString() else null
            val oldFields = if (stale) ""","picture":"$oldPicture","banner":"$oldPicture"""" else ""
            val partial = signed(100, oldFields)
            memory.ownPubkey = "ab".repeat(32)
            val source = if (stale) relay else "wss://source.invalid"
            memory.insert(NostrJson.decodeFromString<EventDto>(partial.toJson()).toNostrEvent(source))
            val note = runBlocking { signer.sign(EventTemplate<Event>(100, 1, emptyArray(), "Fixture note")) }
            memory.insert(NostrJson.decodeFromString<EventDto>(note.toJson()).toNostrEvent(source))
            assertEquals(oldPicture, memory.feedRowsByIds(setOf(note.id)).single().authorPicture)
            pool.onBlockedRelaysChanged(previousBlocks + blocked)
            fun verifyIdentity() {
                verification.markProfileOpened(link.pubkey)
                repeat(2) {
                    assertEquals(Nip05VerificationStatus.VERIFIED, runBlocking { verification.resolveNowForTest(link.pubkey, address) })
                }
                assertEquals(1, calls.get())
            }
            if (stale) {
                // An ordinary lookup just ran for this author. It must not suppress a deliberate open.
                pool.fetchProfiles(listOf(link.pubkey), maxRelays = 1)
                if (route == Route.CACHED_IDENTITY) {
                    verifyIdentity()
                } else {
                    val tags = arrayOf(arrayOf("r", blocked, "write"), arrayOf("r", relay, "write"))
                    val list = runBlocking { signer.sign(EventTemplate<Event>(99, 10002, tags, "")) }
                    memory.insert(NostrJson.decodeFromString<EventDto>(list.toJson()).toNostrEvent(source))
                }
            }
            blockedSocket.connect()
            check(pooled.putIfAbsent(blocked, blockedSocket) == null)
            hintSocket.connect()
            check(pooled.putIfAbsent(relay, hintSocket) == null)
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        UserProfileScreen(pubkey = link.pubkey, entryId = "fixture", onArticleClick = {}, onDismiss = {}, viewModel = vm)
                    }
                }
            }
            ui.waitUntil("Partial profile visible", 12_000) { ui.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(oldPicture, memory.getUserEntity(link.pubkey)?.picture)
            if (route == Route.LATE_IDENTITY) verifyIdentity()
            ui.waitUntil("One kind-0 request to the author's relay", 12_000) { requests.isNotEmpty() }
            ui.runOnUiThread { vm.loadProfile(link.pubkey) }
            if (route == Route.LATE_IDENTITY) {
                // Another observer of the same incomplete claim shares the pending attempt.
                runBlocking { pool.fetchVerifiedProfileHints(link.pubkey, listOf(blocked, relay)) }
            }
            val imageFields = ",\"picture\":\"${Uri.fromFile(avatar)}\",\"banner\":\"${Uri.fromFile(banner)}\""
            val full = signed(101, imageFields)
            runBlocking { processor.process("""["EVENT","${requests.single()}",${full.toJson()}]""", hintSocket) }
            ui.waitUntil("Avatar and banner JPEG pixels displayed", 15_000) {
                val bmp = ui.onRoot().captureToImage().asAndroidBitmap()
                var red = 0
                var blue = 0
                for (y in 0 until bmp.height step 12) for (x in 0 until bmp.width step 12) {
                    val c = bmp.getPixel(x, y)
                    if (Color.green(c) < 20) {
                        if (Color.red(c) > 230 && Color.blue(c) < 20) red++
                        if (Color.blue(c) > 230 && Color.red(c) < 20) blue++
                    }
                }
                red > 20 && blue > 80
            }
            assertEquals(Uri.fromFile(avatar).toString(), memory.feedRowsByIds(setOf(note.id)).single().authorPicture)
            assertEquals(1, requests.size)
            assertTrue(blockedRequests.isEmpty())
        } finally {
            pool.onBlockedRelaysChanged(previousBlocks)
            pooled.remove(blocked, blockedSocket)
            blockedSocket.close()
            pooled.remove(relay, hintSocket)
            hintSocket.close()
            processor.stop()
            scope.cancel()
            memory.ownPubkey = previousOwner
            avatar.delete()
            banner.delete()
        }
    }
    @Test fun feedCardReplacesGoneAvatarWithoutOpeningProfile() = warmFeedCard(newerProfile = true)

    @Test fun feedCardWithUnchangedGoneAvatarStaysOnPlaceholder() = warmFeedCard(newerProfile = false)

    @OptIn(coil3.annotation.DelicateCoilApi::class, coil3.annotation.ExperimentalCoilApi::class)
    private fun warmFeedCard(newerProfile: Boolean) {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val feed = ui.runOnUiThread { ViewModelProvider(activity)[FeedViewModel::class.java] }
        fun field(name: String) = FeedViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(feed)
        val memory = field("memoryEventStore") as MemoryEventStore
        val hydrator = field("cardHydrator") as CardHydrator
        val pool = field("relayPool") as RelayPool
        val signer = NostrSignerInternal(KeyPair())
        val author = signer.pubKey
        val origin = "https://pictures.invalid/$author/avatar.jpg"
        val relay = "wss://feed-avatar.invalid"
        val requests = CopyOnWriteArrayList<String>()
        val socket = recordingRelay(relay, author, requests)
        @Suppress("UNCHECKED_CAST")
        val pooled = RelayPool::class.java.getDeclaredMethod("getConnections").apply { isAccessible = true }
            .invoke(pool) as MutableMap<String, RelayConnection>
        val completed = AtomicInteger()
        val endpoint = object : NetworkClient {
            override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
                check(request.url == origin)
                return try { block(NetworkResponse(410)) } finally { completed.incrementAndGet() }
            }
        }
        val previous = SingletonImageLoader.get(activity)
        val app = EntryPointAccessors.fromApplication(activity, UnsilenceApp.ImageClientEntryPoint::class.java)
        val loader = ImageLoader.Builder(activity).diskCache(null).components {
            add(NetworkFetcher.Factory(networkClient = { AvatarNetworkClient(endpoint, app.feedAvatarFailures(), app.avatarRecovery()::recover) }))
        }.build()
        val processor = EventProcessor(memory, SignatureVerifier())
        val avatar = File(activity.cacheDir, "feed-avatar-$author.png")
        fun signed(time: Long, kind: Int, content: String) = runBlocking {
            signer.sign(EventTemplate<Event>(time, kind, emptyArray(), content))
        }
        try {
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.RED)
            avatar.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bmp.recycle()
            val url = Uri.fromFile(avatar).toString()
            val old = signed(100, 0, """{"name":"Feed author","picture":"$origin"}""")
            val post = signed(100, 1, "A post with a stale avatar")
            for (event in listOf(old, post)) {
                memory.insert(NostrJson.decodeFromString<EventDto>(event.toJson()).toNostrEvent(relay))
            }
            val row = memory.feedRowsByIds(setOf(post.id)).single()
            socket.connect()
            check(pooled.putIfAbsent(relay, socket) == null)
            SingletonImageLoader.setUnsafe(loader)
            ui.runOnUiThread {
                activity.setContent {
                    val profile by remember(author) { memory.userEntityFlow(author) }.collectAsState(initial = null)
                    AvatarImage(author, profile?.picture, Modifier.size(64.dp))
                }
            }
            ui.waitUntil("Original avatar returned HTTP 410", 10_000) { completed.get() > 0 }
            assertTrue("Image failures alone must not query relays", requests.isEmpty())
            fun warm() = hydrator.warmUpcomingAssets(listOf(row), 600, fromFeed = true)
            repeat(4) { warm() }
            ui.waitUntil("Normal card warm-up requests this author's metadata", 10_000) { requests.isNotEmpty() }
            if (!newerProfile) {
                // Return exactly the record the card already has. The existing image error
                // remains visible and a later warm pass cannot spend another repair slot.
                runBlocking { processor.process("""["EVENT","${requests.single()}",${old.toJson()}]""", socket) }
                ui.waitForIdle()
                val placeholder = ui.onRoot().captureToImage().asAndroidBitmap()
                repeat(4) { warm() }
                ui.waitForIdle()
                assertTrue(placeholder.sameAs(ui.onRoot().captureToImage().asAndroidBitmap()))
                assertEquals(origin, memory.feedRowsByIds(setOf(post.id)).single().authorPicture)
                assertEquals(1, requests.size)
                assertEquals(1, completed.get())
                assertNull(app.feedAvatarFailures().session.eligiblePicture(author))
                return
            }
            val fresh = signed(101, 0, """{"name":"Feed author","picture":"$url","banner":"$url"}""")
            runBlocking { processor.process("""["EVENT","${requests.first()}",${fresh.toJson()}]""", socket) }
            ui.waitUntil("New avatar rendered on the card", 10_000) {
                val bmp = ui.onRoot().captureToImage().asAndroidBitmap()
                (0 until bmp.height step 8).any { y ->
                    (0 until bmp.width step 8).count { x -> bmp.getPixel(x, y) == Color.RED } >= 3
                }
            }
            repeat(4) { warm() }
            assertEquals(1, requests.size)
            assertEquals(url, memory.feedRowsByIds(setOf(post.id)).single().authorPicture)
            assertEquals(url, memory.getUserEntity(author)?.banner)
        } finally {
            SingletonImageLoader.setUnsafe(previous)
            loader.shutdown()
            pooled.remove(relay, socket)
            socket.close()
            processor.stop()
            avatar.delete()
        }
    }

    private fun recordingRelay(relay: String, author: String, requests: MutableList<String>): RelayConnection =
        RelayConnection(relay, WebSocket.Factory { request, listener ->
            val socket = object : WebSocket {
                override fun request(): Request = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    val frame = JSONArray(text)
                    if (frame.getString(0) == "REQ" && (2 until frame.length()).any { i ->
                            val filter = frame.getJSONObject(i)
                            val authors = filter.optJSONArray("authors")
                            val kinds = filter.optJSONArray("kinds")
                            authors != null && kinds != null &&
                                (0 until authors.length()).any { authors.getString(it) == author } &&
                                (0 until kinds.length()).any { kinds.getInt(it) == 0 }
                        }
                    ) requests.add(frame.getString(1))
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
