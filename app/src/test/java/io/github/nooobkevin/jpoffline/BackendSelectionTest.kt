package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BackendSelectionTest {
    @Test fun cpuNeverProbesVulkan() {
        var cpuLoads = 0
        val actual = BackendSelection().load(
            "model", BackendPreference.CPU, false, { false }, { cpuLoads++ }, { error("Unexpected Vulkan probe") },
        )
        assertEquals(1, cpuLoads)
        assertEquals("CPU / KleidiAI (armv8.6-A, i8mm/dotprod)", actual.format(arm64 = true))
        assertEquals("CPU (x86_64)", actual.format(arm64 = false))
    }

    @Test fun failedGpuUsesCpuAndReportsWhy() {
        val order = mutableListOf<String>()
        val actual = BackendSelection().load(
            "model", BackendPreference.GPU, false, { false },
            loadCpu = { order += "CPU" },
            loadVulkan = { order += "Vulkan"; error("No usable Vulkan GPU found") },
        )
        assertEquals(listOf("Vulkan", "CPU"), order)
        assertEquals("CPU (x86_64) (Vulkan unavailable: No usable Vulkan GPU found)", actual.format(arm64 = false))
    }

    @Test fun backendSwitchAndForcedReloadApplyPreference() {
        val selection = BackendSelection()
        var gpuLoads = 0
        fun load(preference: BackendPreference, reload: Boolean = false) = selection.load(
            "model", preference, reload, { false }, { },
            loadVulkan = { gpuLoads++; "Mali-G925-Immortalis" },
        )
        assertEquals(BackendStatus.Cpu(), load(BackendPreference.CPU))
        assertEquals("GPU / Vulkan (Mali-G925-Immortalis)", load(BackendPreference.GPU).format(arm64 = true))
        load(BackendPreference.GPU)
        assertEquals(1, gpuLoads)
        load(BackendPreference.GPU, reload = true)
        assertEquals(2, gpuLoads)
        assertEquals(BackendStatus.Cpu(), load(BackendPreference.CPU))
    }

    @Test fun cancelledGpuLoadDoesNotRetryCpu() {
        val selection = BackendSelection()
        assertThrows(IllegalStateException::class.java) {
            selection.load(
                "model", BackendPreference.GPU, false, { true },
                loadCpu = { throw AssertionError("Unexpected CPU retry") },
                loadVulkan = { error("Cancelled.") },
            )
        }
        assertNull(selection.actual)
    }
}
