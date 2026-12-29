package io.github.nooobkevin.jpoffline

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class BackendSwitcherTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun bothChipsAreDisabledWhileBusyOrSwitching() {
        val state = mutableStateOf(TranslatorState(busy = true))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { BackendPicker(state.value) { fail("Unexpected backend switch") } }
            }
            fun assertDisabled() {
                compose.onNodeWithText("CPU").assertIsNotEnabled()
                compose.onNodeWithText("GPU (experimental)").assertIsNotEnabled()
            }
            assertDisabled()
            compose.runOnIdle { state.value = state.value.copy(busy = false, backendSwitching = true) }
            assertDisabled()
            compose.runOnIdle { state.value = state.value.copy(backendSwitching = false) }
            compose.onNodeWithText("CPU").assertIsEnabled()
            compose.onNodeWithText("GPU (experimental)").assertIsEnabled()
        }
    }

    @Test fun legacyUpgradeAndBothTabsCanSwitchTheBackend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("inference", Context.MODE_PRIVATE)
        val previous = preferences.all
        preferences.edit().remove(BACKEND_PREF_V2).putBoolean(LEGACY_BACKEND_PREF, true).commit()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val alternate = if (DEFAULT_BACKEND == BackendPreference.CPU) BackendPreference.GPU else BackendPreference.CPU
                fun label(choice: BackendPreference) = if (choice == BackendPreference.CPU) "CPU" else "GPU (experimental)"
                fun assertIdleBackend(choice: BackendPreference) {
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(hasText(label(choice)) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText(label(choice)).assertIsSelected().assertIsDisplayed()
                    compose.onNodeWithText("Backend: ${choice.name} selected (no model loaded)").assertIsDisplayed()
                }
                assertIdleBackend(DEFAULT_BACKEND)
                assertFalse(preferences.contains(LEGACY_BACKEND_PREF))
                compose.onNodeWithText(label(alternate)).assertIsDisplayed().performClick()
                assertIdleBackend(alternate)
                assertEquals(alternate.name, preferences.getString(BACKEND_PREF_V2, null))

                compose.onNodeWithText("Image").performClick()
                compose.onNodeWithText(label(alternate)).assertIsDisplayed().assertIsSelected()
                compose.onNodeWithText(label(DEFAULT_BACKEND)).assertIsDisplayed().performClick()
                assertIdleBackend(DEFAULT_BACKEND)
                assertEquals(DEFAULT_BACKEND.name, preferences.getString(BACKEND_PREF_V2, null))
            }
        } finally {
            val editor = preferences.edit().remove(BACKEND_PREF_V2).remove(LEGACY_BACKEND_PREF)
            (previous[BACKEND_PREF_V2] as? String)?.let { editor.putString(BACKEND_PREF_V2, it) }
            (previous[LEGACY_BACKEND_PREF] as? Boolean)?.let { editor.putBoolean(LEGACY_BACKEND_PREF, it) }
            editor.commit()
        }
    }
}
