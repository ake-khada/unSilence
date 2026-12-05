package com.unsilence.app.ui.settings

import android.content.res.Configuration
import android.util.TypedValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.data.network.Nip05VerificationController
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.TypeScale
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AppearanceSettingsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun everyStopUsesAndroidsFontCurveAndRoundTrips() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (systemScale in listOf(1f, 1.3f, 1.5f, 2f)) {
            val configuration = Configuration(context.resources.configuration).apply { fontScale = systemScale }
            val systemContext = context.createConfigurationContext(configuration)
            val platform = Density(systemContext)
            for (choice in AppTextSize.entries) {
                val type = TypeScale(choice)
                for (nominal in listOf(8, 12, 14, 22, 32, 48)) {
                    val expected = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, nominal * choice.factor,
                        systemContext.resources.displayMetrics)
                    with(platform) {
                        assertEquals("$systemScale $choice ${nominal}sp", expected, type.scaledSp(nominal.toFloat()).toPx(), 0.1f)
                        assertEquals(nominal * choice.factor, type.scaledSp(nominal.toFloat()).toDp().toSp().value, 0.02f)
                    }
                }
            }
        }
    }

    @Test fun actualParagraphUsesTheScaledSystemSizeOnce() {
        val choice = mutableStateOf(AppTextSize.Default)
        val system = mutableStateOf(1f)
        val text = "Harbour"
        val widths = IntArray(2)
        ui.setContent {
            val parent = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(parent.density, system.value)) {
                Column {
                    Text(text, style = androidx.compose.ui.text.TextStyle.Default, fontSize = (18f * choice.value.factor).sp, onTextLayout = { widths[0] = it.size.width })
                    UnsilenceTheme(textSize = choice.value) {
                        Text(text, style = androidx.compose.ui.text.TextStyle.Default, fontSize = AppType.heading, onTextLayout = { widths[1] = it.size.width })
                    }
                }
            }
        }
        for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
            for (stop in AppTextSize.entries) {
                ui.runOnIdle { choice.value = stop; system.value = scale }
                ui.runOnIdle {
                    assertTrue(widths[0] > 0)
                    assertEquals("$scale $stop", widths[0].toDouble(), widths[1].toDouble(), 1.0)
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun secondaryWindowsUseTheSameTextSize() {
        val window = mutableStateOf(0)
        val sizes = FloatArray(2)
        @Composable fun Sample(index: Int) {
            sizes[index] = with(LocalDensity.current) { AppType.subheading.toPx() }
            Text("Window sample")
        }
        ui.setContent {
            UnsilenceTheme(textSize = AppTextSize.Larger) {
                Sample(0)
                when (window.value) {
                    1 -> Dialog(onDismissRequest = {}) { Sample(1) }
                    2 -> Popup { Sample(1) }
                    3 -> ModalBottomSheet(onDismissRequest = {}) { Sample(1) }
                }
            }
        }
        for (index in 1..3) {
            ui.runOnIdle { sizes[1] = 0f; window.value = index }
            ui.runOnIdle { assertEquals("Window $index", sizes[0], sizes[1], 0.01f) }
        }
    }

    @Test fun theSliderLabelsEachStopAndThePreviewStaysReadOnly() {
        val choice = mutableStateOf(AppTextSize.Default)
        val accountVerifier = object : Nip05VerificationController {
            override fun verificationFlow(pubkey: String, nip05: String) = error("Preview consulted account verification")
            override fun requestIfEligible(pubkey: String, nip05: String) = error("Preview requested network verification")
            override fun markProfileOpened(pubkey: String) = error("Preview opened a profile")
        }
        ui.setContent {
            val parent = LocalDensity.current
            CompositionLocalProvider(
                LocalNip05VerificationController provides accountVerifier,
                LocalDensity provides Density(parent.density, 2f),
            ) {
                UnsilenceTheme(textSize = choice.value) {
                    Box(Modifier.width(320.dp)) { AppearanceSettingsScreen(choice.value) { choice.value = it } }
                }
            }
        }
        val slider = ui.onNodeWithContentDescription("Interface size")
        slider.assertHeightIsAtLeast(48.dp)
        for (stop in AppTextSize.entries) {
            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(stop.ordinal.toFloat()) }
            slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, stop.name))
            ui.onNodeWithText(stop.name).assertIsDisplayed()
            val preview = ui.onNodeWithContentDescription("The last ferry leaves", substring = true)
            preview.assertHasNoClickAction()
            ui.onAllNodes(hasAnyAncestor(hasContentDescription("The last ferry leaves", substring = true)) and hasClickAction())
                .assertCountEquals(0)
        }
        slider.performTouchInput { swipeLeft(startX = width * .91f, endX = width * .09f) }
        ui.runOnIdle { assertEquals(AppTextSize.Smaller, choice.value) }
        slider.performTouchInput { swipeRight(startX = width * .09f, endX = width * .91f) }
        ui.runOnIdle { assertEquals(AppTextSize.Larger, choice.value) }
    }
    @Test fun draggingAcrossAllThreeStopsDoesNotWaitForDiskOrReplayOlderSelections() {
        val firstSave = kotlinx.coroutines.CompletableDeferred<Unit>()
        var stored = AppTextSize.Smaller
        val writes = mutableListOf<AppTextSize>()
        val changes = mutableListOf<AppTextSize>()
        lateinit var preference: DevicePreference<AppTextSize>
        ui.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            preference = androidx.compose.runtime.remember {
                DevicePreference(stored, scope) { requested ->
                    writes += requested
                    firstSave.await()
                    stored = requested
                }
            }
            UnsilenceTheme(preference.selected) {
                AppearanceSettingsScreen(preference.selected) {
                    if (it != preference.selected) changes += it
                    preference.select(it) { error("Unexpected preference write failure") }
                }
            }
        }
        val slider = ui.onNodeWithContentDescription("Interface size")
        slider.performTouchInput { swipeRight(startX = width * .09f, endX = width * .91f, durationMillis = 480) }
        ui.runOnIdle {
            assertEquals(AppTextSize.entries.drop(1), changes)
            assertEquals(AppTextSize.Larger, preference.selected)
            assertEquals(AppTextSize.Smaller, stored)
            assertEquals(1, writes.size)
            firstSave.complete(Unit)
        }
        ui.waitUntil(5_000) { stored == AppTextSize.Larger }
        ui.runOnIdle {
            assertEquals(AppTextSize.Larger, preference.selected)
            assertTrue(writes.size <= changes.size)
            assertEquals(AppTextSize.Larger, writes.last())
        }
    }

}
