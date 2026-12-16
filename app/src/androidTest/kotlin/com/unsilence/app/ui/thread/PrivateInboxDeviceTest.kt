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
import com.unsilence.app.ui.compose.ComposeScreen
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
        val theirPost = id()
        val now = System.currentTimeMillis() / 1000
        val gate = field(activity.appBootstrapper, "initGate") as InitGate
        val store = field(activity.appBootstrapper, "memoryEventStore") as MemoryEventStore
        val original = store.ownPubkey
        val incoming = ThreadRumor(id(), author, now, 1, listOf(listOf("e", parent), listOf("p", owner)), "Received fixture")
        val own = ThreadRumor(id(), owner, now + 1, 1, listOf(
            listOf("e", parent, "", "root"), listOf("e", incoming.id, "", "reply"), listOf("p", author),
        ), "Sender fixture")
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        fun protected() = activity.window.attributes.flags and secure != 0
        var screen by mutableStateOf("restored")
        var privateVisit = 0
        lateinit var editor: PrivateReplyViewModel
        var opened: String? = null
        var profileOpened: String? = null
        fun open(root: String) { opened = root; screen = "thread" }
        try {
            keys.saveAmberLogin(owner)
            gate.beginSession(owner) // Keep relay readiness pending. No signer, socket or publication in this test.
            store.ownPubkey = owner
            runBlocking { activity.relayPreferencesStore.ensureWotPrefsOwner(owner) }
            store.insert(EventDto(parent, owner, 1, "Public fixture", now - 10, emptyList(), "0".repeat(128)).toNostrEvent(""))
            store.insert(EventDto(theirPost, author, 1, "Their public note", now - 11, emptyList(), "0".repeat(128)).toNostrEvent(""))
            val inbox = ui.runOnIdle { ViewModelProvider(activity)[PrivateInbox::class.java] }
            val thread = ui.runOnIdle { ViewModelProvider(activity)[ThreadViewModel::class.java] }
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        SessionContent(owner) {
                            CompositionLocalProvider(
                                LocalPrivateInbox provides inbox,
                                LocalReplyToPrivate provides { row ->
                                    assertTrue(inbox.beginReply(row))
                                    privateVisit++
                                    screen = "locked"
                                },
                            ) {
                                Box(Modifier.width(320.dp)) {
                                    when (screen) {
                                        "restored", "locked" -> {
                                            val model: PrivateReplyViewModel = hiltViewModel(key = "incoming-$privateVisit")
                                            SideEffect { editor = model }
                                            PrivateReplyScreen(null, onDismiss = { screen = "closed" }, model = model)
                                        }
                                        "public" -> ComposeScreen({}, replyToEventId = theirPost)
                                        "self" -> ComposeScreen({}, replyToEventId = parent)
                                        "relays" -> RelayManagementScreen({}, {}, {})
                                        "notifications" -> NotificationsScreen(::open, { profileOpened = it }, {}, {}, hiltViewModel())
                                        "thread" -> ThreadScreen(onArticleClick = { _, _ -> }, eventId = parent,
                                            entryId = parent, onDismiss = {}, viewModel = thread,
                                            onAuthorClick = { profileOpened = it; screen = "sender" })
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
            // A restored locked visit without its in-memory handoff closes without creating a public editor.
            ui.waitUntil(5_000) { screen == "closed" }
            ui.onNode(hasSetTextAction()).assertDoesNotExist()
            ui.runOnIdle { inbox.resume(); screen = "relays" }
            ui.waitUntil(5_000) { inbox.problem == "Waiting for your relays." }
            val connection = ui.runOnIdle { field(inbox, "connectionJob") }
            ui.onNodeWithText("Private inbox").performClick()
            ui.onNodeWithText("Your signed list is public", substring = true).assertIsDisplayed()
            ui.onNodeWithText("Refresh").assertHasClickAction()
            ui.waitUntil(5_000) { inbox.problem == "Waiting for your relays." }
            ui.onNodeWithText("Waiting for your relays.").assertIsDisplayed()
            val address = "wss://inbox.invalid"
            ui.runOnIdle {
                // Supply the result of a signed-list lookup without completing the network gate.
                @Suppress("UNCHECKED_CAST")
                val listed = field(inbox, "listed\$delegate") as MutableState<List<String>?>
                listed.value = listOf(address)
            }
            ui.onNodeWithText(address).performScrollTo().assertIsDisplayed().assertHasNoClickAction()
            ui.onNodeWithText("Listed").assertHasNoClickAction()
            ui.onNodeWithText("Publish").assertDoesNotExist()
            ui.onNodeWithText("Test").assertDoesNotExist()
            ui.onNodeWithContentDescription("Remove relay").assertDoesNotExist()
            ui.runOnIdle {
                inbox.resume()
                assertSame(connection, field(inbox, "connectionJob"))
                screen = "thread"
            }
            ui.onNodeWithText("Public fixture").assertExists()
            ui.onNodeWithText("Private replies").assertDoesNotExist()
            ui.onNodeWithText("Hide private replies").assertDoesNotExist()
            ui.runOnIdle {
                assertSame(connection, field(inbox, "connectionJob"))
                inbox.receive(InboxUpdate.Reply(incoming))
            }
            ui.waitUntil(5_000) { inbox.page?.rows?.size == 1 }
            ui.onNodeWithText(incoming.content).assertExists().assertHasNoClickAction()
            ui.onNode(hasContentDescription("Replies") and hasText("1")).assertIsDisplayed()
            ui.onNodeWithText("1 reply").assertIsDisplayed()
            ui.onNodeWithContentDescription("Open sender profile").assertHasClickAction()
                .assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
                .performTouchInput { click() }
            ui.onNodeWithText("Replies").assertExists()
            ui.runOnIdle {
                assertEquals(author, profileOpened)
                assertNull(opened)
                assertEquals(0, privateVisit)
                profileOpened = null
                screen = "thread"
            }
            ui.onNodeWithText(incoming.content).assertExists()
            ui.runOnIdle {
                assertTrue(protected())
                assertSame(connection, field(inbox, "connectionJob"))
                inbox.receive(InboxUpdate.Reply(own))
                inbox.receive(InboxUpdate.Reply(incoming))
            }
            ui.waitUntil(5_000) { inbox.page?.rows?.size == 2 }
            ui.onAllNodesWithText(own.content).assertCountEquals(1)
            ui.onAllNodesWithText(incoming.content).assertCountEquals(1)
            ui.onNode(hasContentDescription("Replies") and hasText("2")).assertIsDisplayed()
            ui.onNodeWithText("2 replies").assertIsDisplayed()
            ui.onNode(hasContentDescription("Reply privately") and hasText("1")).assertHasClickAction()
            ui.runOnIdle { assertEquals(0, store.replyCount(parent)) }
            ui.waitUntil(5_000) { inbox.unread }
            ui.runOnIdle { screen = "notifications" }
            ui.waitUntil(5_000) { !inbox.unread }
            val guidance = ui.onNodeWithText("Private replies · $AMBER_REQUIRED")
            guidance.assertDoesNotExist()
            @Suppress("UNCHECKED_CAST")
            val problem = ui.runOnIdle { field(inbox, "problem\$delegate") as MutableState<String?> }
            ui.runOnIdle { problem.value = AMBER_REQUIRED }
            guidance.assertIsDisplayed().assertHasNoClickAction()
            ui.onNodeWithText(incoming.content).assertIsDisplayed()
            ui.runOnIdle { problem.value = null }
            guidance.assertDoesNotExist()
            ui.onNodeWithText(incoming.content).assertIsDisplayed()
            val action = ui.onNodeWithText("replied privately", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val names = ui.onAllNodesWithText("${author.take(6)}…${author.takeLast(4)}", useUnmergedTree = true)
                .assertCountEquals(2).fetchSemanticsNodes().map { it.boundsInRoot }
            assertTrue(names.first().bottom < action.top && action.bottom < names.last().top)
            assertTrue(names.last().bottom < ui.onNodeWithText(incoming.content, useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot.top)
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.onNodeWithContentDescription("Private reply").assertIsDisplayed()
            ui.onNodeWithContentDescription("Private replies").assertDoesNotExist()
            ui.onNodeWithContentDescription("Reply privately").assertDoesNotExist()
            ui.onNodeWithContentDescription("Public actions unavailable for private replies").assertDoesNotExist()
            ui.runOnIdle {
                assertTrue(protected())
                assertNull(store.getNostrEvent(incoming.id))
                assertNull(store.getNostrEvent(own.id))
            }
            val avatars = ui.onAllNodesWithContentDescription("Open sender profile", useUnmergedTree = true)
            avatars.assertCountEquals(2)
            for (i in 0..1) {
                avatars[i].assertHasClickAction().performTouchInput { click() }
                ui.runOnIdle { assertEquals(author, profileOpened); assertNull(opened); profileOpened = null }
            }
            ui.onNodeWithText("replied privately").performClick()
            ui.runOnIdle { assertEquals(parent, opened); opened = null; screen = "notifications" }
            ui.onNodeWithText(incoming.content).performClick()
            ui.runOnIdle { assertEquals(parent, opened) }
            ui.onNodeWithText("Public fixture").assertExists()
            ui.onNodeWithText("replied privately").assertDoesNotExist()
            ui.onNodeWithText(incoming.content).assertExists().assertHasNoClickAction()
            ui.onAllNodesWithContentDescription("Public actions unavailable for private replies")
                .assertCountEquals(2).onFirst().assertIsNotEnabled().assertHasNoClickAction()
            ui.onNodeWithText(own.content).assertExists()
            ui.onNodeWithContentDescription("Reply unavailable").assertIsNotEnabled().assertHasNoClickAction()
            ui.onNodeWithContentDescription("Reply privately").performScrollTo().assertHasClickAction().performClick()
            ui.onNodeWithText("Private reply").assertIsDisplayed()
            ui.onNodeWithContentDescription("Private reply only").assertIsNotEnabled()
            ui.onNodeWithContentDescription("Switch to public reply").assertDoesNotExist()
            ui.onNodeWithText("Review").assertIsNotEnabled()
            ui.runOnIdle {
                assertTrue(protected())
                assertSame(connection, field(inbox, "connectionJob"))
                assertEquals(ReplyAudience(parent, incoming.id, author), editor.delivery.incoming(inbox))
                assertNull(inbox.takeReply(owner))
                assertNull(store.getNostrEvent(incoming.id))
                screen = "sender"
            }
            ui.onNodeWithText("Replies").performClick()
            ui.onNodeWithText(incoming.content).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("replied privately").assertDoesNotExist()
            ui.onNodeWithContentDescription("Public actions unavailable for private replies").assertIsNotEnabled().assertHasNoClickAction()
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.onNodeWithContentDescription("Reply privately").performScrollTo().assertHasClickAction().performClick()
            ui.onNodeWithContentDescription("Private reply only").assertIsNotEnabled()
            ui.runOnIdle {
                assertEquals(2, privateVisit)
                screen = "profile"
            }
            ui.onNodeWithText("Replies").performClick()
            ui.onNodeWithText(own.content).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(incoming.content).assertDoesNotExist()
            ui.onNodeWithContentDescription("Reply privately").assertDoesNotExist()
            ui.runOnIdle {
                assertTrue(protected())
                val ownRow = inbox.page!!.rows.single { it.note.id == own.id }.note
                assertFalse(inbox.beginReply(ownRow))
                val row = inbox.page!!.rows.single { it.note.id == incoming.id }.note
                assertFalse(inbox.beginReply(row.copy()))
                assertTrue(inbox.beginReply(row))
                inbox.pause()
                assertFalse(inbox.beginReply(row))
                assertNull(inbox.takeReply(owner))
            }
            ui.onNodeWithText(own.content).assertDoesNotExist()
            ui.runOnIdle {
                inbox.receive(InboxUpdate.Reply(incoming))
                assertNull(inbox.page)
                assertFalse(protected())
                assertFalse(inbox.unread)
            }

            // A covered card must not reveal a sender. An unknown root must not open the rumor.
            val covered = ThreadRumor(id(), author, now, 1, listOf(listOf("e", id()), listOf("p", owner),
                listOf("content-warning", "sensitive")), "Covered fixture")
            ui.runOnIdle {
                screen = "notifications"
                opened = null
                inbox.resume()
                inbox.receive(InboxUpdate.Reply(covered))
            }
            ui.waitUntil(5_000) { inbox.page?.notifications?.size == 1 }
            ui.onNodeWithText("replied privately").assertDoesNotExist()
            ui.onNodeWithContentDescription("Private reply").assertDoesNotExist()
            ui.onNodeWithText(covered.content).assertDoesNotExist()
            ui.onNodeWithText("Sensitive content · Show text").performClick()
            ui.onNodeWithText(covered.content).assertIsDisplayed().performClick()
            ui.onNodeWithContentDescription("Private reply only").assertIsNotEnabled()
            ui.runOnIdle {
                assertTrue(protected())
                assertNull(opened)
                assertEquals(3, privateVisit)
                assertEquals(ReplyAudience(covered.tags.first()[1], covered.id, author), editor.delivery.incoming(inbox))
                assertNull(store.getNostrEvent(covered.id))
                inbox.pause()
                screen = "thread"
            }
            ui.onNodeWithText("Public fixture").assertExists()
            ui.onNodeWithContentDescription("Replies").assertExists()
            ui.onNode(hasContentDescription("Replies") and hasText("2")).assertDoesNotExist()
            ui.onNodeWithText("2 replies").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(0, store.replyCount(parent))
                assertFalse(protected())
                screen = "self"
            }
            ui.onNodeWithContentDescription("Reply privately").assertDoesNotExist()
            ui.runOnIdle { screen = "public" }
            ui.onNodeWithText("Public reply").assertIsDisplayed()
            ui.onNode(hasSetTextAction()).performTextInput("Plain draft")
            ui.onNodeWithContentDescription("Reply privately").assertHasClickAction().performClick()
            ui.onNodeWithText("Private reply").assertIsDisplayed()
            ui.onNodeWithText("Review").assertIsEnabled()
            ui.onNode(hasSetTextAction()).assertTextContains("Plain draft").performTextReplacement("Only in private")
            ui.onNodeWithText("Post").assertDoesNotExist()
            ui.onNodeWithText("Save draft").assertDoesNotExist()
            ui.runOnIdle { assertTrue(protected()) }
            ui.onNodeWithContentDescription("Switch to public reply").performClick()
            ui.onNodeWithText("Discard").performClick()
            ui.onNodeWithText("Public reply").assertIsDisplayed()
            ui.onNodeWithText("Only in private").assertDoesNotExist()
            ui.onNodeWithText("Plain draft").assertDoesNotExist()
            ui.runOnIdle { assertFalse(protected()) }
        } finally {
            ui.activityRule.scenario.close()
            runBlocking { activity.relayPreferencesStore.clearActiveWotFilter() }
            gate.invalidateSession()
            store.ownPubkey = original
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }
}
