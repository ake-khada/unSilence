package com.unsilence.app.ui.profile

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.unsilence.app.MainActivity
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.onboarding.SessionContent
import com.unsilence.app.ui.theme.UnsilenceTheme
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class IdentityWarningDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun followedKeysStayExemptEvenWhenTheDisplayNameIsMixed() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        assertNull(keys.getPublicKeyHex())
        val bootstrap = activity.appBootstrapper
        fun field(name: String) = bootstrap.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(bootstrap)
        val store = field("memoryEventStore") as MemoryEventStore
        val gate = field("initGate") as InitGate
        fun id() = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val previous = store.ownPubkey
        val owner = id()
        val known = id()
        val stranger = id()
        val spelling = "Al\u0435x"
        val badge = "Possible impersonation: name matches Alex"
        val now = System.currentTimeMillis() / 1000
        fun profile(author: String, label: String) = store.insert(
            EventDto(id(), author, 0, """{"display_name":"$label"}""", now, emptyList(), "0".repeat(128)).toNostrEvent(""),
        )
        fun expectWarning(show: Boolean) {
            ui.waitUntil(5_000) {
                ui.onAllNodesWithContentDescription(badge).fetchSemanticsNodes().isNotEmpty() == show
            }
            if (show) ui.onNodeWithContentDescription(badge).assertIsDisplayed()
            ui.onNodeWithText(spelling).assertIsDisplayed()
        }
        try {
            keys.saveAmberLogin(owner)
            gate.beginSession(owner)
            store.ownPubkey = owner
            profile(known, "Alex")
            profile(stranger, spelling)
            store.updateFollows(owner, setOf(known), now - 2)
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        SessionContent(owner) { UserProfileScreen({}, stranger, "identity", {}) }
                    }
                }
            }
            ui.waitUntil(5_000) { ui.onAllNodesWithText(spelling).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(WotLookup.Pending, store.displayWotFor(stranger))
            expectWarning(false)
            store.markWotSubjectsQueried(listOf(stranger))
            expectWarning(true)
            store.updateFollows(owner, setOf(known, stranger), now - 1)
            expectWarning(false)
            store.updateFollows(owner, setOf(known), now)
            expectWarning(true)
        } finally {
            ui.activityRule.scenario.close()
            gate.invalidateSession()
            store.ownPubkey = previous
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }
}
