package com.fastdrop.transfer.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.core.net.toUri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fastdrop.transfer.protocol.SendableFile
import com.fastdrop.transfer.protocol.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private val extensions = setOf("jpg","jpeg","png","gif","webp","heic","heif","avif","bmp")
internal val SendableFile.isPhoto get() = mimeType.startsWith("image/", true) ||
    name.substringAfterLast('.', "").lowercase() in extensions

private val decoding = Dispatchers.IO.limitedParallelism(2)
private val thumbnails = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}

private class Preview(val image: Bitmap?)

// Decode the same source that will be sent, including a cached ACTION_SEND
// stream. Never decode the original at full resolution just to make a thumbnail.
@Composable
private fun photo(file: SendableFile, limit: Int): Preview? = key(file.id, limit) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val small = limit <= 160
    val result by produceState<Preview?>(if (small) thumbnails.get(file.id)?.let(::Preview) else null) {
        if (value == null) value = withContext(decoding) {
            val image = try {
                val uri = requireNotNull(file.previewUri).toUri()
                val source = when (uri.scheme) {
                    "content" -> ImageDecoder.createSource(resolver, uri)
                    "file" -> ImageDecoder.createSource(File(requireNotNull(uri.path)))
                    else -> error("不可预览")
                }
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val (w, h) = info.size.run { width to height }
                    val ratio = limit.toFloat() / maxOf(w, h)
                    if (ratio < 1f) decoder.setTargetSize((w * ratio).roundToInt().coerceAtLeast(1),
                        (h * ratio).roundToInt().coerceAtLeast(1))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    if (small) decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
            } catch (_: Exception) { null }
              catch (_: OutOfMemoryError) { thumbnails.evictAll(); null }
            if (small && image != null) thumbnails.put(file.id, image)
            Preview(image)
        }
    }
    result
}

@Composable
internal fun PhotoThumb(file: SendableFile) {
    val bmp = photo(file, 144)?.image
    if (bmp == null) Icon(Icons.Default.Image, "图片", Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
    else Image(bmp.asImageBitmap(), "预览图片", Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)),
        contentScale = ContentScale.Crop)
}

@Composable
internal fun PhotoDialog(file: SendableFile, index: Int, count: Int,
                         move: (Int) -> Unit, close: () -> Unit, remove: () -> Unit) {
    FoldDialog(onDismissRequest = close) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1} / $count  ·  ${formatBytes(file.size)}",
                        style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text("关闭") }
                }
                Text(file.path, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val viewport = LocalWindowInfo.current.containerSize
                val limit = maxOf(viewport.width, viewport.height).coerceIn(1024, 2048)
                val result = photo(file, limit)
                var scale by remember(file.id, limit) { mutableFloatStateOf(1f) }
                var pan by remember(file.id, limit) { mutableStateOf(Offset.Zero) }
                val navigate by rememberUpdatedState(move)
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()
                    .pointerInput(file.id) {
                        detectTapGestures(onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            pan = Offset.Zero
                        })
                    }
                    .pointerInput(file.id, index, count) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var travel = Offset.Zero
                            var swipe = scale == 1f
                            do {
                                val event = awaitPointerEvent()
                                val delta = event.calculatePan()
                                if (event.changes.size > 1) swipe = false
                                if (swipe) travel += delta
                                else {
                                    scale = (scale * event.calculateZoom()).coerceIn(1f, 6f)
                                    val x = size.width * (scale - 1f) / 2f
                                    val y = size.height * (scale - 1f) / 2f
                                    pan = Offset((pan.x + delta.x).coerceIn(-x, x), (pan.y + delta.y).coerceIn(-y, y))
                                }
                            } while (event.changes.any { it.pressed })
                            if (swipe && abs(travel.x) > 56.dp.toPx() && abs(travel.x) > abs(travel.y)) {
                                val next = index + if (travel.x < 0) 1 else -1
                                if (next in 0 until count) navigate(next)
                            }
                        }
                    }, contentAlignment = Alignment.Center) {
                    when {
                        result == null -> CircularProgressIndicator()
                        result.image == null -> Text("无法预览这张图片，请核对原文件")
                        else -> Image(result.image.asImageBitmap(), file.name, Modifier.fillMaxSize().graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = pan.x
                            translationY = pan.y
                        }, contentScale = ContentScale.Fit)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { move(index - 1) }, enabled = index > 0) { Text("上一张") }
                    TextButton(onClick = remove) { Text("移出队列", color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { move(index + 1) }, enabled = index < count - 1) { Text("下一张") }
                }
            }
        }
    }
}
