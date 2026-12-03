package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceSettingsTest {
    private class FakePreferences(private val values: MutableMap<String, Any>) : BackendPreferences {
        override fun read(key: String) = values[key] as String?
        override fun update(key: String, value: String, removeKey: String) {
            values.remove(removeKey)
            values[key] = value
        }
    }

    @Test fun freshInstallUsesConfiguredDefault() {
        val values = mutableMapOf<String, Any>()
        assertEquals(DEFAULT_BACKEND, migrateBackendPreference(FakePreferences(values)))
        assertEquals(DEFAULT_BACKEND.name, values[BACKEND_PREF_V2])
    }

    @Test fun upgradeDiscardsLegacyGpuPreference() {
        val values = mutableMapOf<String, Any>(LEGACY_BACKEND_PREF to true)
        assertEquals(DEFAULT_BACKEND, migrateBackendPreference(FakePreferences(values)))
        assertFalse(values.containsKey(LEGACY_BACKEND_PREF))
    }

    @Test fun explicitBackendChoicesSurviveRestart() {
        val values = mutableMapOf<String, Any>()
        val preferences = FakePreferences(values)
        migrateBackendPreference(preferences)
        for (choice in listOf(BackendPreference.GPU, BackendPreference.CPU)) {
            saveBackendPreference(preferences, choice)
            assertEquals(choice, migrateBackendPreference(FakePreferences(values.toMutableMap())))
        }
    }

    @Test fun bothTabsUseSimplifiedChineseUnlessAValidPreferenceWasSaved() {
        val settings = TranslatorState()
        assertEquals(Language.SimplifiedChinese, settings.textTarget)
        assertEquals(Language.SimplifiedChinese, settings.imageTarget)
        assertEquals(Language.SimplifiedChinese, preferredLanguage("invalid"))
        assertEquals(Language.English, preferredLanguage(Language.English.name))
    }

    @Test fun idleTrimReleasesImmediately() {
        val trim = InferenceTrim()
        assertTrue(trim.request())
        trim.begin()
        assertFalse(trim.end())
    }

    @Test fun activeTrimCoalescesAndReleasesOnlyAfterTheOperation() {
        val trim = InferenceTrim()
        trim.begin()
        assertFalse(trim.request())
        assertFalse(trim.request())
        assertTrue(trim.end())
        trim.begin()
        assertFalse(trim.end())
    }
}
