package com.unsilence.app.ui.settings

import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unsilence.app.MainActivity
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaServerSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun mediaDataOffersAutomaticMediaControls() {
        compose.runOnUiThread {
            compose.activity.setContent { UnsilenceTheme { MediaDataSettingsScreen(onDismiss = {}) } }
        }
        compose.onNodeWithText("LOAD IMAGES AUTOMATICALLY").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Use avatar fallback servers").assertDoesNotExist()
    }

    @Test fun mediaUploadOffersServerAndImageSettings() {
        compose.runOnUiThread {
            compose.activity.setContent { UnsilenceTheme { MediaUploadSettingsScreen(onDismiss = {}) } }
        }
        compose.onNodeWithText("Servers", ignoreCase = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Image upload", ignoreCase = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Avatar fallback servers", substring = true, ignoreCase = true).assertDoesNotExist()
    }
}
