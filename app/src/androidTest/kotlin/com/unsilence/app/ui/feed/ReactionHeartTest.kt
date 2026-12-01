package com.unsilence.app.ui.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReactionHeartTest {
    private var animationScale = 1f
    @get:Rule val ui = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = animationScale
    })

    // Sample the centre and the brightest red in the glyph, independent of pixel density.
    private fun sample(tag: String): Pair<Float, Float> {
        val pixels = ui.onNodeWithTag(tag).captureToImage().toPixelMap()
        fun redness(color: Color) = color.red - color.green
        val peak = (0 until pixels.width).maxOf { x ->
            (0 until pixels.height).maxOf { y -> redness(pixels[x, y]) }
        }
        return pixels[pixels.width / 2, pixels.height / 2].red to peak
    }

    @Test fun disabledMotionShowsAStaticBrightPendingOutline() {
        animationScale = 0f
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                UnsilenceTheme {
                    Box(Modifier.background(Color.Black).testTag("target")) {
                        EventReactButton(0, false, true, {}, {}, onSelectEmoji = {})
                    }
                }
            }
            ui.mainClock.advanceTimeBy(32)
            val initial = sample("target")
            assertEquals(0f, initial.first, .05f)
            assertTrue("The static outline should stay bright red", initial.second > .55f)
            ui.mainClock.advanceTimeBy(500)
            assertEquals(initial, sample("target"))
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun pendingOutlinePulsesAndTheCentreShowsTheConfirmedReaction() {
        val pending = mutableStateOf(false)
        val reacted = mutableStateOf(false)
        ui.setContent {
            UnsilenceTheme {
                Row(Modifier.background(Color.Black)) {
                    Box(Modifier.testTag("target")) {
                        EventReactButton(0, reacted.value, pending.value, {}, {}, onSelectEmoji = {})
                    }
                    Box(Modifier.testTag("duplicate")) {
                        EventReactButton(0, reacted.value, pending.value, {}, {}, onSelectEmoji = {})
                    }
                    Box(Modifier.testTag("other")) {
                        EventReactButton(0, false, false, {}, {}, onSelectEmoji = {})
                    }
                }
            }
        }
        val idle = sample("target")
        assertEquals("The resting grey heart should be hollow", 0f, idle.first, .05f)
        val unrelated = sample("other")
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnIdle { pending.value = true }
            ui.mainClock.advanceTimeBy(32)
            val buttons = ui.onAllNodesWithContentDescription("Reaction update pending")
            buttons[0].assertIsNotEnabled()
            buttons[1].assertIsNotEnabled()
            val (centre, bright) = sample("target")
            assertEquals(0f, centre, .05f)
            assertTrue("A pending add should have a bright red outline", bright > .55f)
            ui.mainClock.advanceTimeBy(500)
            val dim = sample("target").second
            assertEquals("Both copies should pulse", dim, sample("duplicate").second, .03f)
            assertTrue("The outline should pulse gently", dim in .40f..(bright - .08f))
            assertEquals(unrelated, sample("other"))
            ui.runOnIdle { pending.value = false }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("Failed add should restore the resting heart", idle, sample("target"))
            ui.runOnIdle { reacted.value = true }
            ui.mainClock.advanceTimeByFrame()
            val confirmed = sample("target")
            assertTrue("An accepted reaction should fill the heart", confirmed.first > .55f)
            ui.runOnIdle { pending.value = true }
            ui.mainClock.advanceTimeBy(500)
            assertTrue("Pending removal should keep its red centre", sample("target").first > .55f)
            ui.runOnIdle { pending.value = false }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("Failed removal should restore the confirmed heart", confirmed, sample("target"))
            ui.runOnIdle { reacted.value = false }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("Accepted removal should restore the resting heart", idle, sample("target"))
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
