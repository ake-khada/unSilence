package com.unsilence.app.ui.settings

import android.content.res.Configuration
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.MainActivity
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.ui.onboarding.RootViewModel
import com.unsilence.app.ui.theme.DarkPalette
import com.unsilence.app.ui.theme.LightPalette
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThemeSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun pickerOpensFromSettingsAndSystemChangesInPlace() {
        val activity = ui.activity
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        check(keys.getPublicKeyHex() == null)
        val root = ui.runOnIdle { ViewModelProvider(activity)[RootViewModel::class.java] }
        ui.waitUntil(10_000) { !root.opening }
        val original = root.theme
        val owner = "7".repeat(64)
        val initialSystem = shell("cmd uimode night").substringAfter("Night mode: ").trim()
        check(initialSystem in setOf("auto", "yes", "no", "custom_schedule", "custom_bedtime"))
        try {
            keys.saveAmberLogin(owner)
            ui.runOnIdle { root.onOnboardingComplete() }
            val profile = hasContentDescription("Profile")
            ui.waitUntil(15_000) { ui.onAllNodes(profile).fetchSemanticsNodes().isNotEmpty() }
            ui.onAllNodes(profile).onFirst().performClick()
            ui.onNodeWithContentDescription("Settings").performClick()
            ui.onNode(hasText("Theme") and hasText("App colors")).assertHasClickAction().performClick()
            for (choice in listOf(AppTheme.Light, AppTheme.Dark, AppTheme.System)) {
                ui.onNodeWithText(choice.name).performClick().assertIsSelected()
                ui.waitUntil(5_000) { runBlocking { activity.relayPreferencesStore.readTheme() } == choice }
                if (choice != AppTheme.System) checkPalette(choice == AppTheme.Dark)
            }
            for (night in listOf("yes", "no")) {
                shell("cmd uimode night $night")
                val dark = night == "yes"
                ui.waitUntil(5_000) {
                    val systemDark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                        Configuration.UI_MODE_NIGHT_YES
                    systemDark == dark && barsMatch(dark)
                }
                assertSame(activity, ui.activity)
                ui.onNodeWithText("System").assertIsSelected()
                checkPalette(dark)
            }
            ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            ui.onNode(hasText("Theme") and hasText("System")).assertHasClickAction().assertIsDisplayed()
        } finally {
            shell("cmd uimode night $initialSystem")
            ui.runOnIdle { root.setTheme(original) { error("Could not restore theme") } }
            ui.waitUntil(5_000) { runBlocking { activity.relayPreferencesStore.readTheme() } == original }
            ui.activityRule.scenario.close()
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }

    private fun checkPalette(dark: Boolean) {
        ui.waitUntil(5_000) { barsMatch(dark) }
        val pixels = ui.onRoot().captureToImage().toPixelMap()
        val background = if (dark) DarkPalette.background else LightPalette.background
        assertEquals(background.toArgb(), pixels[pixels.width / 2, pixels.height * 3 / 4].toArgb())
    }

    private fun barsMatch(dark: Boolean) = ui.runOnUiThread {
        val window = ui.activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightNavigationBars == !dark && bars.isAppearanceLightStatusBars == !dark
    }

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
    }
}
