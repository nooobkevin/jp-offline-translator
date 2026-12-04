package io.github.nooobkevin.jpoffline

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val model by viewModels<LiteModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) acceptShare(intent)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { LiteApp(model) } } }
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
private fun LiteApp(model: LiteModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(model::recognize) }
    var cameraOpen by rememberSaveable { mutableStateOf(false) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraOpen = granted
        cameraDenied = !granted
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
        Text("JP Offline Lite", style = MaterialTheme.typography.headlineSmall)
        if (cameraOpen && state.screen == LiteScreen.Image && !state.busy) {
            CameraCapture(onClose = { cameraOpen = false }) {
                cameraOpen = false
                model.recognizeCapture(it)
            }
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LiteScreen.entries.forEach { screen ->
                FilterChip(state.screen == screen, onClick = { model.select(screen) }, label = { Text(screen.label) })
            }
        }
        HorizontalDivider()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LiteTarget.entries.forEach { target ->
                    FilterChip(state.target == target, onClick = { model.target(target) }, enabled = !state.busy,
                        label = { Text(target.label) })
                }
            }
            if (!state.ready || state.screen == LiteScreen.Benchmark) PackPanel(state, model)
            when (state.screen) {
                LiteScreen.Image -> PhotoPanel(state, model, picker) {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED) {
                        cameraOpen = true
                    } else permission.launch(Manifest.permission.CAMERA)
                }
                LiteScreen.Text -> {
                    OutlinedTextField(state.text, model::text, Modifier.fillMaxWidth(), enabled = !state.busy,
                        label = { Text("日本語") })
                    Button(onClick = model::translate, enabled = !state.busy && state.ready && state.text.isNotBlank()) {
                        Text("Translate with Google")
                    }
                    SelectionContainer { Text(state.output) }
                    if (state.output.isNotBlank()) GoogleAttribution()
                }
                LiteScreen.Benchmark -> BenchmarkPanel(state, model)
            }
            if (cameraDenied && state.screen == LiteScreen.Image) Text("相機權限未授予，仍可選取照片。")
            if (state.status.isNotBlank()) Text(state.status)
        }
    }
}

@Composable
private fun PackPanel(state: LiteState, model: LiteModel) {
    for (pack in LanguagePack.entries) {
        val status = state.packs.getValue(pack)
        val reason = status.errorCode?.let { "（${packErrorReason(it)}，代碼 $it）" }.orEmpty()
        Text("${pack.label}：${status.stage.label}$reason")
    }
    Text("English：使用日本語包，不需額外下載")
    Button(onClick = model::download, enabled = !state.busy && !state.ready) { Text("下載離線語言包") }
    TextButton(onClick = model::refreshPacks, enabled = !state.busy) { Text("重新檢查") }
}

@Composable
private fun PhotoPanel(
    state: LiteState,
    model: LiteModel,
    picker: ManagedActivityResultLauncher<PickVisualMediaRequest, Uri?>,
    openCamera: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }, enabled = !state.busy) { Text("Pick image") }
        OutlinedButton(onClick = openCamera, enabled = !state.busy) { Text("Camera") }
    }
    state.image?.let { image ->
        ImageOverlay(image, state.overlay, enabled = state.overlay.isNotEmpty(),
            attribution = { GoogleAttribution() }, onViewport = {})
        Button(onClick = model::translate, enabled = !state.busy && state.ready && image.lines.isNotEmpty()) {
            Text("Translate with Google")
        }
    }
}

@Composable
private fun BenchmarkPanel(state: LiteState, model: LiteModel) {
    Button(onClick = model::benchmark, enabled = !state.busy && state.ready) { Text("一鍵完整測試") }
    Text("照片（若已選取）與短句各測三次：冷啟一次、暖啟兩次。照片計時含 OCR，不含選取與解碼。")
    if (state.rows.isNotEmpty()) {
        CopyTsv("Copy results TSV", state.rows.liteTsv(), enabled = !state.busy)
        state.rows.forEach { row ->
            val kind = if (row.photo) "Photo" else "Sentence"
            val trial = if (row.trial == 0) "cold" else "warm ${row.trial}/2"
            Text("ML Kit · $kind · $trial: ${if (row.ok) "${row.totalMs} ms" else "failed"}")
        }
    }
    HorizontalDivider()
    OutlinedButton(onClick = model::probe, enabled = !state.busy) { Text("系統翻譯探測") }
    Text("Android 12+。管理介面存在不代表廠商提供語言模型。-1 = 無符合項目；-2 = 查詢失敗。")
    state.probe?.let { probe ->
        Text("SDK ${probe.sdk} · manager ${probe.managerPresent} · capabilities ${probe.anyCapabilities}\n" +
            "ja→zh ${probe.jaZhState} · ja→en ${probe.jaEnState}")
        CopyTsv("Copy probe TSV", probe.tsv())
    }
}

@Composable
private fun GoogleAttribution() {
    Image(painterResource(R.drawable.powered_by_google_translate), "Powered by Google Translate",
        Modifier.background(Color.White).padding(2.dp))
}

@Composable
private fun CopyTsv(label: String, report: String, enabled: Boolean = true) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    OutlinedButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText(label, report)) }, enabled = enabled) {
        Text(label)
    }
}
