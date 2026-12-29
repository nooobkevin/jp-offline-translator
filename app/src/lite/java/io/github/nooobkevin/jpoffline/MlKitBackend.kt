package io.github.nooobkevin.jpoffline

import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicInteger

internal class MlKitBackend(private val workers: Int = 4) : LiteBackend, AutoCloseable {
    private val manager get() = RemoteModelManager.getInstance()
    private val clients = mutableMapOf<LiteTarget, Translator>()
    private val reverseClients = mutableMapOf<Pair<String, String>, Translator>()
    private val slots = Semaphore(workers)

    override suspend fun downloaded(): Set<LanguagePack> {
        val codes = manager.getDownloadedModels(TranslateRemoteModel::class.java).await()
            .mapTo(mutableSetOf()) { it.language }
        return LanguagePack.entries.filterTo(mutableSetOf()) { it.code in codes }
    }

    override suspend fun download(pack: LanguagePack) {
        manager.download(
            TranslateRemoteModel.Builder(pack.code).build(),
            DownloadConditions.Builder().build(),
        ).await()
    }

    @Synchronized
    private fun client(target: LiteTarget) = clients.getOrPut(target) {
        Translation.getClient(TranslatorOptions.Builder()
            .setSourceLanguage(LanguagePack.Japanese.code)
            .setTargetLanguage(target.code)
            .build())
    }

    @Synchronized
    private fun reverseClient(sourceCode: String): Translator =
        reverseClients.getOrPut(sourceCode to LanguagePack.Japanese.code) {
            Translation.getClient(TranslatorOptions.Builder()
                .setSourceLanguage(sourceCode)
                .setTargetLanguage(LanguagePack.Japanese.code)
                .build())
        }

    override suspend fun translate(target: LiteTarget, lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val client = client(target)
        return translateBlocks(lines, workers) { line ->
            slots.withPermit { client.translate(line).await() }
        }
    }

    override suspend fun translateToJapanese(sourceCode: String, lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val client = reverseClient(sourceCode)
        return translateBlocks(lines, workers) { line ->
            slots.withPermit { client.translate(line).await() }
        }
    }

    @Synchronized
    override fun close() {
        clients.values.forEach(Translator::close)
        clients.clear()
        reverseClients.values.forEach(Translator::close)
        reverseClients.clear()
    }
}

private class BlockResult<Output>(val value: Output)

internal suspend fun <Input, Output> translateBlocks(
    items: List<Input>,
    workers: Int,
    translate: suspend (Input) -> Output,
): List<Output> = coroutineScope {
    require(workers > 0)
    if (workers == 1) return@coroutineScope items.map { translate(it) }
    val next = AtomicInteger()
    val results = arrayOfNulls<BlockResult<Output>>(items.size)
    List(minOf(workers, items.size)) {
        async {
            while (true) {
                val index = next.getAndIncrement()
                if (index >= items.size) break
                results[index] = BlockResult(translate(items[index]))
            }
        }
    }.awaitAll()
    results.map { checkNotNull(it).value }
}

internal fun mlKitErrorCode(error: Exception): Int =
    (error as? MlKitException)?.errorCode ?: -1

internal fun packErrorReason(code: Int): String = when (code) {
    MlKitException.NETWORK_ISSUE, MlKitException.UNAVAILABLE, MlKitException.DEADLINE_EXCEEDED ->
        "網路或下載服務無法連線"
    MlKitException.NOT_ENOUGH_SPACE, MlKitException.RESOURCE_EXHAUSTED -> "儲存空間不足"
    MlKitException.MODEL_HASH_MISMATCH -> "語言包驗證失敗"
    MlKitException.PERMISSION_DENIED -> "下載權限不足"
    else -> "無法取得離線語言包"
}
