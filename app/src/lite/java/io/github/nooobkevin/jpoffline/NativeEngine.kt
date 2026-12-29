package io.github.nooobkevin.jpoffline

import android.os.Build
import androidx.annotation.Keep
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext

internal data class LiteHyMtConfig(
    val path: String,
    val gpu: Boolean = false,
    val threads: Int = 4,
    val batchThreads: Int = 4,
    val microbatch: Int = 128,
    val bigCores: Boolean = true,
    val cacheDirectory: String = "",
)

internal class LiteInferenceTrim {
    private var busy = false
    private var pending = false

    @Synchronized
    fun begin() {
        busy = true
        pending = false
    }

    @Synchronized
    fun end(): Boolean {
        busy = false
        val unload = pending
        pending = false
        return unload
    }

    @Synchronized
    fun request(): Boolean {
        if (busy) {
            pending = true
            return false
        }
        pending = false
        return true
    }
}

internal object LiteHyMtRuntime {
    val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "JPTranslator-HyMtRefine")
    }.asCoroutineDispatcher()
    val engine = NativeEngine()
    val operations = Mutex()
    private val trim = LiteInferenceTrim()

    fun begin() = trim.begin()

    fun end() {
        if (trim.end()) engine.close()
    }

    fun requestTrim() {
        worker.dispatch(EmptyCoroutineContext, Runnable {
            if (trim.request()) engine.close()
        })
    }
}

internal class NativeEngine {
    private var handle = 0L
    @Volatile private var cancelled = false
    private var loadedPath = ""
    private var loadedGpu = false
    private val cpuFallbackPaths = mutableSetOf<String>()
    private var firstGpuDecode = false
    var usingGpu: Boolean = false
        private set
    var backendLabel: String = ""
        private set
    var gpuFallbackReason: String? = null
        private set

    private fun cpuLabel(): String =
        if (Build.SUPPORTED_ABIS?.firstOrNull() == "arm64-v8a") "CPU / KleidiAI" else "CPU"

    private fun start(): Long {
        if (handle == 0L) {
            System.loadLibrary("jptranslator")
            val created = create()
            synchronized(this) {
                handle = created
                setCancelled(handle, cancelled)
            }
        }
        return handle
    }

    @Synchronized
    fun cancel(value: Boolean) {
        cancelled = value
        if (handle != 0L) setCancelled(handle, value)
    }

    fun isCancelled(): Boolean = cancelled

    fun isLoadedFor(config: LiteHyMtConfig): Boolean {
        val tryGpu = config.gpu && config.path !in cpuFallbackPaths
        return handle != 0L && loadedPath == config.path && loadedGpu == tryGpu
    }

    fun clearGpuFallback() {
        cpuFallbackPaths.clear()
        gpuFallbackReason = null
    }

    fun prepare(config: LiteHyMtConfig): Boolean {
        val tryGpu = config.gpu && config.path !in cpuFallbackPaths
        if (handle != 0L && loadedPath == config.path && loadedGpu == tryGpu) {
            return usingGpu
        }
        unload()
        var fallbackError: String? = null
        if (tryGpu) {
            try {
                val rawDevice = load(start(), config.path.encodeToByteArray(), true, config.threads, true, byteArrayOf(), false)
                val deviceName = rawDevice.decodeToString().trim().ifEmpty { "Vulkan" }
                loadedPath = config.path
                loadedGpu = true
                usingGpu = true
                firstGpuDecode = true
                gpuFallbackReason = null
                backendLabel = "GPU / Vulkan ($deviceName)"
                return true
            } catch (error: Exception) {
                fallbackError = error.message?.takeIf(String::isNotBlank) ?: "Vulkan 初始化失敗"
                unload()
            }
        }
        loadCpu(config, fallbackError)
        if (tryGpu) {
            cpuFallbackPaths += config.path
        }
        return false
    }

    private fun loadCpu(config: LiteHyMtConfig, fallbackReason: String? = null) {
        val cacheDir = config.cacheDirectory.takeIf { it.isNotBlank() && File(it).isDirectory }.orEmpty()
        load(start(), config.path.encodeToByteArray(), false, config.threads, true, cacheDir.encodeToByteArray(), false)
        loadedPath = config.path
        loadedGpu = false
        usingGpu = false
        firstGpuDecode = false
        gpuFallbackReason = fallbackReason
        backendLabel = if (fallbackReason != null) {
            "${cpuLabel()}（已從 GPU 回退：$fallbackReason）"
        } else {
            cpuLabel()
        }
    }

    fun promptFits(prefix: String, body: String, cap: Int): Boolean =
        nativePromptFits(start(), body.encodeToByteArray(), prefix.encodeToByteArray(), cap)

    fun translate(
        config: LiteHyMtConfig,
        prefix: String,
        body: String,
        cap: Int,
        greedy: Boolean = true,
        sink: TokenSink,
    ): Boolean {
        val promptBytes = body.encodeToByteArray()
        val prefixBytes = prefix.encodeToByteArray()
        val microbatch = if (usingGpu) config.microbatch.coerceAtMost(128) else 256
        val bigCores = if (usingGpu) false else config.bigCores
        if (usingGpu && firstGpuDecode) {
            val buffered = ArrayList<ByteArray>(2)
            try {
                val stats = translate(
                    start(), promptBytes, config.threads, cap, prefixBytes,
                    config.batchThreads, microbatch, true, false, true, greedy, false, 0,
                    TokenSink { chunk ->
                        if (firstGpuDecode) {
                            if (buffered.isEmpty()) {
                                buffered.add(chunk.copyOf())
                            } else {
                                buffered.forEach(sink::onBytes)
                                buffered.clear()
                                firstGpuDecode = false
                                sink.onBytes(chunk)
                            }
                        } else {
                            sink.onBytes(chunk)
                        }
                    },
                )
                if (buffered.isNotEmpty() && !cancelled) {
                    buffered.forEach(sink::onBytes)
                    buffered.clear()
                }
                firstGpuDecode = false
                return stats.size > 3 && stats[3] != 0.0
            } catch (error: Exception) {
                if (cancelled || !firstGpuDecode) throw error
                val reason = error.message?.takeIf(String::isNotBlank) ?: "首次 GPU 解碼失敗"
                unload()
                loadCpu(config, reason)
                cpuFallbackPaths += config.path
                val stats = translate(
                    start(), promptBytes, config.threads, cap, prefixBytes,
                    config.batchThreads, 256, true, config.bigCores, true, greedy, false, 0, sink,
                )
                return stats.size > 3 && stats[3] != 0.0
            }
        }
        val stats = translate(
            start(), promptBytes, config.threads, cap, prefixBytes,
            config.batchThreads, microbatch, true, bigCores, true, greedy, false, 0, sink,
        )
        return stats.size > 3 && stats[3] != 0.0
    }

    fun close() {
        unload()
        cpuFallbackPaths.clear()
        loadedPath = ""
        loadedGpu = false
        usingGpu = false
        firstGpuDecode = false
        backendLabel = ""
        gpuFallbackReason = null
    }

    @Synchronized
    private fun unload() {
        if (handle != 0L) destroy(handle)
        handle = 0L
    }

    @Keep
    fun interface TokenSink {
        @Keep fun onBytes(bytes: ByteArray)
    }

    private external fun create(): Long
    private external fun destroy(handle: Long)
    private external fun setCancelled(handle: Long, cancelled: Boolean)
    private external fun nativePromptFits(handle: Long, body: ByteArray, prefix: ByteArray, cap: Int): Boolean
    private external fun load(
        handle: Long,
        path: ByteArray,
        gpu: Boolean,
        threads: Int,
        extraBuffers: Boolean,
        cacheDirectory: ByteArray,
        overlapCacheVerify: Boolean,
    ): ByteArray
    private external fun translate(
        handle: Long,
        prompt: ByteArray,
        threads: Int,
        cap: Int,
        prefix: ByteArray,
        batchThreads: Int,
        microbatch: Int,
        residentPool: Boolean,
        bigCores: Boolean,
        flashAuto: Boolean,
        greedy: Boolean,
        detailed: Boolean,
        warmMode: Int,
        sink: TokenSink,
    ): DoubleArray
}
