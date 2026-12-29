package io.github.nooobkevin.jpoffline

import java.io.ByteArrayOutputStream

internal enum class BackendPreference { CPU, GPU }

internal val DEFAULT_BACKEND = BackendPreference.CPU
internal const val BACKEND_PREF_V2 = "backend_pref_v2"
internal const val LEGACY_BACKEND_PREF = "prefer_gpu"

internal interface BackendPreferences {
    fun read(key: String): String?
    fun update(key: String, value: String, removeKey: String)
}

internal fun migrateBackendPreference(preferences: BackendPreferences): BackendPreference {
    val saved = preferences.read(BACKEND_PREF_V2)
    if (saved == null) saveBackendPreference(preferences, DEFAULT_BACKEND)
    return BackendPreference.entries.firstOrNull { it.name == saved } ?: DEFAULT_BACKEND
}

internal fun saveBackendPreference(preferences: BackendPreferences, preference: BackendPreference) =
    preferences.update(BACKEND_PREF_V2, preference.name, LEGACY_BACKEND_PREF)

internal sealed interface BackendStatus {
    data class Cpu(val fallbackReason: String? = null, val extraBuffers: Boolean = true) : BackendStatus
    data class Vulkan(val deviceName: String) : BackendStatus

    fun format(arm64: Boolean): String = when (this) {
        is Cpu -> {
            val cpu = when {
                !extraBuffers -> "CPU (plain weight buffers)"
                arm64 -> "CPU / KleidiAI (armv8.6-A, i8mm/dotprod)"
                else -> "CPU (x86_64)"
            }
            if (fallbackReason == null) cpu else "$cpu (Vulkan unavailable: $fallbackReason)"
        }
        is Vulkan -> "GPU / Vulkan ($deviceName)"
    }
}

internal class BackendSelection {
    private data class Loaded(
        val path: String, val preference: BackendPreference, val status: BackendStatus, val extraBuffers: Boolean,
    )
    private var loaded: Loaded? = null
    private var firstVulkanDecode = false
    val actual get() = loaded?.status

    fun isResident(path: String, preference: BackendPreference, extraBuffers: Boolean): Boolean =
        loaded?.let { it.path == path && it.preference == preference && it.extraBuffers == extraBuffers } == true

    fun clear() {
        loaded = null
        firstVulkanDecode = false
    }

    fun load(
        path: String,
        preference: BackendPreference,
        reload: Boolean,
        isCancelled: () -> Boolean,
        loadCpu: () -> Unit,
        loadVulkan: () -> String,
        extraBuffers: Boolean = true,
    ): BackendStatus {
        if (!reload && isResident(path, preference, extraBuffers)) return checkNotNull(actual)
        clear()
        val status = when (preference) {
            BackendPreference.CPU -> {
                loadCpu()
                BackendStatus.Cpu(extraBuffers = extraBuffers)
            }
            BackendPreference.GPU -> try {
                BackendStatus.Vulkan(loadVulkan())
            } catch (failure: IllegalStateException) {
                if (isCancelled()) throw failure
                loadCpu()
                BackendStatus.Cpu(failure.message?.takeIf { it.isNotBlank() } ?: "Initialization failed", extraBuffers)
            }
        }
        loaded = Loaded(path, preference, status, extraBuffers)
        firstVulkanDecode = status is BackendStatus.Vulkan
        return status
    }

    fun <Result> translate(
        isCancelled: () -> Boolean,
        unload: () -> Unit,
        loadCpu: (String) -> Unit,
        onCpuFallback: (BackendStatus.Cpu) -> Unit,
        sink: (ByteArray) -> Unit,
        decode: ((ByteArray) -> Unit) -> Result,
    ): Result {
        val current = loaded
        if (!firstVulkanDecode || current == null) return decode(sink)
        val pending = ByteArrayOutputStream()
        var streamedLive = false
        val result = try {
            decode { chunk ->
                if (streamedLive) {
                    sink(chunk)
                } else if (pending.size() == 0) {
                    pending.write(chunk)
                } else if (!isCancelled()) {
                    streamedLive = true
                    firstVulkanDecode = false
                    sink(pending.toByteArray())
                    pending.reset()
                    sink(chunk)
                }
            }
        } catch (failure: IllegalStateException) {
            if (isCancelled() || streamedLive) throw failure
            clear()
            unload()
            if (isCancelled()) throw failure
            loadCpu(current.path)
            val status = BackendStatus.Cpu(failure.message?.takeIf { it.isNotBlank() } ?: "First decode failed",
                current.extraBuffers)
            loaded = current.copy(status = status)
            onCpuFallback(status)
            if (isCancelled()) throw failure
            return decode(sink)
        }
        if (!isCancelled()) {
            firstVulkanDecode = false
            if (!streamedLive && pending.size() > 0) sink(pending.toByteArray())
        }
        return result
    }
}
