package com.fastdrop.transfer.platform

import android.annotation.SuppressLint
import android.util.Log
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import com.fastdrop.transfer.ui.FoldAlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.fastdrop.transfer.ui.FoldDialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor

@Composable
fun QrScannerDialog(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val onResult by rememberUpdatedState(onScanned)
    var failure by remember { mutableStateOf<String?>(null) }
    failure?.let { message ->
        FoldAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("暂时无法扫码") },
            text = { Text("$message\n也可以在「发送」页的「附近设备」旁手动输入 IP 和端口连接。") },
            confirmButton = { TextButton(onClick = { failure = null }) { Text("重试") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("返回") } }
        )
        return
    }

    FoldDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black
        ) {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val targetSize = minOf(maxWidth * 0.72f, maxHeight * 0.58f, 360.dp)
                val context = LocalContext.current
                key(lifecycleOwner, context) {
                    val session = remember {
                        QrCameraSession(ContextCompat.getMainExecutor(context), { onResult(it) }, { failure = it })
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx -> FrameLayout(ctx).also { session.start(lifecycleOwner, it) } },
                        onRelease = { session.release() }
                    )
                }

                // Top close bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, start = 12.dp, end = 12.dp)
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
                    }
                }

                // Center viewfinder box + hint
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(targetSize)
                            .border(3.dp, Color(0xFF60A5FA), RoundedCornerShape(20.dp))
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(
                        text = "对准另一台设备的「极速互传」二维码",
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

/** One instance per scan attempt. All terminal callbacks and cleanup run on the main thread. */
private class QrCameraSession(
    private val main: Executor,
    private val onResult: (String) -> Unit,
    private val onFailure: (String) -> Unit
) {
    private var scanner: BarcodeScanner? = null
    private var unbind: (() -> Unit)? = null
    private var removeObserver: (() -> Unit)? = null
    @Volatile private var finished = false

    fun start(owner: LifecycleOwner, container: FrameLayout) {
        guard("扫码组件初始化失败，请重试。") {
            val options = BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            val reader = BarcodeScanning.getClient(options)
            scanner = reader
            openCamera(owner, reader, container)
        }
    }

    private fun openCamera(owner: LifecycleOwner, reader: BarcodeScanner, container: FrameLayout) {
        val message = "无法打开相机，请检查相机权限或关闭其他正在使用相机的应用。"
        guard(message) {
            val view = PreviewView(container.context)
            container.addView(view)
            val future = ProcessCameraProvider.getInstance(container.context)
            future.addListener({
                if (finished) return@addListener
                guard(message) {
                    val provider = future.get()
                    val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    unbind = {
                        analysis.clearAnalyzer()
                        provider.unbind(preview, analysis)
                    }
                    analysis.setAnalyzer(Dispatchers.Default.asExecutor()) { analyze(reader, it) }
                    val camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    val states = camera.cameraInfo.cameraState
                    val observer = Observer<CameraState> { state ->
                        state.error?.let { fail(message, it.cause) }
                    }
                    removeObserver = { states.removeObserver(observer) }
                    states.observe(owner, observer)
                }
            }, main)
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(reader: BarcodeScanner, frame: ImageProxy) {
        var pending = false
        val message = "二维码识别失败，请重新打开扫码。"
        try {
            if (finished) return
            guard(message) {
                val media = frame.image ?: return@guard
                val image = InputImage.fromMediaImage(media, frame.imageInfo.rotationDegrees)
                reader.process(image).addOnCompleteListener(main) { task ->
                    try {
                        if (finished) return@addOnCompleteListener
                        if (!task.isSuccessful) {
                            fail(message, task.exception)
                            return@addOnCompleteListener
                        }
                        val raw = task.result.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotBlank) }
                        if (raw != null) {
                            finished = true
                            onResult(raw)
                        }
                    } finally {
                        frame.close()
                    }
                }
                pending = true
            }
        } finally {
            // A synchronous exception or early exit has no completion listener to release the frame.
            if (!pending) frame.close()
        }
    }

    private inline fun guard(message: String, operation: () -> Unit) {
        try {
            operation()
        } catch (e: Exception) {
            fail(message, e)
        } catch (e: LinkageError) {
            fail(message, e)
        }
    }

    private fun fail(message: String, cause: Throwable?) {
        main.execute {
            if (!finished) {
                finished = true
                Log.w("QrScanner", message, cause)
                onFailure(message)
            }
        }
    }

    fun release() {
        finished = true
        runCatching { removeObserver?.invoke() }
        runCatching { unbind?.invoke() }
        runCatching { scanner?.close() }
        removeObserver = null
        unbind = null
        scanner = null
    }
}
