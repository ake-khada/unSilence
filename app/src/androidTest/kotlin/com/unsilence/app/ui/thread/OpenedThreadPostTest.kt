package com.unsilence.app.ui.thread

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.WotScoreSnapshot
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.common.ProvideMinuteClock
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OpenedThreadPostTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun openedRootBelowMinimumShowsAlongsideCoveredReplies() =
        checkThread(openReply = false, scoreRoot = true)

    @Test fun openedRootWithoutAScoreShowsAlongsideCoveredReplies() =
        checkThread(openReply = false, scoreRoot = false)

    @Test fun openingAReplyKeepsItsParentAndSiblingCovered() =
        checkThread(openReply = true, scoreRoot = true)

    private fun checkThread(openReply: Boolean, scoreRoot: Boolean) {
        val activity = ui.activity
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.keyManager.getPublicKeyHex() == null)
        val vm = ui.runOnIdle { ViewModelProvider(activity)[ThreadViewModel::class.java] }
        val store = ThreadViewModel::class.java.getDeclaredField("memoryEventStore")
            .apply { isAccessible = true }.get(vm) as MemoryEventStore
        val prefs = activity.relayPreferencesStore
        val previousOwner = store.ownPubkey
        val owner = "0f".repeat(32)
        val group = when {
            openReply -> "7"
            scoreRoot -> "8"
            else -> "9"
        }
        fun key(suffix: Int) = (group + suffix).repeat(32)
        val root = EventDto(id = key(1), pubkey = key(4), kind = 1,
            content = "Original thread post", createdAt = 100, tags = emptyList(),
            sig = "0".repeat(128)).toNostrEvent("")
        fun reply(id: String, text: String) = root.copy(
            id = id, pubkey = key(5), content = text,
            rootId = root.id, replyToId = root.id, tags = listOf(listOf("e", root.id, "", "root")),
        )
        val first = reply(key(2), "First thread reply")
        val sibling = reply(key(3), "Another reply by the same author")
        val opened = if (openReply) first else root
        val covered = if (openReply) root else first
        val initial = runBlocking {
            prefs.ensureWotPrefsOwner(owner)
            checkNotNull(prefs.wotScoreFilter.value)
        }
        try {
            store.ownPubkey = owner
            store.insertBatch(listOf(root, first, sibling))
            val provider = store.activeWotProvider().providerPubkey
            val authors = if (scoreRoot) listOf(first.pubkey, root.pubkey) else listOf(first.pubkey)
            store.restoreWotScores(WotScoreSnapshot(owner, provider, authors.map {
                WotAssertionEntity(it, provider, 49, confirmedAt = System.currentTimeMillis())
            }))
            if (!scoreRoot) assertEquals(WotLookup.Pending, store.wotFor(root.pubkey))
            runBlocking {
                prefs.setMinimumWotScore(owner, 50)
                prefs.wotScoreFilter.first { it == WotScoreFilter(true, 50) }
            }
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        ProvideMinuteClock {
                            ThreadScreen(onArticleClick = { _, _ -> }, eventId = opened.id,
                                entryId = "opened", onDismiss = {}, viewModel = vm)
                        }
                    }
                }
            }
            ui.waitUntil(10_000) {
                val state = vm.uiState.value
                state.focusedNote?.id == root.id && state.replies.size == 2
            }
            ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            ui.onNodeWithText(opened.content).assertIsDisplayed()
            ui.onNodeWithText(covered.content).assertDoesNotExist()
            ui.onNodeWithText(sibling.content).assertDoesNotExist()
            val covers = ui.onAllNodesWithText("Tap to reveal").assertCountEquals(2)
            if (openReply) {
                covers[0].performClick()
                ui.onNodeWithText(root.content).assertIsDisplayed()
                ui.onNodeWithText(sibling.content).assertDoesNotExist()
            }
        } finally {
            ui.activityRule.scenario.close()
            runBlocking {
                prefs.setMinimumWotScore(owner, initial.minimum)
                if (!initial.enabled) prefs.setMinimumWotScore(owner, 0)
                prefs.clearActiveWotFilter()
            }
            store.ownPubkey = previousOwner
        }
    }
}
