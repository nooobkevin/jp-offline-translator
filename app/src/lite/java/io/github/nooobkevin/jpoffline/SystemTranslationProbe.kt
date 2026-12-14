package io.github.nooobkevin.jpoffline

import android.content.Context
import android.icu.util.ULocale
import android.os.Build
import android.view.translation.TranslationCapability
import android.view.translation.TranslationManager
import android.view.translation.TranslationSpec
import androidx.annotation.RequiresApi

internal data class SystemProbe(
    val sdk: Int,
    val managerPresent: Boolean,
    val anyCapabilities: Boolean,
    val jaZhState: Int,
    val jaEnState: Int,
) {
    fun tsv(): String = "sdk\tmanager_present\tany_capabilities\tja_zh_state\tja_en_state\n" +
        listOf(sdk, if (managerPresent) 1 else 0, if (anyCapabilities) 1 else 0, jaZhState, jaEnState).joinToString("\t")
}

internal fun probeSystemTranslation(context: Context): SystemProbe =
    if (Build.VERSION.SDK_INT >= 31) probeApi31(context) else SystemProbe(Build.VERSION.SDK_INT, false, false, -1, -1)

@RequiresApi(31)
private fun probeApi31(context: Context): SystemProbe {
    val sdk = Build.VERSION.SDK_INT
    val manager = context.getSystemService(TranslationManager::class.java)
        ?: return SystemProbe(sdk, false, false, -1, -1)
    val format = TranslationSpec.DATA_FORMAT_TEXT
    val capabilities = try {
        manager.getOnDeviceTranslationCapabilities(format, format)
    } catch (_: RuntimeException) {
        return SystemProbe(sdk, true, false, -2, -2)
    }
    fun state(language: String): Int {
        val states = capabilities.filter {
            val target = it.targetSpec.locale
            it.sourceSpec.locale.language == "ja" && target.language == language &&
                (language != "zh" || ULocale.addLikelySubtags(target).script == "Hans")
        }.map { it.state }
        val priority = listOf(TranslationCapability.STATE_ON_DEVICE, TranslationCapability.STATE_DOWNLOADING,
            TranslationCapability.STATE_AVAILABLE_TO_DOWNLOAD, TranslationCapability.STATE_NOT_AVAILABLE)
        return priority.firstOrNull { it in states } ?: states.firstOrNull() ?: -1
    }
    return SystemProbe(sdk, true, capabilities.isNotEmpty(), state("zh"), state("en"))
}
