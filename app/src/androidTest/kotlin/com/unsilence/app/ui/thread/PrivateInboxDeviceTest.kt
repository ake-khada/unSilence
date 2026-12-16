package com.unsilence.app.ui.thread

import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.*
import com.unsilence.app.ui.notifications.NotificationsScreen
import com.unsilence.app.ui.onboarding.SessionContent
import com.unsilence.app.ui.profile.ProfileScreen
import com.unsilence.app.ui.relays.RelayManagementScreen
import com.unsilence.app.ui.profile.UserProfileScreen
import com.unsilence.app.ui.theme.UnsilenceTheme
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PrivateInboxDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun id() = UUID.randomUUID().toString().replace("-", "").repeat(2)
    private fun field(instance: Any, name: String) =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)

    @Test fun oneSessionShowsProtectedCardsWithoutPublicActionsOrIndexing() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        assertNull(keys.getPublicKeyHex())
        val owner = id()
        val author = id()
        val parent = id()
        val now = System.currentTimeMillis() / 1000
        val gate = field(activity.appBootstrapper, "initGate") as InitGate
        val store = field(activity.appBootstrapper, "memoryEventStore") as MemoryEventStore
        val original = store.ownPubkey
        val incoming = ThreadRumor(id(), author, now, 1, listOf(listOf("e", parent), listOf("p", owner)), "Received fixture")
        val own = ThreadRumor(id(), owner, now - 1, 1, listOf(listOf("e", parent), listOf("p", author)), "Sender fixture")
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        fun protected() = activity.window.attributes.flags and secure != 0
        var screen by mutableStateOf("control")
        var opened: String? = null
        fun open(root: String) { opened = root; screen = "thread" }
        try {
            keys.saveAmberLogin(owner)
            gate.beginSession(owner) // Keep relay readiness pending. No signer, socket or publication in this test.
            store.ownPubkey = owner
            runBlocking { activity.relayPreferencesStore.ensureWotPrefsOwner(owner) }
            store.insert(EventDto(parent, owner, 1, "Public fixture", now - 10, emptyList(), "0".repeat(128)).toNostrEvent(""))
            val inbox = ui.runOnIdle { ViewModelProvider(activity)[PrivateInbox::class.java] }
            val thread = ui.runOnIdle { ViewModelProvider(activity)[ThreadViewModel::class.java] }
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        SessionContent(owner) {
                            CompositionLocalProvider(LocalPrivateInbox provides inbox) {
                                Box(Modifier.width(320.dp)) {
                                    when (screen) {
                                        "control" -> PrivateInboxButton()
                                        "relays" -> RelayManagementScreen({}, {}, {})
                                        "notifications" -> NotificationsScreen(::open, {}, {}, {}, hiltViewModel())
                                        "thread" -> ThreadScreen(onArticleClick = { _, _ -> }, eventId = parent,
                                            entryId = parent, onDismiss = {}, viewModel = thread)
                                        "sender" -> UserProfileScreen(onArticleClick = {}, pubkey = author, entryId = "sender",
                                            onDismiss = {}, onNoteClick = ::open)
                                        "profile" -> ProfileScreen(onArticleClick = {}, onOpenSettings = {}, onEditProfile = {},
                                            onNoteClick = ::open)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { inbox.ready }
            ui.runOnIdle { inbox.resume(); assertFalse(inbox.enabled); screen = "relays" }
            ui.onNodeWithText("Private inbox").performClick()
            ui.onNodeWithText("Your signed list is public", substring = true).assertIsDisplayed()
            ui.onNodeWithText("Refresh").assertHasClickAction()
            ui.onNodeWithText("Waiting for your relays.").assertIsDisplayed()
            val address = "wss://inbox.invalid"
            ui.runOnIdle {
                // Supply the result of a signed-list lookup without completing the network gate.
                @Suppress("UNCHECKED_CAST")
                val listed = field(inbox, "listed\$delegate") as MutableState<List<String>?>
                listed.value = listOf(address)
            }
            ui.onNodeWithText(address).assertIsDisplayed().assertHasNoClickAction()
            ui.onNodeWithText("Listed").assertHasNoClickAction()
            ui.onNodeWithText("Publish").assertDoesNotExist()
            ui.onNodeWithText("Test").assertDoesNotExist()
            ui.onNodeWithContentDescription("Remove relay").assertDoesNotExist()
            ui.runOnIdle { assertFalse(inbox.enabled); screen = "control" }
            val toggle = ui.onNodeWithContentDescription("Private replies")
            toggle.assertHasClickAction().assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
                .assert(hasStateDescription("Live replies off")).performClick()
            ui.onNodeWithText("Amber decrypts", substring = true).assertExists()
            ui.onNodeWithText("Enable").performClick()
            ui.waitUntil(5_000) { inbox.enabled }
            ui.onNodeWithText("Waiting for your relays.").assertIsDisplayed()
            ui.onNodeWithText("Close").performClick()
            toggle.assert(hasStateDescription("Live replies on")).assertHasClickAction()

            // A completed explicit Load must not suppress arrivals on an already open public thread.
            ui.runOnIdle { screen = "thread" }
            ui.onNodeWithText("Public fixture").assertExists()
            fun load(vararg replies: ThreadRumor) {
                ui.runOnIdle {
                    thread.reader.load(InboxThread(parent, now - 10)) {
                        InboxPage(replies.toList(), true).forThread(parent, emptyList(), owner, null, emptySet()) {
                            WotLookup.Pending
                        }
                    }
                }
                ui.waitUntil(5_000) { thread.reader.replies != null }
            }
            load()
            ui.runOnIdle { inbox.receive(InboxUpdate.Reply(incoming)) }
            ui.waitUntil(5_000) { inbox.page?.rows?.size == 1 }
            ui.onNodeWithText(incoming.content).assertExists()
            ui.runOnIdle { assertTrue(protected()) }
            ui.onNodeWithText("Hide private replies").performClick()
            ui.runOnIdle {
                assertNull(thread.reader.replies)
                assertNull(inbox.page)
                assertFalse(protected())
                inbox.refresh()
            }
            ui.onNodeWithText(incoming.content).assertDoesNotExist()
            load(own)
            ui.runOnIdle { inbox.receive(InboxUpdate.Reply(incoming)) }
            ui.waitUntil(5_000) { inbox.page?.rows?.size == 1 }
            ui.onNodeWithText(own.content).assertExists()
            ui.onNodeWithText(incoming.content).assertExists()
            ui.runOnIdle { inbox.receive(InboxUpdate.Reply(own)) }
            ui.waitUntil(5_000) { inbox.page?.rows?.size == 2 }
            ui.onAllNodesWithText(own.content).assertCountEquals(1)
            ui.onAllNodesWithText(incoming.content).assertCountEquals(1)
            ui.runOnIdle { screen = "control" }
            ui.waitUntil(5_000) { thread.reader.replies == null }
            ui.runOnIdle {
                inbox.receive(InboxUpdate.Reply(own))
                inbox.receive(InboxUpdate.Reply(incoming))
                inbox.receive(InboxUpdate.Reply(incoming))
            }
            ui.waitUntil(5_000) { inbox.unread }
            ui.runOnIdle { screen = "notifications" }
            ui.waitUntil(5_000) { !inbox.unread }
            ui.onNodeWithText(incoming.content).assertIsDisplayed()
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.onNodeWithContentDescription("Private reply").assertIsDisplayed()
            ui.onNodeWithContentDescription("Actions unavailable for private replies").assertDoesNotExist()
            ui.runOnIdle {
                assertTrue(protected())
                assertNull(store.getNostrEvent(incoming.id))
                assertNull(store.getNostrEvent(own.id))
            }
            ui.onNodeWithText(incoming.content).performClick()
            ui.runOnIdle { assertEquals(parent, opened) }
            ui.onNodeWithText("Public fixture").assertExists()
            ui.onNodeWithText(incoming.content).assertExists().assertHasNoClickAction()
            ui.onAllNodesWithContentDescription("Actions unavailable for private replies")
                .assertCountEquals(2).onFirst().assertIsNotEnabled().assertHasNoClickAction()
            ui.onNodeWithText(own.content).assertExists()
            ui.runOnIdle { screen = "sender" }
            ui.onNodeWithText("Replies").performClick()
            ui.onNodeWithText(incoming.content).performScrollTo().assertIsDisplayed()
            ui.onNodeWithContentDescription("Actions unavailable for private replies").assertIsNotEnabled().assertHasNoClickAction()
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.runOnIdle { screen = "profile" }
            ui.onNodeWithText("Replies").performClick()
            ui.onNodeWithText(own.content).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(incoming.content).assertDoesNotExist()
            ui.runOnIdle { assertTrue(protected()); inbox.pause() }
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.runOnIdle {
                inbox.receive(InboxUpdate.Reply(incoming))
                assertNull(inbox.page)
                assertFalse(protected())
                assertFalse(inbox.unread)
                inbox.setListening(false)
            }
            ui.waitUntil(5_000) { inbox.ready && !inbox.enabled }
        } finally {
            ui.activityRule.scenario.close()
            runBlocking { activity.relayPreferencesStore.clearActiveWotFilter() }
            gate.invalidateSession()
            store.ownPubkey = original
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }
}
