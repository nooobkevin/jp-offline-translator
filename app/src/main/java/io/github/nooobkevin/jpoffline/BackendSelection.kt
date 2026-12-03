package io.github.nooobkevin.jpoffline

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
    data class Cpu(val fallbackReason: String? = null) : BackendStatus
    data class Vulkan(val deviceName: String) : BackendStatus

    fun format(arm64: Boolean): String = when (this) {
        is Cpu -> {
            val cpu = if (arm64) "CPU / KleidiAI (armv8.6-A, i8mm/dotprod)" else "CPU (x86_64)"
            if (fallbackReason == null) cpu else "$cpu (Vulkan unavailable: $fallbackReason)"
        }
        is Vulkan -> "GPU / Vulkan ($deviceName)"
    }
}

internal class BackendSelection {
    private data class Loaded(val path: String, val preference: BackendPreference, val status: BackendStatus)
    private var loaded: Loaded? = null
    val actual get() = loaded?.status

    fun clear() { loaded = null }

    fun load(
        path: String,
        preference: BackendPreference,
        reload: Boolean,
        isCancelled: () -> Boolean,
        loadCpu: () -> Unit,
        loadVulkan: () -> String,
    ): BackendStatus {
        loaded?.let { if (!reload && it.path == path && it.preference == preference) return it.status }
        clear()
        val status = when (preference) {
            BackendPreference.CPU -> {
                loadCpu()
                BackendStatus.Cpu()
            }
            BackendPreference.GPU -> try {
                BackendStatus.Vulkan(loadVulkan())
            } catch (failure: IllegalStateException) {
                if (isCancelled()) throw failure
                loadCpu()
                BackendStatus.Cpu(failure.message?.takeIf { it.isNotBlank() } ?: "Initialization failed")
            }
        }
        loaded = Loaded(path, preference, status)
        return status
    }
}
