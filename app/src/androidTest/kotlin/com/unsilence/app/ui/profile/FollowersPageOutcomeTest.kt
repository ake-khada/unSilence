package com.unsilence.app.ui.profile

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.FOLLOWER_INDEX_RELAY_URLS
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Rule
import org.junit.Test

class FollowersPageOutcomeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun retryShowsLocallyVerifiedFollowersWhenEveryIndexIsUnavailable() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val pool = (activity.application as UnsilenceApp).relayPool
        val vm = ui.runOnUiThread { ViewModelProvider(activity)[ConnectionsViewModel::class.java] }
        val memory = ConnectionsViewModel::class.java.getDeclaredField("memoryEventStore")
            .apply { isAccessible = true }.get(vm) as MemoryEventStore
        val subject = NostrSignerInternal(KeyPair()).pubKey
        val name = "Follower from a signed list"
        val blocks = pool.getBlockedUrls()
        try {
            pool.onBlockedRelaysChanged(blocks + FOLLOWER_INDEX_RELAY_URLS)
            memory.cacheFollowerCount(subject, 1)
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        ConnectionsScreen(subject, ConnectionsTab.Followers, onDismiss = {}, onProfileClick = {}, viewModel = vm)
                    }
                }
            }
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Couldn't load connections").fetchSemanticsNodes().isNotEmpty() }
            addSignedFollower(memory, subject, name)
            ui.onNodeWithText("Retry").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("Couldn't load connections").assertDoesNotExist()
            ui.onNodeWithText("Load more").assertExists()

            // Hold the normal freshness pass while the initial-page lookup has visible rows.
            val verifying = ConnectionsViewModel::class.java.getDeclaredField("followerVerificationMutex")
                .apply { isAccessible = true }.get(vm) as Mutex
            runBlocking { verifying.lock() }
            try {
                ui.runOnUiThread { vm.loadMoreFollowers(initial = true) }
                ui.waitForIdle()
                ui.onNodeWithText(name).assertExists()
                ui.onNodeWithText("Load more").assertDoesNotExist()
                ui.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).performTouchInput { click() }
                check(vm.uiState.value.loading && !vm.uiState.value.loadingMore)
            } finally {
                verifying.unlock()
            }
            ui.waitUntil(10_000) { ui.onAllNodesWithText("Load more").fetchSemanticsNodes().isNotEmpty() }
            val nextName = "Follower on the next lookup"
            addSignedFollower(memory, subject, nextName)
            ui.onNodeWithText(nextName).assertDoesNotExist()
            ui.onNodeWithText("Load more").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(nextName).fetchSemanticsNodes().isNotEmpty() }

            // A visible semantics node can still be covered by the system navigation buttons.
            repeat(16) { addSignedFollower(memory, subject, "Reader $it") }
            ui.onNodeWithText("Load more").performClick()
            ui.waitUntil(10_000) { vm.uiState.value.run { rows.size == 18 && !loadingMore } }
            ui.onNode(hasScrollToIndexAction()).performScrollToIndex(18)
            val button = ui.onNodeWithText("Load more").assertIsDisplayed().fetchSemanticsNode()
            val safeBottom = ui.runOnIdle {
                val decor = activity.window.decorView
                val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
                decor.height - insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            }
            check(button.boundsInWindow.bottom <= safeBottom) {
                "Follower footer ends at ${button.boundsInWindow.bottom}, below safe bottom $safeBottom"
            }
        } finally {
            pool.onBlockedRelaysChanged(blocks)
        }
    }

    private fun addSignedFollower(memory: MemoryEventStore, subject: String, name: String) = runBlocking {
        val author = NostrSignerInternal(KeyPair())
        val metadata = author.sign(EventTemplate<Event>(100, 0, emptyArray(), """{"name":"$name"}"""))
        val follows = author.sign(EventTemplate<Event>(101, 3, arrayOf(arrayOf("p", subject)), ""))
        for (event in listOf(metadata, follows)) {
            memory.insert(NostrJson.decodeFromString<EventDto>(event.toJson()).toNostrEvent("wss://fixture.invalid"))
        }
    }
}
