package com.unsilence.app.data.storage

import com.unsilence.app.UnsilenceApp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.onboarding.OnboardingScreen
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class IdentitySaveUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun creationStaysOnOnboardingUntilTheEncryptedWriteSucceeds() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "create_ui_test_" + UUID.randomUUID()
        val keys = KeyManager(DeviceSecretRecordStore(context, name))
        val temp = File(context.noBackupFilesDir, "$name.v1.new")
        assertTrue(temp.mkdir())
        val blocker = File(temp, "test").apply { writeText("fixture") }
        val notice = AtomicReference<String>()
        val completed = AtomicBoolean(false)
        try {
            ui.setContent {
                UnsilenceTheme {
                    CompositionLocalProvider(LocalShowSnackbar provides { notice.set(it) }) {
                        OnboardingScreen(keys, (context.applicationContext as UnsilenceApp).routes) { completed.set(true) }
                    }
                }
            }
            val create = ui.onNodeWithText("Create new identity")
            create.performClick()
            ui.waitUntil(5_000) { notice.get() != null }
            create.assertIsDisplayed()
            assertFalse(completed.get())
            assertFalse(keys.hasKey())
            assertTrue(blocker.delete() && temp.delete())
            create.performClick()
            ui.waitUntil(5_000) { completed.get() }
            assertTrue(KeyManager(DeviceSecretRecordStore(context, name)).isGraphOnboardingPending())
        } finally {
            blocker.delete()
            temp.delete()
        }
    }
}
