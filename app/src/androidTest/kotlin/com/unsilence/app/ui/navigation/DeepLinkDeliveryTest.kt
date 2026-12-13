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

    private fun send(text: String): Intent = Intent(Intent.ACTION_SEND)
        .setClass(instrumentation.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)

    @Test fun signedOutShareWaitsOnceThenHistoryCannotBringItBack() =
        signedOut(send("A short post")) { scenario, router ->
            val received = router.pendingTarget.value as SharedItem
            assertEquals("A short post", received.text)
            scenario.onActivity {
                assertFalse(it.intent.hasExtra(Intent.EXTRA_TEXT))
                assertNull(it.intent.clipData)
                assertNull(it.intent.data)
            }
            scenario.recreate()
            assertTrue(router.consume(received))
            scenario.onActivity {
                assertFalse(it.intent.hasExtra(Intent.EXTRA_TEXT))
                instrumentation.callActivityOnNewIntent(it, send("again").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
                assertFalse(it.intent.hasExtra(Intent.EXTRA_TEXT))
                assertNull(it.intent.clipData)
            }
            assertNull(router.pendingTarget.value)
        }

    @Test fun rejectsStreamsMultipleItemsAndConflictingClipboardData() =
        signedOut(view("nostr:$first")) { scenario, router ->
            val valid = send("plain").apply { clipData = android.content.ClipData.newPlainText(null, "plain") }
            assertEquals("plain", readSharedItem(valid).text)
            val conflicting = send("one").apply { clipData = android.content.ClipData.newPlainText(null, "two") }
            val multiple = send("one").apply {
                clipData = android.content.ClipData.newPlainText(null, "one").apply {
                    addItem(android.content.ClipData.Item("two"))
                }
            }
            for (bad in listOf(
                conflicting, multiple, send("text").setAction(Intent.ACTION_SEND_MULTIPLE),
                send("plain").setType("image/jpeg"), send("nsec1secret"),
                send("stream").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://fixture/a")),
            )) {
                scenario.onActivity { instrumentation.callActivityOnNewIntent(it, bad) }
                val rejected = router.pendingTarget.value as SharedItem
                assertNull(rejected.text)
                assertNull(rejected.link)
                assertTrue(router.consume(rejected))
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
