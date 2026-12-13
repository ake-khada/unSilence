package com.unsilence.app.ui.navigation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DeepLinkNavigationTest {
    @get:Rule val ui = createComposeRule()
    private val router = DeepLinkRouter()
    private val address = DeepLinkTarget.Address(30023, "a".repeat(64), "article", listOf("wss://relay.example"))
    private val lookup = CompletableDeferred<String?>()
    private val notices = mutableListOf<String>()
    private lateinit var navigator: AppNavigator

    private fun beginLookup() {
        var started = false
        ui.setContent {
            navigator = rememberAppNavigator("test")
            DeepLinkNavigation(navigator, router, {}, {
                started = true
                lookup.await()
            }, notices::add)
        }
        ui.runOnIdle { router.submit(address) }
        ui.runOnIdle { assertTrue(started) }
    }

    @Test fun delayedArticleKeepsItsHintsAndOpensOnce() {
        beginLookup()
        val id = "b".repeat(64)
        ui.runOnIdle { lookup.complete(id) }
        ui.runOnIdle {
            assertEquals(2, navigator.backStack.size)
            assertEquals(AppDestination.Thread(id, address.relayHints, openArticleOnLoad = true),
                (navigator.backStack.last() as AppEntry).destination)
            assertTrue(notices.isEmpty())
            assertNull(router.pendingTarget.value)
        }
    }

    @Test fun delayedFailureShowsOneNoticeWithoutChangingTheStack() {
        beginLookup()
        ui.runOnIdle { lookup.complete(null) }
        ui.runOnIdle {
            assertEquals(listOf("Couldn't open link"), notices)
            assertEquals(1, navigator.backStack.size)
            assertNull(router.pendingTarget.value)
        }
    }

    @Test fun logoutDropsAnUnresolvedAddressAndIgnoresItsLateResult() {
        beginLookup()
        ui.runOnIdle { router.clear() }
        ui.runOnIdle { lookup.complete("d".repeat(64)) }
        ui.runOnIdle {
            assertNull(router.pendingTarget.value)
            assertFalse(router.pendingFailure.value)
            assertEquals(1, navigator.backStack.size)
            assertTrue(notices.isEmpty())
        }
    }

    @Test fun newerProfileSupersedesAnUnresolvedArticle() {
        beginLookup()
        val author = "c".repeat(64)
        ui.runOnIdle { router.submit(DeepLinkTarget.Profile(author)) }
        ui.runOnIdle { lookup.complete("d".repeat(64)) }
        ui.runOnIdle {
            assertEquals(2, navigator.backStack.size)
            assertEquals(AppDestination.Profile(author), (navigator.backStack.last() as AppEntry).destination)
            assertTrue(notices.isEmpty())
            assertNull(router.pendingTarget.value)
        }
    }
}
