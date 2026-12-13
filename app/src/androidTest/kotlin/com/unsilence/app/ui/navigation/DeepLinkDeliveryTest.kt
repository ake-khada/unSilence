package com.unsilence.app.ui.navigation

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.MainActivity
import org.junit.Assert.*
import org.junit.Test

class DeepLinkDeliveryTest {
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun view(link: String) = Intent(Intent.ACTION_VIEW, Uri.parse(link))
        .setClass(instrumentation.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun signedOut(intent: Intent, test: (ActivityScenario<MainActivity>, DeepLinkRouter) -> Unit) {
        check(Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(instrumentation.targetContext.packageName.endsWith(".dev"))
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            lateinit var router: DeepLinkRouter
            scenario.onActivity {
                check(it.keyManager.getPublicKeyHex() == null)
                router = it.deepLinkRouter
            }
            try {
                test(scenario, router)
            } finally {
                router.pendingTarget.value?.let(router::consume)
                router.consumeFailure()
            }
        }
    }

    @Test fun signedOutLinkSurvivesRecreationUntilConsumedAndCanBeOpenedAgain() =
        signedOut(view("nostr:$first")) { scenario, router ->
            val link = DeepLinkTarget.Profile(first)
            assertEquals(link, router.pendingTarget.value)
            scenario.recreate()
            assertTrue(router.consume(link))
            scenario.recreate()
            assertNull(router.pendingTarget.value)
            scenario.onActivity { instrumentation.callActivityOnNewIntent(it, view("nostr:$first")) }
            assertTrue(router.consume(link))
        }

    @Test fun secondDeliveryWinsAndMalformedIntentCannotReviveIt() =
        signedOut(view("nostr:invalid")) { scenario, router ->
            assertTrue(router.consumeFailure())
            // ActivityScenario tracks the original intent. Deliver replacements to the same Activity.
            scenario.onActivity {
                instrumentation.callActivityOnNewIntent(it, view("nostr:$first"))
                instrumentation.callActivityOnNewIntent(it, view("NOSTR:$second"))
            }
            assertEquals(DeepLinkTarget.Profile(second), router.pendingTarget.value)
            scenario.onActivity { instrumentation.callActivityOnNewIntent(it, view("nostr:invalid")) }
            assertNull(router.pendingTarget.value)
            assertTrue(router.consumeFailure())
            scenario.recreate()
            assertFalse(router.consumeFailure())
            assertNull(router.pendingTarget.value)
        }

    @Test fun recentsDoesNotResubmitTheOriginalView() =
        signedOut(view("nostr:$first").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)) { _, router ->
            assertNull(router.pendingTarget.value)
            assertFalse(router.pendingFailure.value)
        }
}
