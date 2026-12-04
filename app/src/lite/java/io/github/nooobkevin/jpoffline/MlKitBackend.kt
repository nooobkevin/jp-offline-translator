package io.github.nooobkevin.jpoffline

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.ExecutionException

internal class MlKitBackend : LiteBackend {
    private val manager get() = RemoteModelManager.getInstance()
    private val clients = mutableMapOf<LiteTarget, Translator>()

    override fun downloaded(): Set<LanguagePack> {
        val codes = Tasks.await(manager.getDownloadedModels(TranslateRemoteModel::class.java))
            .mapTo(mutableSetOf()) { it.language }
        return LanguagePack.entries.filterTo(mutableSetOf()) { it.code in codes }
    }

    override fun download(pack: LanguagePack) {
        Tasks.await(manager.download(
            TranslateRemoteModel.Builder(pack.code).build(),
            DownloadConditions.Builder().build(),
        ))
    }

    @Synchronized
    override fun translate(target: LiteTarget, lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val client = clients.getOrPut(target) {
            Translation.getClient(TranslatorOptions.Builder()
                .setSourceLanguage(LanguagePack.Japanese.code)
                .setTargetLanguage(target.code)
                .build())
        }
        return lines.chunked(4).flatMap { batch ->
            val tasks = batch.map(client::translate)
            Tasks.await(Tasks.whenAllComplete(tasks))
            tasks.map { Tasks.await(it) }
        }
    }

    @Synchronized
    fun reset() {
        clients.values.forEach(Translator::close)
        clients.clear()
    }
}

internal fun mlKitErrorCode(error: Exception): Int =
    ((if (error is ExecutionException) error.cause else error) as? MlKitException)?.errorCode ?: -1

internal fun packErrorReason(code: Int): String = when (code) {
    MlKitException.NETWORK_ISSUE, MlKitException.UNAVAILABLE, MlKitException.DEADLINE_EXCEEDED ->
        "網路或下載服務無法連線"
    MlKitException.NOT_ENOUGH_SPACE, MlKitException.RESOURCE_EXHAUSTED -> "儲存空間不足"
    MlKitException.MODEL_HASH_MISMATCH -> "語言包驗證失敗"
    MlKitException.PERMISSION_DENIED -> "下載權限不足"
    else -> "無法取得離線語言包"
}
