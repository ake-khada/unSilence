package com.unsilence.app.ui.thread

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.network.Nip05VerificationController
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.common.NoOpNip05VerificationController
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.feed.PostActionsBottomSheet
import com.unsilence.app.ui.shared.CardDataFlow
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivateReplyDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val other = "ab".repeat(32)
    private val message = "Private only https://example.org/no-preview.jpg"

    @Test fun overlappingPrivateSurfacesKeepWindowSecureAndPreserveExistingPolicy() {
        var showingBody by mutableStateOf(false)
        var showingEditor by mutableStateOf(false)
        lateinit var window: Window
        ui.setContent {
            window = requireNotNull(LocalActivity.current).window
            if (showingBody) SecureWindow()
            if (showingEditor) SecureWindow()
        }
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        fun isSecure() = window.attributes.flags and secure != 0
        ui.runOnIdle { assertFalse(isSecure()); showingBody = true }
        ui.runOnIdle { assertTrue(isSecure()); showingEditor = true }
        ui.runOnIdle { assertTrue(isSecure()); showingBody = false }
        ui.runOnIdle { assertTrue("Editor must remain protected after the reader leaves", isSecure()); showingEditor = false }
        ui.runOnIdle { assertFalse(isSecure()); window.addFlags(secure); showingEditor = true }
        ui.runOnIdle { assertTrue(isSecure()); showingEditor = false }
        ui.runOnIdle { assertTrue("Keep pre-existing window policy", isSecure()); window.clearFlags(secure) }
    }

    @Test fun privateReplyIsAbsentFromTheLongPressMenu() {
        var dismissed = false
        ui.setContent {
            UnsilenceTheme {
                PostActionsBottomSheet(
                    authorPubkey = other, authorProfile = null, onDismiss = { dismissed = true },
                    onCopyText = null, onCopyLink = { fail() }, onShare = { fail() },
                    onMuteUser = { fail() }, onReport = { fail() },
                )
            }
        }
        ui.onNodeWithText("Copy link").assertExists()
        ui.onNodeWithText("Reply privately").assertDoesNotExist()
        ui.runOnIdle { assertFalse(dismissed) }
    }

    @Test fun failedInboxCheckCanOnlyRetryTheLookup() {
        var checks = 0
        ui.setContent {
            UnsilenceTheme {
                PrivateReplyEditor(other, null, message, false, false, false,
                    "Couldn’t check your private inbox. Try again.",
                    {}, { checks++ }, { fail() }, { fail("Unexpected send") }, { fail() })
            }
        }
        ui.onNodeWithText("Retry").performClick()
        ui.onNode(hasSetTextAction()).assertTextContains(message)
        ui.onNodeWithText("Confirm").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, checks) }
    }

    @Test fun confirmationOnlyNamesRecipientCancelKeepsBodyRetryCannotEdit() {
        var text by mutableStateOf("")
        var review by mutableStateOf(false)
        var pending by mutableStateOf(false)
        var confirmations = 0
        var dismissed = false
        lateinit var window: Window
        ui.setContent {
            window = requireNotNull(LocalActivity.current).window
            UnsilenceTheme(dark = false) {
                Column(Modifier.widthIn(max = 320.dp)) {
                    PrivateReplyEditor(other, null, text, review, pending, false,
                        if (pending) "Your copy is unconfirmed." else null,
                        { text = it }, { review = true }, { review = false },
                        { confirmations++; pending = true }, { dismissed = true })
                }
            }
        }
        ui.runOnIdle { assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
        fun reviewFromEditor() {
            // Cancel focuses the editor again. Its bottom bar moves while the IME slides in.
            val decor = window.decorView
            val ime = WindowInsetsCompat.Type.ime()
            val reviewButton = ui.onNodeWithText("Review")
            ui.waitUntil(5_000) {
                val insets = ViewCompat.getRootWindowInsets(decor) ?: return@waitUntil false
                insets.isVisible(ime) && insets.getInsets(ime).bottom > 0 &&
                    reviewButton.fetchSemanticsNode().boundsInWindow.bottom <= decor.height - insets.getInsets(ime).bottom
            }
            reviewButton.assertIsDisplayed().assertIsEnabled().performClick()
            // Visibility flips before the inset animation ends. Wait for the real Confirm target
            // to reach the bottom bar so the next touch cannot land on the moving content.
            val confirm = ui.onNode(hasClickAction() and hasText("Confirm"))
            ui.waitUntil(5_000) {
                val insets = ViewCompat.getRootWindowInsets(decor) ?: return@waitUntil false
                val bottom = decor.height - insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val bounds = confirm.fetchSemanticsNode().boundsInWindow
                !insets.isVisible(ime) && bounds.bottom <= bottom &&
                    bottom - bounds.bottom <= 24 * decor.resources.displayMetrics.density
            }
        }
        ui.onNodeWithText("Review").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput(message)
        reviewFromEditor()
        ui.onNodeWithText("This reply will only appear", substring = true).assertExists()
        ui.onNodeWithText("public", substring = true).assertDoesNotExist()
        ui.onNodeWithText("npub1", substring = true).assertExists()
        ui.onNodeWithText("Encrypted copies go to both private inboxes", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNode(hasSetTextAction()).assertTextContains(message)
        ui.runOnIdle { assertEquals(0, confirmations) }
        reviewFromEditor()
        ui.onNode(hasClickAction() and hasText("Confirm")).assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(pending); assertEquals(1, confirmations) }
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        ui.onNodeWithText("Retry").performClick()
        ui.runOnIdle {
            assertEquals(2, confirmations)
            assertFalse(dismissed)
        }
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Close without retrying?").assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertFalse(dismissed) }
    }

    @Test fun authenticationIsNamedOptionalAndConsumedByOneConfirmationOrRetry() {
        val first = "wss://mine.example"
        val second = "wss://shared.example/inbox"
        var reviewing by mutableStateOf(true)
        var pending by mutableStateOf(false)
        val attempts = mutableListOf<Set<String>>()
        ui.setContent {
            UnsilenceTheme {
                Column(Modifier.widthIn(max = 320.dp)) {
                    PrivateReplyEditor(other, null, message, reviewing, pending, false,
                        if (pending) "An inbox relay rejected a copy." else null,
                        {}, { reviewing = true }, { reviewing = false },
                        { attempts.add(it); pending = true }, { fail() },
                        authRelays = if (pending) listOf(second) else listOf(first, second))
                }
            }
        }
        ui.onNodeWithText("may link you to the recipient", substring = true).assertExists()
        ui.onNodeWithText(first).assertIsOff().performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText(second).assertIsOff()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText(first).assertDoesNotExist()
        ui.onNodeWithText("Review").performClick()
        ui.onNodeWithText(first).assertIsOff()
        ui.onNodeWithText(second).assertIsOff().performScrollTo().performClick().assertIsOn()
        ui.onNode(hasClickAction() and hasText("Confirm")).performClick()
        ui.onNodeWithText(first).assertDoesNotExist()
        ui.onNodeWithText(second).assertIsOff()
        ui.onNodeWithText("An inbox relay rejected a copy.").assertExists()
        ui.onNodeWithText("Retry").performClick()
        ui.onNodeWithText(second).assertIsOff().performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("Retry").performClick()
        ui.onNodeWithText(second).assertIsOff()
        ui.runOnIdle { assertEquals(listOf(setOf(second), emptySet(), setOf(second)), attempts) }
    }

    @Test fun profileArrivingAfterLoadUpdatesThePrivateSender() {
        val profile = MutableStateFlow<UserEntity?>(null)
        val note = ThreadRumor("private", other, 50L, 1, listOf(listOf("e", "root")), message)
        val rows = projectPrivateThread("root", emptyList(), listOf(note.forModeration()), "me", emptySet(), emptySet()) { WotLookup.Pending }
        val verifier = object : Nip05VerificationController by NoOpNip05VerificationController {
            override fun requestIfEligible(pubkey: String, nip05: String) = fail("Private sender verification")
        }
        var showing by mutableStateOf(true)
        ui.setContent {
            UnsilenceTheme {
                CompositionLocalProvider(LocalNip05VerificationController provides verifier) {
                    if (showing) Column(Modifier.widthIn(max = 320.dp)) {
                        rows.Below("root", 0, WotScoreFilter(), SensitiveContentMode.BLUR) { key ->
                            assertEquals(other, key)
                            CardDataFlow(profile) { profile.value }
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("ababab…abab").assertIsDisplayed()
        ui.runOnIdle { profile.value = UserEntity(other, name = "mira", displayName = "Mira Chen", nip05 = "mira@example.org") }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Mira Chen").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Mira Chen").assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithText("ababab…abab").assertDoesNotExist()
        ui.onNodeWithContentDescription("Private reply").assertIsDisplayed()
        ui.onNodeWithText(message).assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithContentDescription("Public actions unavailable for private replies")
            .assertIsDisplayed().assertIsNotEnabled().assertHasNoClickAction()
        ui.onAllNodes(hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).assertCountEquals(0)
        ui.runOnIdle { showing = false }
        ui.waitUntil(5_000) { profile.subscriptionCount.value == 0 }
        ui.onNodeWithText("Mira Chen").assertDoesNotExist()
    }

    @Test fun smallScreenKeepsShortSenderNameBesideLockInDeepReply() =
        checkSenderHeader(scale = 1.3f, ageSeconds = 480L, timestamp = "8m")

    @Test fun accessibilityTextKeepsTheSenderAndLockInDeepReply() =
        checkSenderHeader(scale = 1.7f, ageSeconds = 17 * 3600L, timestamp = "17h")

    private fun checkSenderHeader(scale: Float, ageSeconds: Long, timestamp: String) {
        val sender = MutableStateFlow(UserEntity(other, name = "Mira", nip05 = "mira@example.org"))
        val sent = 1_700_000_000L
        val now = mutableLongStateOf((sent + ageSeconds) * 1_000)
        val note = ThreadRumor("private", other, sent, 1, listOf(listOf("e", "root")), message)
        val rows = projectPrivateThread("root", emptyList(), listOf(note.forModeration()), "me", emptySet(), emptySet()) {
            WotLookup.Scored(WotAssertionEntity(other, "me", 95))
        }
        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, scale),
                LocalMinuteClock provides now,
            ) {
                UnsilenceTheme(textSize = AppTextSize.Larger) {
                    Column(Modifier.widthIn(max = 320.dp)) {
                        rows.Below("root", 9, WotScoreFilter(), SensitiveContentMode.BLUR) {
                            CardDataFlow(sender) { sender.value }
                        }
                    }
                }
            }
        }
        ui.onNodeWithContentDescription("Private reply").assertIsDisplayed()
        ui.onNodeWithText("95").assertIsDisplayed()
        ui.onNodeWithText(timestamp).assertIsDisplayed()
        val time = ui.onNodeWithText(timestamp, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val lock = ui.onNodeWithContentDescription("Private reply").fetchSemanticsNode().boundsInRoot
        val dots = ui.onAllNodesWithText(" · ", useUnmergedTree = true).fetchSemanticsNodes()
        val score = ui.onNodeWithText("95", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Expected score, lock, time", score.right <= lock.left && lock.right <= time.left)
        assertTrue("Missing dot between lock and time", dots.any {
            it.boundsInRoot.center.x > lock.right && it.boundsInRoot.center.x < time.left
        })
        ui.onNodeWithContentDescription("Private reply").assertWidthIsEqualTo(14.dp).assertHeightIsEqualTo(14.dp)
        assertTrue("Lock outside the timestamp line", lock.center.y in time.top..time.bottom)
        val layout = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText("Mira").assertIsDisplayed().assertHasNoClickAction()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertFalse("Private sender name was clipped", layout.single().isLineEllipsized(0))
    }

    @Test fun unlockingRequiresDiscardAndNeverPassesPrivateTextBackToPublic() {
        var switched = false
        ui.setContent {
            UnsilenceTheme {
                PrivateReplyEditor(other, null, message, false, false, false, null,
                    {}, { fail() }, { fail() }, { fail() }, { fail() }, onUnlock = { switched = true })
            }
        }
        val toggle = ui.onNodeWithContentDescription("Switch to public reply")
        toggle.assertHasClickAction().performClick()
        ui.onNodeWithText("Discard private reply?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNode(hasSetTextAction()).assertTextContains(message)
        ui.runOnIdle { assertFalse(switched) }
        toggle.performClick()
        ui.onNodeWithText("Discard").performClick()
        ui.runOnIdle { assertTrue(switched) }
    }

    @Test fun nestedPrivateAvatarOpensOnlyTheSenderAndTheArrowCountsBothChildren() {
        fun note(id: String, parent: String) = ThreadRumor(id, other, 50L, 1, listOf(
            listOf("e", "root", "", "root"), listOf("e", parent, "", "reply"),
        ), message).forModeration()
        val public = flattenThreadReplies("root", listOf(note("public", "root")), coordinateScoped = false)
        val rows = projectPrivateThread("root", public, listOf(
            note("first", "public"), note("child", "first"), note("second", "first"),
        ), "me", emptySet(), emptySet()) { WotLookup.Absent }
        var opened: String? = null
        ui.setContent {
            UnsilenceTheme {
                Column(Modifier.widthIn(max = 320.dp)) {
                    rows.Below("public", 1, WotScoreFilter(), SensitiveContentMode.BLUR,
                        onProfileClick = { opened = it }) { null }
                }
            }
        }
        ui.onAllNodesWithContentDescription("Open sender profile").assertCountEquals(3).onFirst()
            .assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp).performTouchInput { click() }
        ui.runOnIdle { assertEquals(other, opened) }
        ui.onNode(hasContentDescription("Reply unavailable") and hasText("2"))
            .assertIsNotEnabled().assertHasNoClickAction()
        ui.onAllNodesWithText(message).onFirst().assertHasNoClickAction()
    }

    @Test fun lowScoreAndSensitiveContentRemainProtectedUntilRevealed() {
        val note = ThreadRumor("private", other, 50L, 1,
            listOf(listOf("e", "root"), listOf("content-warning", "sensitive")), message)
        val rows = projectPrivateThread("root", emptyList(), listOf(note.forModeration()), "me", emptySet(), emptySet()) { WotLookup.Pending }
        var mode by mutableStateOf(SensitiveContentMode.BLUR)
        ui.setContent {
            UnsilenceTheme {
                rows.Below("root", 0, WotScoreFilter(true, 71), mode) { null }
            }
        }
        ui.onNodeWithText(message).assertDoesNotExist()
        ui.onNodeWithText("Tap to reveal").performClick()
        ui.onNodeWithText(message).assertDoesNotExist()
        ui.onNodeWithText("Sensitive content · Show text").performClick()
        ui.onNodeWithText(message).assertExists()
        ui.runOnIdle { mode = SensitiveContentMode.HIDE }
        ui.onNodeWithText(message).assertDoesNotExist()
    }
}
