package com.unsilence.app.ui.profile

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.FOLLOWER_INDEX_RELAY_URLS
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ConnectionRowHydrationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun profileUpdatesKeepTheSameDemandWhileScrollAndRetryCanHydrate() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val pool = (activity.application as UnsilenceApp).relayPool
        val vm = ui.runOnUiThread { ViewModelProvider(activity)[ConnectionsViewModel::class.java] }
        val memory = ConnectionsViewModel::class.java.getDeclaredField("memoryEventStore")
            .apply { isAccessible = true }.get(vm) as MemoryEventStore
        val hydration = ConnectionsViewModel::class.java.getDeclaredField("wotHydrationCoalescer").apply { isAccessible = true }
        val originalHydration = hydration.get(vm)
        val blocks = pool.getBlockedUrls()
        val calls = CopyOnWriteArrayList<List<String>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val subject = NostrSignerInternal(KeyPair()).pubKey
        val authors = List(36) { NostrSignerInternal(KeyPair()) }
        val first = authors.first().pubKey
        val last = authors.last().pubKey
        fun putName(index: Int, name: String, time: Long) = runBlocking {
            val event = authors[index].sign(EventTemplate<Event>(time, 0, emptyArray(), """{"name":"$name"}"""))
            memory.insert(NostrJson.decodeFromString<EventDto>(event.toJson()).toNostrEvent("wss://fixture.invalid"))
        }
        try {
            pool.onBlockedRelaysChanged(blocks + FOLLOWER_INDEX_RELAY_URLS)
            // Leave all lookups unresolved. A new demand for an old author is then directly observable.
            hydration.set(vm, WotHydrationCoalescer(memory, scope) { subjects, _, _, _ -> calls.add(subjects); false })
            authors.indices.forEach { index -> putName(index, "Row ${index.toString().padStart(2, '0')}", 100) }
            memory.updateFollows(subject, authors.mapTo(mutableSetOf()) { it.pubKey }, 101)
            memory.cacheFollowerCount(subject, 0)
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        ConnectionsScreen(subject, ConnectionsTab.Following, onDismiss = {}, onProfileClick = {}, viewModel = vm)
                    }
                }
            }
            ui.waitUntil(10_000) { calls.any { first in it } }
            repeat(3) { revision ->
                val name = "Row 00 revision $revision"
                putName(0, name, 110L + revision)
                ui.waitUntil(5_000) { ui.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            }
            ui.onNode(hasScrollAction()).performScrollToIndex(authors.lastIndex)
            ui.waitUntil(5_000) { calls.any { last in it } }
            assertEquals("Metadata and scrolling must not re-request the stationary first row", 1, calls.count { first in it })
            ui.runOnUiThread { vm.retry() }
            ui.waitUntil(5_000) { calls.count { first in it } == 2 && calls.count { last in it } == 2 }
        } finally {
            hydration.set(vm, originalHydration)
            scope.cancel()
            pool.onBlockedRelaysChanged(blocks)
        }
    }
}
