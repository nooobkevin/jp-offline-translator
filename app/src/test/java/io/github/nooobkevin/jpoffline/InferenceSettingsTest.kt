package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceSettingsTest {
    @Test fun cpuIsDefaultAndGpuRequiresOptIn() {
        assertEquals(BackendPreference.CPU, preferredBackend())
        assertEquals(BackendPreference.CPU, preferredBackend(false))
        assertEquals(BackendPreference.GPU, preferredBackend(true))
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
