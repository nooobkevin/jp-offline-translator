package io.github.nooobkevin.jpoffline

import android.os.Process
import androidx.annotation.Keep
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext

internal data class InferenceStats(
    val loadMs: Double,
    val prefillRate: Double,
    val decodeRate: Double,
    val hitLimit: Boolean,
    val prefillTokens: Int,
    val decodeTokens: Int,
    val prefillMs: Double,
    val decodeMs: Double,
    val reusedTokens: Int,
    val contextMs: Double,
    val firstTokenMs: Double,
    val samplingMs: Double,
    val gpuPrefillWaitMs: Double,
    val gpuDecodeWaitMs: Double,
    val decodeSamples: DoubleArray,
    val draftProposed: Int = 0,
    val draftAccepted: Int = 0,
    val sequenceTokens: List<Int> = listOf(decodeTokens),
    val sequencePromptTokens: List<Int> = listOf(prefillTokens + reusedTokens),
    val copiedPrefixTokens: Int = 0,
    val preparedPrefixMs: Double = 0.0,
)

internal data class CpuTuning(
    val batchThreads: Int = 4,
    val microbatch: Int = 256,
    val residentPool: Boolean = true,
    val bigCores: Boolean = false,
    val flashAuto: Boolean = true,
    val extraBuffers: Boolean = true,
)

internal object ResidentInference {
    val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE)
            task.run()
        }, "JPTranslator-Inference")
    }.asCoroutineDispatcher()
    val engine = NativeEngine()
    val operations = Mutex()
    private val trim = InferenceTrim()
    private var active: Any? = null

    @Synchronized
    fun begin(owner: Any, isCancelled: () -> Boolean) {
        trim.begin()
        active = owner
        engine.cancel(isCancelled())
    }

    @Synchronized
    fun end() {
        active = null
        if (trim.end()) engine.close()
    }

    fun requestTrim() {
        worker.dispatch(EmptyCoroutineContext, Runnable {
            if (trim.request()) engine.close()
        })
    }

    @Synchronized
    fun cancel(owner: Any) {
        if (active === owner) engine.cancel(true)
    }

    @Synchronized
    fun prepareRestore(owner: Any) {
        check(active === owner)
        active = null
        engine.cancel(false)
    }
}

internal data class NativeSetup(
    val path: String, val config: RunConfig, val cpuCacheDirectory: String, val overlapCacheVerify: Boolean = false,
)

internal data class NativeTranslation(
    val prompt: String,
    val threads: Int,
    val cap: Int,
    val prefix: String,
    val tuning: CpuTuning,
    val greedy: Boolean,
    val detailed: Boolean,
    val warmMode: WarmMode,
    val onCpuFallback: (BackendStatus.Cpu) -> Unit,
    val sink: NativeEngine.TokenSink,
)

internal class NativeEngine : BlockingTranslationEngine<NativeSetup, BackendStatus, NativeTranslation, InferenceStats> {
    override val id = 0
    override fun supports(setup: NativeSetup): Boolean = setup.path.isNotBlank()

    private var handle = 0L
    @Volatile private var cancelled = false
    private val backend = BackendSelection()
    private var cacheDirectory = ""
    val actualBackend get() = backend.actual
    var completedLoads = 0
        private set
    fun settingsUsed(parallel: Boolean = false) = if (handle == 0L) "" else nativeSettings(handle, parallel)
    val loadProfile get() = if (handle == 0L) "" else nativeLoadProfile(handle)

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

    fun isResident(path: String, config: RunConfig) =
        backend.isResident(path, config.backend, config.extraCpuBuffers)

    override fun prepare(setup: NativeSetup): BackendStatus = with(setup) {
        cacheDirectory = cpuCacheDirectory
        backend.load(
            path, config.backend, false, ::isCancelled,
            loadCpu = { loadCpu(path, config.threads, config.extraCpuBuffers, overlapCacheVerify) },
            loadVulkan = {
                load(start(), path.encodeToByteArray(), true, config.threads, true, byteArrayOf(), false).decodeToString()
                    .also { completedLoads++ }
            },
            extraBuffers = config.extraCpuBuffers,
        )
    }

    private fun loadCpu(path: String, threads: Int, extraBuffers: Boolean = true, overlapCacheVerify: Boolean = false) {
        load(start(), path.encodeToByteArray(), false, threads, extraBuffers, cacheDirectory.encodeToByteArray(), overlapCacheVerify)
        completedLoads++
    }

    fun promptFits(prompt: ImagePrompt): Boolean =
        nativePromptFits(start(), prompt.body.encodeToByteArray(), prompt.prefix.encodeToByteArray(), prompt.cap)

    fun prepareLines(prefix: String, config: RunConfig) = with(config.tuning) {
        nativePrepareLines(start(), prefix.encodeToByteArray(), config.threads, batchThreads,
            microbatch, bigCores, flashAuto, config.imageInference.width)
    }

    fun discardLines() {
        if (handle != 0L) nativeDiscardLines(handle)
    }

    fun translateLines(prompts: List<ImagePrompt>, config: RunConfig, sink: LineSink): InferenceStats {
        val prefix = prompts.first().prefix
        require(prompts.all { it.prefix == prefix })
        val tuning = config.tuning
        val stats = nativeTranslateLines(start(), prompts.map { it.body.encodeToByteArray() }.toTypedArray(),
            prefix.encodeToByteArray(), prompts.map { it.cap }.toIntArray(), config.threads, tuning.batchThreads,
            tuning.microbatch, tuning.bigCores, tuning.flashAuto, config.imageInference.copyPrefix,
            config.imageInference.width, sink)
        val counts = prompts.indices.map { stats[8 + 2 * it].toInt() }
        val promptCounts = prompts.indices.map { stats[9 + 2 * it].toInt() }
        return InferenceStats(0.0, 0.0, 0.0, false, stats[0].toInt(), counts.sum(), stats[2], stats[3], 0,
            stats[4], stats[5], stats[6], 0.0, 0.0, stats.copyOfRange(8 + 2 * prompts.size, stats.size),
            sequenceTokens = counts, sequencePromptTokens = promptCounts, copiedPrefixTokens = stats[1].toInt(),
            preparedPrefixMs = stats[7])
    }

    fun translate(
        prompt: String,
        threads: Int,
        cap: Int = 1024,
        prefix: String = "",
        tuning: CpuTuning,
        greedy: Boolean = false,
        detailed: Boolean = false,
        warmMode: WarmMode = WarmMode.DEFAULT,
        onCpuFallback: (BackendStatus.Cpu) -> Unit,
        sink: TokenSink,
    ): InferenceStats = translate(NativeTranslation(prompt, threads, cap, prefix, tuning, greedy, detailed, warmMode, onCpuFallback, sink))

    override fun translate(input: NativeTranslation): InferenceStats = with(input) {
        val body = prompt.encodeToByteArray()
        val sharedPrefix = prefix.encodeToByteArray()
        val stats = backend.translate(::isCancelled, ::unload, { loadCpu(it, threads) }, onCpuFallback, sink::onBytes) { emit ->
            translate(start(), body, threads, cap, sharedPrefix, tuning.batchThreads, tuning.microbatch,
                tuning.residentPool, tuning.bigCores, tuning.flashAuto, greedy, detailed, warmMode.nativeCode, TokenSink(emit))
        }
        InferenceStats(
            stats[0], stats[1], stats[2], stats[3] != 0.0, stats[4].toInt(), stats[5].toInt(),
            stats[6], stats[7], stats[8].toInt(), stats[9], stats[10], stats[11], stats[12], stats[13],
            stats.copyOfRange(16, stats.size), stats[14].toInt(), stats[15].toInt(),
        )
    }

    fun close() {
        unload()
        backend.clear()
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

    @Keep
    fun interface LineSink {
        @Keep fun onLine(index: Int, bytes: ByteArray, hitLimit: Boolean)
    }

    private external fun nativePrepareLines(
        handle: Long, prefix: ByteArray, threads: Int, batchThreads: Int, microbatch: Int,
        bigCores: Boolean, flashAuto: Boolean, width: Int,
    )
    private external fun nativeDiscardLines(handle: Long)
    private external fun nativeTranslateLines(
        handle: Long, bodies: Array<ByteArray>, prefix: ByteArray, caps: IntArray, threads: Int, batchThreads: Int,
        microbatch: Int, bigCores: Boolean, flashAuto: Boolean, copyPrefix: Boolean, width: Int, sink: LineSink,
    ): DoubleArray

    private external fun create(): Long
    private external fun destroy(handle: Long)
    private external fun setCancelled(handle: Long, cancelled: Boolean)
    private external fun nativeSettings(handle: Long, parallel: Boolean): String
    private external fun nativeLoadProfile(handle: Long): String
    private external fun nativePromptFits(handle: Long, body: ByteArray, prefix: ByteArray, cap: Int): Boolean
    private external fun load(
        handle: Long, path: ByteArray, gpu: Boolean, threads: Int, extraBuffers: Boolean, cacheDirectory: ByteArray,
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
