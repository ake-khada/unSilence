package com.unsilence.app.ui.settings

import androidx.test.core.app.ApplicationProvider
import com.unsilence.app.UnsilenceApp
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.drafts.Draft
import com.unsilence.app.data.drafts.DraftBlock
import com.unsilence.app.data.drafts.DraftContext
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.compose.ComposeScreen
import com.unsilence.app.ui.feed.ArticleReaderScreen
import com.unsilence.app.ui.feed.FeedScreen
import com.unsilence.app.ui.notifications.NotificationsScreen
import com.unsilence.app.ui.onboarding.SessionContent
import com.unsilence.app.ui.profile.ProfileScreen
import com.unsilence.app.ui.profile.SettingsScreen
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.ui.thread.ThreadScreen
import com.unsilence.app.ui.thread.ThreadViewModel
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TextSizeSurfacesTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private enum class Surface(val sample: String) {
        Feed("The ferry is late this evening. Meet us at the landing."),
        Thread("The thread starts here beside the old ferry landing."),
        Notifications("mentioned you"),
        Profile("Following"),
        Article("Evening ferry timetable"),
        Settings("Size"),
        Composer("The ferry is late this evening. Meet us at the landing."),
    }

    @Test fun narrowScreensKeepTheirTextAndEditorAtEveryStop() {
        val activity = ui.activity
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val keys = activity.keyManager
        assertNull(keys.getPublicKeyHex())
        val owner = id()
        val parent = id()
        val draft = Draft("new", listOf(DraftBlock.Text(Surface.Feed.sample)), false, 1, DraftContext.New)
        val store = ui.runOnIdle {
            val thread = ViewModelProvider(activity)[ThreadViewModel::class.java]
            ThreadViewModel::class.java.getDeclaredField("memoryEventStore").let {
                it.isAccessible = true
                it.get(thread) as MemoryEventStore
            }
        }
        val previousOwner = store.ownPubkey
        val surface = mutableStateOf(Surface.Feed)
        val stop = mutableStateOf(AppTextSize.Default)
        val systemFont = mutableFloatStateOf(1f)
        val dark = mutableStateOf(true)
        try {
            keys.saveAmberLogin(owner)
            runBlocking { activity.relayPreferencesStore.ensureWotPrefsOwner(owner) }
            store.ownPubkey = owner
            val now = System.currentTimeMillis() / 1000
            fun event(eventId: String, kind: Int, body: String, author: String = owner, tags: List<List<String>> = emptyList()) =
                EventDto(id = eventId, pubkey = author, kind = kind, content = body, tags = tags,
                    createdAt = now, sig = "0".repeat(128)).toNostrEvent("")
            store.insert(event(parent, 1, Surface.Thread.sample))
            store.insert(event(id(), 1, "An evening mention", id(), listOf(listOf("p", owner))))
            val article = store.synthesizeFeedRow(event(id(), 30023, "A long walk to the old ferry terminal.",
                tags = listOf(listOf("d", "ferry"), listOf("title", Surface.Article.sample))))
            val articleModel = article.toEventModel()
            ui.runOnUiThread {
                activity.setContent {
                    val system = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(system.density, systemFont.floatValue)) {
                        UnsilenceTheme(stop.value, dark = dark.value) {
                            SessionContent(owner) {
                                Box(Modifier.width(320.dp)) {
                                    when (surface.value) {
                                        Surface.Feed -> FeedScreen(onArticleClick = {}, drafts = listOf(draft))
                                        Surface.Thread -> ThreadScreen(onArticleClick = { _, _ -> }, eventId = parent,
                                            entryId = parent, onDismiss = {})
                                        Surface.Notifications -> NotificationsScreen({}, {}, {}, {}, hiltViewModel())
                                        Surface.Profile -> ProfileScreen(onArticleClick = {}, onOpenSettings = {}, onEditProfile = {})
                                        Surface.Article -> ArticleReaderScreen(parent, article, articleModel,
                                            onDismiss = {}, onComment = {}, onReply = {})
                                        Surface.Settings -> SettingsScreen({}, {}, {}, {}, routes = ApplicationProvider.getApplicationContext<UnsilenceApp>().routes, theme = com.unsilence.app.domain.model.AppTheme.Dark)
                                        Surface.Composer -> ComposeScreen(onDismiss = {}, initialDraft = draft)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val cases = AppTextSize.entries.map { Triple(it, 1f, true) } +
                listOf(Triple(AppTextSize.Larger, 2f, true), Triple(AppTextSize.Default, 1f, false))
            for (page in Surface.entries) {
                ui.runOnIdle { surface.value = page }
                val matcher = if (page == Surface.Composer) hasSetTextAction() else hasText(page.sample)
                ui.waitUntil(10_000) { ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                val sample = ui.onAllNodes(matcher, useUnmergedTree = true).onFirst()
                var previousSize = 0f
                var darkTextLuminance = 0f
                for ((choice, androidFont, darkMode) in cases) {
                    ui.runOnIdle {
                        stop.value = choice
                        systemFont.floatValue = androidFont
                        dark.value = darkMode
                    }
                    sample.assertIsDisplayed()
                    if (page == Surface.Settings) {
                        ui.onNode(hasText("Size") and hasText("Text, icons and spacing") and hasText(choice.name))
                            .assertHasClickAction().assertIsDisplayed()
                        ui.onNode(hasText("Theme") and hasText("App colors") and hasText("Dark")).assertHasClickAction()
                        ui.onNode(hasText("Relays") and hasText("Where your notes are published & read")).assertHasClickAction()
                    }
                    val layouts = mutableListOf<TextLayoutResult>()
                    sample.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    val layout = layouts.single()
                    assertEquals("$page $choice text", page.sample, layout.layoutInput.text.text)
                    val font = layout.layoutInput.style.fontSize.value
                    if (darkMode && androidFont == 1f) assertTrue("$page $choice nominal sp $font", font > previousSize)
                    previousSize = font
                    if (choice == AppTextSize.Default && androidFont == 1f) {
                        val luminance = layout.layoutInput.style.color.luminance()
                        if (darkMode) darkTextLuminance = luminance
                        else assertTrue("$page content did not switch to darker ink", luminance < darkTextLuminance)
                    }
                    assertFalse("$page $choice lines clipped", layout.didOverflowHeight)
                    assertTrue("$page $choice width", layout.size.width > 0)
                    assertTrue("$page $choice clipped by parent",
                        sample.fetchSemanticsNode().boundsInRoot.height + 1 >= layout.size.height)
                    if (androidFont == 2f && page in listOf(Surface.Feed, Surface.Thread, Surface.Composer)) {
                        assertTrue("$page long text should wrap", layout.lineCount > 1)
                        assertFalse("$page lost its last line", layout.isLineEllipsized(layout.lineCount - 1))
                    }
                    assertTrue("$page $choice text clipped", layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 1f)
                }
            }
        } finally {
            ui.activityRule.scenario.close()
            runBlocking { activity.relayPreferencesStore.clearActiveWotFilter() }
            store.ownPubkey = previousOwner
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }

    private fun id() = UUID.randomUUID().toString().replace("-", "").repeat(2)
}
