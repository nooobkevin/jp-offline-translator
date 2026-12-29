package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun CameraCapture(onClose: () -> Unit, onCapture: (Bitmap) -> Unit) {
    BackHandler(onBack = onClose)
    CameraPreview(onCapture = { bitmap, _ -> onCapture(bitmap) }) { camera, preview ->
        Column(Modifier.fillMaxSize().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Point at Japanese text", style = MaterialTheme.typography.titleMedium)
            preview(Modifier.fillMaxWidth().weight(1f))
            Text(camera.error ?: if (camera.capturing) "Capturing…" else "The photo is processed on this device and is not saved.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = camera.ready, onClick = camera.takePhoto) { Text("Capture & translate") }
                OutlinedButton(onClick = onClose) { Text("Back") }
            }
        }
    }
}

internal data class CameraControls(
    val ready: Boolean,
    val capturing: Boolean,
    val error: String?,
    val torchAvailable: Boolean,
    val torchOn: Boolean,
    val toggleTorch: () -> Unit,
    val takePhoto: () -> Unit,
)

internal data class CameraAnalysisFrame(val image: ImageProxy, val bufferToView: Matrix, val viewport: ImageSize)

private const val LiveAnalysisSettleMs = 250L

@Composable
internal fun CameraPreview(
    immersive: Boolean = false,
    onCapture: (Bitmap, Long) -> Unit,
    onAnalysis: ((CameraAnalysisFrame) -> Unit)? = null,
    onAnalysisPaused: () -> Unit = {},
    content: @Composable (CameraControls, @Composable (Modifier) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val main = remember(context) { ContextCompat.getMainExecutor(context) }
    val analysisEnabled = onAnalysis != null
    val active = remember(owner, analysisEnabled) { AtomicBoolean(false) }
    val deliver by rememberUpdatedState(onCapture)
    val analyze by rememberUpdatedState(onAnalysis)
    val pauseAnalysis by rememberUpdatedState(onAnalysisPaused)
    val view = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = if (immersive) PreviewView.ScaleType.FILL_CENTER else PreviewView.ScaleType.FIT_CENTER
        }
    }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var streaming by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }

    DisposableEffect(view, owner, analysisEnabled) {
        active.set(true)
        streaming = false
        capture = null
        capturing = false
        error = null
        val preview = Preview.Builder().build()
        val still = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG)
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(1600, 1200), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            ).build()
        val analysis = if (analysisEnabled) ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(960, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            ).build() else null
        val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) pauseAnalysis()
        }
        val startAnalysis = Runnable {
            if (!active.get() || !streaming) return@Runnable
            analysis?.setAnalyzer(main) { image ->
                val sink = analyze
                val sensorToView = if (streaming && !capturing && active.get()) view.sensorToViewTransform else null
                val bufferToSensor = Matrix()
                if (sink == null || sensorToView == null || view.width == 0 || view.height == 0 ||
                    !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                    !image.imageInfo.sensorToBufferTransformMatrix.invert(bufferToSensor)) {
                    image.close()
                } else {
                    val transform = Matrix().apply { setConcat(sensorToView, bufferToSensor) }
                    sink(CameraAnalysisFrame(image, transform, ImageSize(view.width.toFloat(), view.height.toFloat())))
                }
            }
        }
        if (analysis != null) owner.lifecycle.addObserver(lifecycle)
        val stream = Observer<PreviewView.StreamState> {
            streaming = it == PreviewView.StreamState.STREAMING
            if (analysis != null) {
                view.removeCallbacks(startAnalysis)
                if (streaming) view.postDelayed(startAnalysis, LiveAnalysisSettleMs) else analysis.clearAnalyzer()
            }
        }
        val torch = Observer<Int> { torchOn = it == androidx.camera.core.TorchState.ON }
        view.previewStreamState.observe(owner, stream)
        var bound: ProcessCameraProvider? = null
        var cameraInstance: Camera? = null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (active.get()) {
                try {
                    val provider = future.get()
                    val camera = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                    else CameraSelector.DEFAULT_FRONT_CAMERA
                    preview.setSurfaceProvider(view.surfaceProvider)
                    view.display?.let { analysis?.targetRotation = it.rotation }
                    val attached = if (analysis == null) provider.bindToLifecycle(owner, camera, preview, still) else {
                        try {
                            provider.bindToLifecycle(owner, camera, preview, still, analysis)
                        } catch (_: IllegalArgumentException) {
                            provider.unbind(preview, still, analysis)
                            error = "Live analysis is unavailable on this camera. You can still take a photo."
                            provider.bindToLifecycle(owner, camera, preview, still)
                        }
                    }
                    cameraInstance = attached.also {
                        if (immersive) it.cameraInfo.torchState.observe(owner, torch)
                        boundCamera = it
                    }
                    bound = provider
                    capture = still
                } catch (_: Exception) {
                    error = if (immersive) "Camera is unavailable. Try picking an image."
                    else "Camera is unavailable. Go back to pick an image."
                }
            }
        }, main)
        onDispose {
            active.set(false)
            view.previewStreamState.removeObserver(stream)
            if (immersive) cameraInstance?.cameraInfo?.torchState?.removeObserver(torch)
            if (analysis != null) {
                view.removeCallbacks(startAnalysis)
                analysis.clearAnalyzer()
                owner.lifecycle.removeObserver(lifecycle)
                pauseAnalysis()
                bound?.unbind(preview, still, analysis)
            } else bound?.unbind(preview, still)
        }
    }

    content(CameraControls(
        ready = streaming && capture != null && !capturing,
        capturing = capturing,
        error = error,
        torchAvailable = boundCamera?.cameraInfo?.hasFlashUnit() == true,
        torchOn = torchOn,
        toggleTorch = { boundCamera?.cameraControl?.enableTorch(!torchOn) },
        takePhoto = takePhoto@{
            val still = capture ?: return@takePhoto
            if (!streaming || capturing) return@takePhoto
            val started = SystemClock.elapsedRealtime()
            capturing = true
            if (analysisEnabled) pauseAnalysis()
            error = null
            view.display?.let { still.targetRotation = it.rotation }
            still.takePicture(Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bitmap = try {
                        if (active.get()) decodeCapture(image) else null
                    } catch (_: Exception) {
                        null
                    } finally {
                        image.close()
                    }
                    main.execute {
                        if (!active.get()) bitmap?.recycle()
                        else if (bitmap == null) {
                            capturing = false
                            error = "Could not read the photo. Try again."
                        } else {
                            capturing = false
                            deliver(bitmap, started)
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    main.execute {
                        if (active.get()) {
                            capturing = false
                            error = "Could not take a photo. Try again or pick an image."
                        }
                    }
                }
            })
        },
    )) { modifier -> AndroidView(factory = { view }, modifier = modifier) }
}

private fun decodeCapture(image: ImageProxy): Bitmap {
    check(image.format == ImageFormat.JPEG)
    val buffer = image.planes.single().buffer
    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = imageSampleSize(image.width, image.height, maxEdge = 3072)
    }
    val sampled = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val rotation = image.imageInfo.rotationDegrees
    if (rotation == 0) return sampled
    val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
    return Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, false).also {
        if (it !== sampled) sampled.recycle()
    }
}
