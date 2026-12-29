package io.github.nooobkevin.jpoffline

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val model by viewModels<LiteModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        val entered = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        val bar = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bar, bar)
        val opened = model.recordOpen(entered)
        if (savedInstanceState == null) acceptShare(intent)
        setContent { LiteTheme { LiteApp(model, opened, ::finish) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptShare(intent)
    }

    private fun acceptShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        uri?.let(model::recognize)
    }
}

@Composable
internal fun LiteTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xffa8c7fa)), content = content)
}

private enum class Panel { Packs, HyMt, Tools, Target, Text, TranslationHelp }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiteApp(model: LiteModel, opened: Long, finish: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(model::recognize) }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::importHyMtModel) }
    var cameraGranted by rememberSaveable {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }
    val photo = state.photo
    var selectedParagraph by rememberSaveable(photo?.id) { mutableStateOf<Int?>(null) }
    var showTranscript by rememberSaveable(photo?.id) { mutableStateOf(false) }
    var showTranslation by rememberPhotoTranslation(photo?.id)
    val live = photo == null
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val fullText = photo?.translated?.joinToString("\n").orEmpty()
    val back = {
        when {
            panel != null -> panel = null
            selectedParagraph != null -> selectedParagraph = null
            showTranscript -> showTranscript = false
            !live || state.busy -> model.closePhoto()
            else -> finish()
        }
    }
    BackHandler(enabled = panel != null || selectedParagraph != null || showTranscript || !live || state.busy, onBack = back)
    LaunchedEffect(opened) {
        delay((1_500 - (SystemClock.elapsedRealtime() - opened)).coerceAtLeast(0))
        model.startWarmup(opened, previewReady = false)
    }
    val stage = photo?.refineStage ?: RefineStage.Idle
    val stageLabel = when {
        photo == null -> ""
        photo.showingDraft -> "初稿 · ML Kit"
        stage is RefineStage.Refining -> "Hy-MT3 精翻中 ${stage.done}/${stage.total}"
        stage is RefineStage.Refined -> "已精翻 · Hy-MT3"
        stage is RefineStage.Partial -> "部分精翻 · Hy-MT3 ${stage.done}/${stage.total}"
        stage is RefineStage.Draft -> if (state.hasHyMtModel) "初稿 · ML Kit" else ""
        stage is RefineStage.Failed -> if (photo.draftTranslated.isNotEmpty()) "精翻失敗（已保留初稿）" else "精翻失敗"
        else -> ""
    }
    val refineProgress = (stage as? RefineStage.Refining)?.let {
        if (it.total > 0) it.done.toFloat() / it.total.toFloat() else null
    }
    val controls: @Composable (CameraControls?, @Composable (Modifier) -> Unit) -> Unit = { camera, preview ->
        if (camera?.ready == true && !state.busy) SideEffect { model.startWarmup(opened, previewReady = true) }
        LensScreen(
            target = state.target.cameraLabel,
            result = !live,
            shutterEnabled = camera?.ready == true && !state.busy,
            galleryEnabled = !state.busy && camera?.capturing != true,
            translated = fullText.isNotBlank(),
            hasOverlay = photo?.prepared?.overlays?.isNotEmpty() == true,
            showingOriginal = !showTranslation,
            flash = camera?.torchAvailable == true,
            flashOn = camera?.torchOn == true,
            packNeeded = !state.ready && !state.packsBusy,
            status = camera?.error ?: when {
                camera?.capturing == true -> "Capturing…"
                state.status.isNotBlank() -> state.status
                live && state.liveEnabled && !state.ready -> "Install offline language packs for Live."
                else -> ""
            },
            onBack = back,
            onTorch = { camera?.toggleTorch?.invoke() },
            onTarget = { panel = Panel.Target },
            onPacks = { panel = Panel.Packs },
            onBenchmark = { showTranslation = true; panel = Panel.Tools },
            onText = { panel = Panel.Text },
            onTranslationHelp = { panel = Panel.TranslationHelp },
            onToggleOriginal = { showTranslation = !showTranslation },
            onCapture = { camera?.takePhoto?.invoke() },
            onGallery = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onCopy = { clipboard.setPrimaryClip(ClipData.newPlainText("Translation", fullText)) },
            onShare = {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, fullText)
                }, null))
            },
            liveEnabled = state.liveEnabled,
            liveShowing = live && camera?.ready == true && state.liveLayer?.overlays?.isNotEmpty() == true,
            onLiveToggle = if (live) model::toggleLive else null,
            hasHyMtModel = state.hasHyMtModel,
            stageLabel = stageLabel,
            stageAccentRefined = photo?.isShowingRefined == true && stage is RefineStage.Refined,
            refineProgress = refineProgress,
            isRefining = stage is RefineStage.Refining,
            hasRefinedContent = photo?.hasRefinedContent == true,
            showingDraft = photo?.showingDraft == true,
            showingRefinedOverlay = photo?.isShowingRefined == true,
            onHyMtSettings = { panel = Panel.HyMt },
            onRefine = model::refineCurrentPhoto,
            onCancelRefine = model::cancelRefinement,
            onToggleDraft = model::toggleDraftView,
            onStageClick = if (photo != null && photo.paragraphs.isNotEmpty() && fullText.isNotBlank()) {
                { showTranscript = true }
            } else null,
        ) { modifier ->
            Box(modifier) {
                preview(Modifier.matchParentSize())
                if (live && state.liveEnabled && camera?.ready == true) {
                    state.liveLayer?.let { LiveOverlay(it, Modifier.matchParentSize()) }
                }
            }
        }
    }
    when {
        photo != null -> {
            val view = LocalView.current
            controls(null) { modifier ->
                FrozenPhoto(
                    photo,
                    modifier,
                    showTranslation,
                    onPhotoDrawn = {
                        val time = SystemClock.elapsedRealtime()
                        view.post { model.photoDrawn(photo.image.bitmap, time) }
                    },
                    selectedRow = selectedParagraph?.let { pIdx -> photo.paragraphs.getOrNull(pIdx)?.rows?.firstOrNull() },
                    onTapRow = { rowIdx ->
                        val pIdx = photo.paragraphs.indexOfFirst { rowIdx in it.rows }
                        if (pIdx >= 0) selectedParagraph = pIdx
                    },
                ) {
                    val time = SystemClock.elapsedRealtime()
                    view.post { model.overlayDrawn(photo.token, time) }
                }
            }
        }
        cameraGranted -> CameraPreview(
            immersive = true,
            onCapture = model::recognizeCapture,
            onAnalysis = if (state.liveEnabled && state.ready) model::analyzeLive else null,
            onAnalysisPaused = model::pauseLive,
        ) { camera, preview ->
            controls(camera, preview)
        }
        else -> controls(null) { modifier ->
            Box(modifier.background(Color(0xff101114)), contentAlignment = Alignment.Center) {
                OutlinedButton(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Enable camera") }
            }
        }
    }
    when (panel) {
        Panel.Target -> ToolsDialog("Translate to", { panel = null }) {
            LiteTarget.entries.forEach { option ->
                TextButton(enabled = !state.busy, onClick = { model.target(option); panel = null }) {
                    Text(
                        when (option) {
                            LiteTarget.Chinese -> "Chinese (Simplified)"
                            LiteTarget.TraditionalChinese -> "繁體中文（Hy-MT3 精翻）"
                            LiteTarget.English -> option.label
                        },
                    )
                }
            }
        }
        Panel.Packs -> ToolsDialog("下載離線語言包", { panel = null }) {
            for (pack in LanguagePack.entries) {
                val status = state.packs.getValue(pack)
                val reason = status.errorCode?.let { "（${packErrorReason(it)}，代碼 $it）" }.orEmpty()
                Text("${pack.label}：${status.stage.label}$reason")
            }
            Text("English：使用日本語包，不需額外下載")
            Button(onClick = model::download, enabled = !state.packsBusy && !state.ready) { Text("下載離線語言包") }
            TextButton(onClick = model::checkPacks, enabled = !state.packsBusy) { Text("重新檢查") }
        }
        Panel.HyMt -> ToolsDialog("Hy-MT3 精翻模型", { panel = null }) {
            Text(
                if (state.hasHyMtModel) "目前模型：${state.hyMtModelLabel}"
                else "尚未偵測到 GGUF 模型。匯入 Hy-MT3 1.8B（如 $DefaultHyMtModelName）後，即可在拍照後自動進行兩段式本地精翻。",
            )
            if (state.hyMtBackendLabel.isNotBlank()) {
                Text("目前推論後端：${state.hyMtBackendLabel}", style = MaterialTheme.typography.bodySmall)
            }
            if (state.importingModel) {
                val progress = state.importProgress
                if (progress != null && progress > 0f) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.importingModel) {
                    OutlinedButton(onClick = model::cancelImport) { Text("取消匯入") }
                } else {
                    Button(onClick = { modelPicker.launch(arrayOf("*/*")) }) { Text("匯入 GGUF") }
                }
                OutlinedButton(onClick = model::refreshHyMtModel, enabled = !state.importingModel) {
                    Text("重新掃描")
                }
            }
            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("拍完自動精翻", style = MaterialTheme.typography.bodyMedium)
                    Text("先用 ML Kit 秒出初稿，背景以 Hy-MT3 逐段替換", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = state.autoRefine, onCheckedChange = { model.toggleAutoRefine() })
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("Vulkan GPU 加速", style = MaterialTheme.typography.bodyMedium)
                    Text("預設 CPU 最穩；GPU 已啟用 ubatch=128 與幀率讓步", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = state.hyMtGpu, onCheckedChange = { model.toggleHyMtGpu() })
            }
            HorizontalDivider()
            Text(
                "也可透過 adb push 將模型放至：\n${model.externalModelDirectory()}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Panel.Tools -> ToolsDialog("Benchmark & system probe", { panel = null }) {
            BenchmarkPanel(state, model)
        }
        Panel.Text -> ToolsDialog("Translate Japanese text", { panel = null }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val toTarget = state.textDirection == TextDirection.ToTarget
                if (toTarget) {
                    Button(onClick = { model.setTextDirection(TextDirection.ToTarget) }) {
                        Text("日文 → ${state.target.cameraLabel}")
                    }
                    OutlinedButton(onClick = { model.setTextDirection(TextDirection.ToJapanesePolite) }) {
                        Text("中/英 → 日文（禮貌）")
                    }
                } else {
                    OutlinedButton(onClick = { model.setTextDirection(TextDirection.ToTarget) }) {
                        Text("日文 → ${state.target.cameraLabel}")
                    }
                    Button(onClick = { model.setTextDirection(TextDirection.ToJapanesePolite) }) {
                        Text("中/英 → 日文（禮貌）")
                    }
                }
            }
            OutlinedTextField(
                state.text,
                model::text,
                Modifier.fillMaxWidth(),
                label = {
                    Text(if (state.textDirection == TextDirection.ToTarget) "日本語" else "中文 / English")
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = model::translateText,
                    enabled = !state.textRefining && (state.ready || state.hasHyMtModel) && state.text.isNotBlank(),
                ) {
                    Text(
                        when {
                            state.textRefining -> "Hy-MT3 翻譯中…"
                            state.textDirection == TextDirection.ToTarget -> "Translate to ${state.target.cameraLabel}"
                            else -> "翻成禮貌日文"
                        },
                    )
                }
                if (state.textRefining) {
                    OutlinedButton(onClick = model::cancelTextTranslation) { Text("停止") }
                } else if (state.text.isNotEmpty()) {
                    TextButton(onClick = { model.text("") }) { Text("清除") }
                }
            }
            if (state.textError.isNotBlank()) {
                Text(state.textError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (state.output.isNotBlank()) {
                SelectionContainer { Text(state.output) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.textFromHyMt) {
                        Text("Hy-MT3 1.8B 本地精翻", style = MaterialTheme.typography.labelSmall)
                    } else {
                        GoogleAttribution()
                    }
                    TextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("Translation", state.output)) }) {
                        Text("複製")
                    }
                }
            }
        }
        Panel.TranslationHelp -> ToolsDialog("Translation help", { panel = null }) {
            TranslationHelp()
        }
        null -> Unit
    }
    if (photo != null && selectedParagraph != null) {
        val pIdx = checkNotNull(selectedParagraph)
        val paragraph = photo.paragraphs.getOrNull(pIdx)
        if (paragraph != null) {
            val currentText = photo.translated.getOrNull(pIdx).orEmpty()
            val draftText = photo.draftTranslated.getOrNull(pIdx).orEmpty()
            val isRefined = photo.isShowingRefined
            ModalBottomSheet(onDismissRequest = { selectedParagraph = null }) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (isRefined) "段落譯文 · Hy-MT3 精翻" else "段落譯文 · ML Kit 初稿",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SelectionContainer {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("原文", style = MaterialTheme.typography.labelMedium)
                            Text(paragraph.line.text)
                            if (currentText.isNotBlank()) {
                                Text("譯文", style = MaterialTheme.typography.labelMedium)
                                Text(currentText)
                            }
                            if (isRefined && draftText.isNotBlank() && draftText != currentText) {
                                Text("ML Kit 初稿：$draftText", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (currentText.isNotBlank()) {
                            TextButton(onClick = {
                                clipboard.setPrimaryClip(ClipData.newPlainText("Translation", currentText))
                                selectedParagraph = null
                            }) { Text("複製譯文") }
                        }
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Original", paragraph.line.text))
                            selectedParagraph = null
                        }) { Text("複製原文") }
                        TextButton(onClick = {
                            selectedParagraph = null
                            showTranscript = true
                        }) { Text("全文對照") }
                        TextButton(onClick = { selectedParagraph = null }) { Text("關閉") }
                    }
                }
            }
        }
    }
    if (photo != null && showTranscript) {
        ModalBottomSheet(onDismissRequest = { showTranscript = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("全文對照", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Translation", fullText))
                        }) { Text("複製全部") }
                        TextButton(onClick = { showTranscript = false }) { Text("關閉") }
                    }
                }
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    photo.paragraphs.forEachIndexed { index, paragraph ->
                        val text = photo.translated.getOrNull(index).orEmpty()
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(paragraph.line.text, style = MaterialTheme.typography.bodySmall)
                                if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (index < photo.paragraphs.lastIndex) HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
internal fun TranslationHelp() {
    val uriHandler = LocalUriHandler.current
    Text("Google Translate powers automatic translation in JP Offline Lite. Some signage uses the app’s own glossary.")
    TextButton(onClick = { runCatching { uriHandler.openUri("https://cloud.google.com/translate") } }) {
        Text("Google Cloud Translation")
    }
    Text("THIS SERVICE MAY CONTAIN TRANSLATIONS POWERED BY GOOGLE. GOOGLE DISCLAIMS ALL WARRANTIES " +
        "RELATED TO THE TRANSLATIONS, EXPRESS OR IMPLIED, INCLUDING ANY WARRANTIES OF ACCURACY, RELIABILITY, " +
        "AND ANY IMPLIED WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.")
}

@Composable
internal fun rememberPhotoTranslation(id: Long?) = key(id) { rememberSaveable { mutableStateOf(true) } }

@Composable
internal fun FrozenPhoto(
    photo: LitePhoto,
    modifier: Modifier,
    showTranslation: Boolean = true,
    onPhotoDrawn: () -> Unit = {},
    selectedRow: Int? = null,
    onTapRow: (Int) -> Unit = {},
    onOverlayDrawn: () -> Unit = {},
) {
    key(photo.id) {
        val prepared = photo.prepared
        val layout = remember(prepared) { { minimum: Float -> prepared?.layout(minimum).orEmpty() } }
        val labels = remember(prepared) { prepared?.overlays?.map(FrozenOverlay::label).orEmpty() }
        val selection = remember(labels, selectedRow) {
            selectedRow?.let { target -> labels.firstOrNull { it.box.index == target }?.box }
        }
        OverlayPreview(
            photo.image.bitmap, labels, showTranslation && prepared?.overlays?.isNotEmpty() == true,
            selection, {}, modifier, photo.token, layout, onPhotoDrawn, onOverlayDrawn, onTapRow,
        )
    }
}

@Composable
private fun ToolsDialog(title: String, dismiss: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
    )
}

@Composable
private fun BenchmarkPanel(state: LiteState, model: LiteModel) {
    Button(onClick = model::benchmark, enabled = !state.busy && state.ready) { Text("一鍵完整測試") }
    Text("照片比較 4 與 1 個工作槽；各用新用戶端測一次、重用兩次。模型不一定是冷的。短句另測三次。-1 = 未測得。")
    if (state.busy) Text(state.status.ifBlank { "Benchmark running…" })
    if (state.rows.isNotEmpty()) {
        CopyTsv("Copy results TSV", state.rows.liteTsv(), enabled = !state.busy)
        state.rows.forEach { row ->
            val kind = if (row.photo) "Photo" else "Sentence"
            Text("ML Kit · $kind · ${row.trial.label} · ×${row.workers}: ${if (row.ok) "${row.totalMs} ms" else "failed"}")
        }
    }
    HorizontalDivider()
    OutlinedButton(onClick = model::cycleLiveInterval) { Text("Live interval: ${state.liveIntervalMs} ms") }
    CopyTsv("Copy live metrics TSV", { model.liveMetrics().tsv() })
    HorizontalDivider()
    OutlinedButton(onClick = model::probe, enabled = !state.busy) { Text("系統翻譯探測") }
    Text("Android 12+。管理介面存在不代表廠商提供語言模型。-1 = 無符合項目；-2 = 查詢失敗。")
    state.probe?.let { probe ->
        Text("SDK ${probe.sdk} · manager ${probe.managerPresent} · capabilities ${probe.anyCapabilities}\n" +
            "ja→zh ${probe.jaZhState} · ja→en ${probe.jaEnState}")
        CopyTsv("Copy probe TSV", probe.tsv())
    }
}

internal val LiteTarget.cameraLabel
    get() = when (this) {
        LiteTarget.Chinese -> "Chinese"
        LiteTarget.TraditionalChinese -> "繁體中文"
        LiteTarget.English -> label
    }

@Composable
internal fun GoogleAttribution() {
    Image(painterResource(R.drawable.powered_by_google_translate), "Powered by Google Translate",
        Modifier.background(Color.White).padding(2.dp))
}

@Composable
private fun CopyTsv(label: String, report: String, enabled: Boolean = true) {
    CopyTsv(label, { report }, enabled)
}

@Composable
private fun CopyTsv(label: String, report: () -> String, enabled: Boolean = true) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    OutlinedButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText(label, report())) }, enabled = enabled) {
        Text(label)
    }
}
