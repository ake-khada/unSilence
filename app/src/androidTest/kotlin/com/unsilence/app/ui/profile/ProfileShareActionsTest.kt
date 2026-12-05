package com.unsilence.app.ui.profile

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.IntentCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.intent.IntentCallback
import androidx.test.runner.intent.IntentMonitorRegistry
import com.unsilence.app.MainActivity
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ProfileShareActionsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun offlineProfileCopiesTheFullIdAndSharesTheSameAuthor() {
        val activity = ui.activity
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        check(activity.keyManager.getPublicKeyHex() == null)
        val publicKey = ByteArray(32) { 0x33 }
        val expected = publicKey.toNpub()
        var notice = ""
        val chooser = AtomicReference<Intent>()
        val monitor = IntentMonitorRegistry.getInstance()
        val callback = IntentCallback { intent ->
            if (intent.action == Intent.ACTION_CHOOSER) chooser.set(Intent(intent))
        }
        monitor.addIntentCallback(callback)
        try {
            ui.runOnUiThread {
                activity.setContent {
                    UnsilenceTheme {
                        CompositionLocalProvider(LocalShowSnackbar provides { notice = it }) {
                            UserProfileScreen(onArticleClick = {}, pubkey = "33".repeat(32), entryId = "share-test", onDismiss = {})
                        }
                    }
                }
            }
            ui.onNodeWithContentDescription("Profile actions").performClick()
            ui.onNodeWithText("Copy user ID").performClick()
            ui.runOnIdle {
                val clip = activity.getSystemService(ClipboardManager::class.java).primaryClip
                assertEquals(expected, clip?.getItemAt(0)?.text?.toString())
                assertEquals("Copied npub", notice)
            }
            ui.onNodeWithContentDescription("Profile actions").performClick()
            ui.onNodeWithText("Share profile").performClick()
            ui.waitUntil(5_000) { chooser.get() != null }
            val send = requireNotNull(IntentCompat.getParcelableExtra(chooser.get(), Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals("https://njump.me/$expected", send.getStringExtra(Intent.EXTRA_TEXT))
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            ui.waitUntil(10_000) {
                automation.rootInActiveWindow?.packageName == "com.android.intentresolver"
            }
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            ui.waitUntil(5_000) { activity.hasWindowFocus() }
            ui.onNodeWithContentDescription("Profile actions").assertIsDisplayed()
            ui.onNodeWithContentDescription("Copy npub", substring = true).assertExists()
        } finally {
            monitor.removeIntentCallback(callback)
        }
    }
}
