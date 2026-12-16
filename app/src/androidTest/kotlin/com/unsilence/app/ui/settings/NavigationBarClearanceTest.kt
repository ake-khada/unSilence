package com.unsilence.app.ui.settings

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.RelayConfig
import com.unsilence.app.data.memory.RelaySet
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.ui.feed.ArticleReaderScreen
import com.unsilence.app.ui.onboarding.SessionContent
import com.unsilence.app.ui.profile.ProfileRelaysScreen
import com.unsilence.app.ui.profile.SettingsScreen
import com.unsilence.app.ui.profile.UserProfileScreen
import com.unsilence.app.ui.relays.RelayManagementScreen
import com.unsilence.app.ui.relays.RelaySetEditorScreen
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.ui.thread.LocalPrivateInbox
import com.unsilence.app.ui.thread.PrivateInbox
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NavigationBarClearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun field(instance: Any, name: String) =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)
    private fun id() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    @Test fun lastTextAndActionsClearSystemNavigation() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        assertNull(keys.getPublicKeyHex())
        val owner = id()
        val other = id()
        val gate = field(activity.appBootstrapper, "initGate") as InitGate
        val store = field(activity.appBootstrapper, "memoryEventStore") as MemoryEventStore
        val previous = store.ownPubkey
        val routes = ApplicationProvider.getApplicationContext<UnsilenceApp>().routes
        val members = (1..16).map { "wss://service-$it.invalid" }
        val set = RelaySet("example", owner, "Test set", members = members)
        val now = System.currentTimeMillis() / 1000
        val article = store.synthesizeFeedRow(
            EventDto(id(), owner, 30023, "A story from the mountains.\n\n".repeat(90), now,
                listOf(listOf("d", "trip"), listOf("title", "Morning")), "0".repeat(128)).toNostrEvent(""),
        )
        val model = article.toEventModel()
        var page by mutableStateOf("")
        val tabs = mapOf(
            "Private inbox" to "where you receive private replies",
            "Search" to "relays used for full-text search",
            "Blocked" to "relays unSilence will never connect to",
        )
        try {
            keys.saveAmberLogin(owner)
            gate.beginSession(owner) // Keep relay readiness pending for the entire fixture.
            store.ownPubkey = owner
            runBlocking { activity.relayPreferencesStore.ensureWotPrefsOwner(owner) }
            members.forEachIndexed { i, address ->
                store.addReadWriteRelay(owner, RelayConfig(address, null))
                store.addSearchRelay(owner, "wss://search-$i.invalid")
                store.addBlockedRelay(owner, "wss://blocked-$i.invalid")
                store.insert(EventDto(id(), other, 1, "Public sample $i", now - i, emptyList(), "0".repeat(128)).toNostrEvent(""))
            }
            val inbox = ui.runOnIdle { ViewModelProvider(activity)[PrivateInbox::class.java] }
            ui.runOnIdle { assertEquals(owner, inbox.owner) }
            ui.runOnIdle {
                @Suppress("UNCHECKED_CAST")
                val listed = field(inbox, "listed\$delegate") as MutableState<List<String>?>
                listed.value = members
                activity.setContent {
                    UnsilenceTheme(AppTextSize.Larger) {
                        SessionContent(owner) {
                            CompositionLocalProvider(LocalPrivateInbox provides inbox) {
                                Box(Modifier.width(320.dp).fillMaxHeight()) {
                                    when (page) {
                                        "Settings" -> SettingsScreen({}, {}, {}, {}, AppTheme.Dark, routes)
                                        "Set" -> RelaySetEditorScreen({}, relaySet = set)
                                        "Relay list" -> ProfileRelaysScreen(owner, {}, onOpenRelay = {})
                                        "My relays", in tabs -> key(page) { RelayManagementScreen({}, {}, {}) }
                                        "Profile" -> UserProfileScreen({}, other, "guest", {})
                                        "Article" -> ArticleReaderScreen(article.id, article, model,
                                            onDismiss = {}, onComment = {}, onReply = {})
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val safeBottom = ui.runOnIdle {
                val decor = activity.window.decorView
                val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
                decor.height - insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            }
            val overlap = mutableListOf<String>()
            for (name in listOf("Settings", "Set", "Relay list", "My relays", "Profile", "Article") + tabs.keys) {
                ui.runOnIdle { page = name }
                if (name in tabs) {
                    val rail = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
                    ui.onAllNodes(rail and hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(name))
                    ui.onNodeWithText(name).performClick()
                    ui.onNodeWithText(tabs.getValue(name)).assertIsDisplayed()
                    ui.onNode(hasText(name) and hasClickAction()).assertIsSelected()
                }
                if (name == "Set") checkRelayKeyboard()
                val bottom = lastVisibleBottom(name)
                if (bottom > safeBottom) overlap.add("$name at $bottom")
            }
            assertTrue("Below $safeBottom px: $overlap", overlap.isEmpty())
        } finally {
            ui.activityRule.scenario.close()
            runBlocking { activity.relayPreferencesStore.clearActiveWotFilter() }
            gate.invalidateSession()
            store.ownPubkey = previous
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }

    private fun checkRelayKeyboard() {
        val window = ui.activity.window
        val decor = window.decorView
        val controller = WindowInsetsControllerCompat(window, decor)
        val ime = WindowInsetsCompat.Type.ime()
        val field = hasText("wss://relay.example.com")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(field)
        val input = ui.onNode(field).performScrollTo()
        val add = ui.onNodeWithContentDescription("Add relay")
        val fullHeight = add.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.height
        input.performClick()
        ui.runOnIdle { controller.show(ime) }
        ui.waitUntil(5_000) { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) == true }
        val safe = ui.runOnIdle { decor.height - checkNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(ime).bottom }
        ui.waitUntil(3_000) { add.fetchSemanticsNode().boundsInWindow.bottom <= safe }
        val action = add.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertEquals(fullHeight, action.height, 1f)
        assertTrue(ui.onNode(isFocused()).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.bottom <= safe)
        ui.runOnIdle { controller.hide(ime) }
        ui.waitUntil(5_000) { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) == false }
    }

    private fun lastVisibleBottom(name: String): Float {
        val vertical = SemanticsProperties.VerticalScrollAxisRange
        val lists = ui.onAllNodes(SemanticsMatcher.keyIsDefined(vertical))
        ui.waitUntil(6_000) { lists.fetchSemanticsNodes().any { it.config[vertical].maxValue() > 0 } }
        repeat(2) {
            lists.onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 20_000f) }
            ui.waitForIdle()
        }
        val axis = lists.fetchSemanticsNodes().first().config[vertical]
        assertTrue("$name must scroll to the end", axis.value() > 0 && axis.value() == axis.maxValue())
        val content = hasClickAction() or hasSetTextAction() or
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState) or
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        return ui.onAllNodes(content).fetchSemanticsNodes().map { it.boundsInWindow }
            .filter { it.width > 0 && it.height > 0 }.maxOf { it.bottom }
    }
}
