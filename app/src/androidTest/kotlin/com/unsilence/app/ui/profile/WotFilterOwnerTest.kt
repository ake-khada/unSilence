package com.unsilence.app.ui.profile

import android.os.Build
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.relay.WotScoreFilter
import com.unsilence.app.ui.onboarding.RootViewModel
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class WotFilterOwnerTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun loginSelectsOneThresholdAndLogoutRevokesTheOldSettingsWriter() {
        val activity = ui.activity
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        check(keys.getPublicKeyHex() == null)
        val root = ui.runOnIdle { ViewModelProvider(activity)[RootViewModel::class.java] }
        val filter = activity.relayPreferencesStore.wotScoreFilter
        fun syntheticOwner() = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val a = syntheticOwner()
        val b = syntheticOwner()

        fun signIn(owner: String, expected: WotScoreFilter): FiltersViewModel {
            keys.saveAmberLogin(owner)
            ui.runOnIdle { root.onOnboardingComplete() }
            ui.waitUntil(10_000) { root.isLoggedIn && filter.value == expected }
            return ui.runOnIdle {
                ViewModelProvider(activity)["filters-" + root.sessionId, FiltersViewModel::class.java]
            }
        }
        fun signOut() {
            ui.runOnIdle { root.logout() }
            ui.waitUntil(15_000) { !root.isLoggingOut && keys.getPublicKeyHex() == null }
            assertNull(filter.value)
        }
        try {
            ui.waitUntil(10_000) { !root.opening }
            val first = signIn(a, WotScoreFilter())
            ui.runOnIdle { first.setMinimumWotScore(67) }
            ui.waitUntil { filter.value == WotScoreFilter(true, 67) }
            signOut()

            val second = signIn(b, WotScoreFilter())
            ui.runOnIdle { first.setMinimumWotScore(99) }
            ui.waitUntil { first.pendingEdits.count.value == 0 }
            assertEquals(WotScoreFilter(), filter.value)
            ui.runOnIdle { second.setMinimumWotScore(12) }
            ui.waitUntil { filter.value == WotScoreFilter(true, 12) }
            signOut()
            signIn(a, WotScoreFilter(true, 67))
        } finally {
            if (keys.getPublicKeyHex() in setOf(a, b)) signOut()
        }
    }
}
