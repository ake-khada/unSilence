package com.unsilence.app.ui.search

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.ui.common.ProvideMinuteClock
import com.unsilence.app.ui.theme.UnsilenceTheme
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class NoteWordSearchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun allAndNotesKeepTheWholeWordAndExcludeTheLongerWord() {
        val activity = ui.activity
        val keys = activity.keyManager
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev") && keys.getPublicKeyHex() == null)
        val owner = UUID.randomUUID().toString().replace("-", "").repeat(2)
        keys.saveAmberLogin(owner)
        try {
            runBlocking { activity.relayPreferencesStore.ensureWotPrefsOwner(owner) }
            val vm = ui.runOnIdle { ViewModelProvider(activity)[SearchViewModel::class.java] }
            val store = SearchViewModel::class.java.getDeclaredField("memoryEventStore").apply { isAccessible = true }.get(vm) as MemoryEventStore
            val previousOwner = store.ownPubkey
            try {
                store.ownPubkey = owner
                fun note(letter: String, body: String, time: Long) = EventDto(letter.repeat(64), owner, 1, body,
                    time, emptyList(), "0".repeat(128)).toNostrEvent("")
                val yes = note("a", "Calle wrote this.", 100)
                val no = note("b", "I called yesterday.", 101)
                store.insertBatch(listOf(yes, no))
                ui.runOnUiThread { activity.setContent { UnsilenceTheme {
                    ProvideMinuteClock { SearchScreen(onArticleClick = {}, controlsVisible = true, onShowControls = {},
                        initialQuery = "Calle", viewModel = vm) }
                } } }
                ui.waitUntil(10_000) { vm.uiState.value.noteResults.any { it.id == yes.id } }
                assertFalse(vm.uiState.value.noteResults.any { it.id == no.id })
                ui.onNodeWithText(yes.content).assertIsDisplayed()
                ui.onNodeWithText(no.content).assertDoesNotExist()
                ui.onNodeWithText("Notes", ignoreCase = true).performClick()
                ui.onNodeWithText(yes.content).assertIsDisplayed()
                ui.onNodeWithText(no.content).assertDoesNotExist()
            } finally {
                ui.activityRule.scenario.close()
                store.ownPubkey = previousOwner
            }
        } finally {
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }
}
