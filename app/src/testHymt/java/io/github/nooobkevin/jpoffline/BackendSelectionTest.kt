package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BackendSelectionTest {
    @Test fun changingCpuExtraBuffersTriggersReload() {
        val selection = BackendSelection()
        var loads = 0
        fun load(extraBuffers: Boolean) = selection.load("model", BackendPreference.CPU, false, { false },
            { loads++ }, { error("Unexpected Vulkan probe") }, extraBuffers = extraBuffers)
        load(true)
        load(true)
        val plain = load(false)
        assertEquals(2, loads)
        assertEquals(BackendStatus.Cpu(extraBuffers = false), plain)
        assertEquals("CPU (plain weight buffers)", plain.format(arm64 = true))
    }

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

    @Test fun firstGpuDecodeFallsBackOnceAndDiscardsPartialGpuOutput() {
        val selection = BackendSelection()
        val events = mutableListOf<String>()
        val reason = BackendStatus.Cpu("Decode failed")
        val sink = mutableListOf<String>()
        var decodes = 0
        val emitted = selection.run {
            load("model", BackendPreference.GPU, false, { false }, { error("Unexpected CPU load") }, { "Vulkan" })
            translate(
                isCancelled = { false },
                unload = { events += "unload" },
                loadCpu = { events += "CPU: $it" },
                onCpuFallback = { status ->
                    assertEquals(reason, status)
                    assertEquals(reason, actual)
                    events += "status"
                },
                sink = { sink += it.decodeToString() },
            ) { emit ->
                if (++decodes == 1) {
                    emit("discard".encodeToByteArray())
                    error("Decode failed")
                }
                events += "retry"
                emit("CPU output".encodeToByteArray())
                "result"
            }
        }
        assertEquals("result", emitted)
        assertEquals(2, decodes)
        assertEquals(listOf("unload", "CPU: model", "status", "retry"), events)
        assertEquals(listOf("CPU output"), sink)
        assertEquals(reason, selection.load("model", BackendPreference.GPU, false, { false },
            { error("Fallback not cached") }, { error("Fallback not cached") }))
        assertEquals(BackendStatus.Vulkan("Vulkan"), selection.load("model", BackendPreference.GPU, true, { false },
            { error("Unexpected CPU load") }, { "Vulkan" }))
    }

    @Test fun cancelledFirstGpuDecodeDoesNotFallBackOrPublishPartialOutput() {
        val selection = BackendSelection()
        var cancelled = false
        selection.load("model", BackendPreference.GPU, false, { false }, { error("Unexpected CPU load") }, { "Vulkan" })
        assertThrows(IllegalStateException::class.java) {
            selection.translate({ cancelled }, ::unexpected, { unexpected() }, { unexpected() }, { unexpected() }) { emit ->
                emit("discard".encodeToByteArray())
                cancelled = true
                error("Cancelled.")
            }
        }
        assertEquals(BackendStatus.Vulkan("Vulkan"), selection.actual)
    }

    @Test fun aLaterGpuDecodeFailureIsNotRetried() {
        val selection = BackendSelection()
        val sink = mutableListOf<String>()
        selection.load("model", BackendPreference.GPU, false, { false }, { error("Unexpected CPU load") }, { "Vulkan" })
        selection.translate({ false }, ::unexpected, { unexpected() }, { unexpected() }, { sink += it.decodeToString() }) {
            it("GPU output".encodeToByteArray())
        }
        assertEquals(listOf("GPU output"), sink)
        assertThrows(IllegalStateException::class.java) {
            selection.translate({ false }, ::unexpected, { unexpected() }, { unexpected() }, { unexpected() }) {
                error("Later decode failed")
            }
        }
        assertEquals(BackendStatus.Vulkan("Vulkan"), selection.actual)
    }

    @Test fun firstGpuDecodeStreamsLiveAfterInitialChunk() {
        val selection = BackendSelection()
        val sink = mutableListOf<String>()
        var sawLiveEmit = false
        selection.load("model", BackendPreference.GPU, false, { false }, { error("Unexpected CPU load") }, { "Vulkan" })
        selection.translate({ false }, ::unexpected, { unexpected() }, { unexpected() }, { sink += it.decodeToString() }) { emit ->
            emit("first".encodeToByteArray())
            assertEquals(emptyList<String>(), sink)
            emit("second".encodeToByteArray())
            sawLiveEmit = sink == listOf("first", "second")
            emit("third".encodeToByteArray())
        }
        assertEquals(true, sawLiveEmit)
        assertEquals(listOf("first", "second", "third"), sink)
    }

    @Test fun unavailableBackendPickerDoesNotRunAnySwitchSideEffects() {
        var switches = 0
        val idle = TranslatorState(backendPreference = BackendPreference.CPU)
        val switch = { switches++; Unit }
        idle.copy(busy = true).changeBackendIfIdle(BackendPreference.GPU, switch)
        idle.copy(backendSwitching = true).changeBackendIfIdle(BackendPreference.GPU, switch)
        idle.changeBackendIfIdle(BackendPreference.CPU, switch)
        assertEquals(0, switches)
        idle.changeBackendIfIdle(BackendPreference.GPU, switch)
        assertEquals(1, switches)
    }

    private fun unexpected(): Nothing = throw AssertionError("Unexpected fallback or output")
}
