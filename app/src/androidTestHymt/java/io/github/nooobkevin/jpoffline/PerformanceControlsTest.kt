package io.github.nooobkevin.jpoffline

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test

class PerformanceControlsTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun liveToggleDefaultsOffAcrossTabsAndPersistsAcrossLaunches() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("inference", Context.MODE_PRIVATE)
        val previous = preferences.all
        preferences.edit().remove(METRICS_PREF).remove(DETAILED_METRICS_PREF).commit()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithContentDescription("Performance metrics").assertIsOff()
                compose.onNodeWithText("Image").performClick()
                compose.onNodeWithContentDescription("Performance metrics").assertIsOff()
                compose.onNodeWithText("Benchmark").performClick()
                compose.onNodeWithContentDescription("Performance metrics").assertIsOff()
                compose.onNodeWithContentDescription("Detailed metrics").assertIsOff()
                compose.onNodeWithText("Run comparison").performScrollTo().performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Import the GGUF before running the comparison.")
                        .fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithContentDescription("Performance metrics").performScrollTo().performClick()
                compose.onNodeWithContentDescription("Detailed metrics").performScrollTo().performClick()
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithContentDescription("Performance metrics").assertIsOn()
                compose.onNodeWithContentDescription("Detailed metrics").assertIsOn()
            }
        } finally {
            val editor = preferences.edit().remove(METRICS_PREF).remove(DETAILED_METRICS_PREF)
            (previous[METRICS_PREF] as? Boolean)?.let { editor.putBoolean(METRICS_PREF, it) }
            (previous[DETAILED_METRICS_PREF] as? Boolean)?.let { editor.putBoolean(DETAILED_METRICS_PREF, it) }
            editor.commit()
        }
    }

    @Test fun offHidesCachedBodyAndCopyButton() {
        val metrics = RunMetrics(
            screen = Screen.Image, config = RunConfig(BackendPreference.CPU), backend = MeasuredBackend.CPU,
            fallback = null, observed = ObservedSettings.read(""), load = LoadMetrics(), wasResident = true,
            timings = InferenceTotals(), wallMs = 20.0, frames = TranslationFrameResult(5, 1, 0), memory = null,
            outcome = RunOutcome.OK,
        )
        val state = mutableStateOf(TranslatorState(lastMetrics = metrics))
        val block = metrics.copyText(detailed = false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    Column {
                        MetricsPanel(state.value.visibleMetrics, state.value.metricsOptions.detailed)
                    }
                }
            }
            compose.onNodeWithText("Copy metrics").assertDoesNotExist()
            compose.onNodeWithText(block).assertDoesNotExist()
            compose.runOnIdle { state.value = state.value.copy(metricsOptions = MetricsOptions(enabled = true)) }
            compose.onNodeWithText("Copy metrics").assertIsDisplayed()
            compose.onNodeWithText(block).assertIsDisplayed()
            compose.runOnIdle { state.value = state.value.copy(metricsOptions = MetricsOptions()) }
            compose.onNodeWithText("Copy metrics").assertDoesNotExist()
            compose.onNodeWithText(block).assertDoesNotExist()
        }
    }
}
