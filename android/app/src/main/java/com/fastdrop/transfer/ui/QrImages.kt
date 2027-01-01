package com.fastdrop.transfer.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import com.fastdrop.transfer.platform.QrCodeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class QrSlot { LAN, HOTSPOT, WEB }

// One image per tab, owned by the activity ViewModel. Never write pairing data to saved state.
internal class QrImages {
    private data class Entry(val payload: String, val side: Int, val bitmap: Bitmap)
    private val entries = mutableMapOf<QrSlot, Entry>()
    fun clear(slot: QrSlot) { entries.remove(slot) }
    fun lookup(slot: QrSlot, payload: String, side: Int) =
        entries[slot]?.takeIf { it.payload == payload && it.side == side }?.bitmap
    fun save(slot: QrSlot, payload: String, side: Int, bitmap: Bitmap) {
        entries[slot] = Entry(payload, side, bitmap)
    }
}

internal val LocalQrImages = staticCompositionLocalOf<QrImages?> { null }

internal data class QrFrame(val bitmap: Bitmap?, val loading: Boolean)

// Reserve the final footprint from the first frame. Buttons beneath the QR
// must not move under a user's finger as the background renderer finishes.
@Composable
internal fun QrImage(frame: QrFrame, description: String, side: Dp) {
    val bounds = Modifier.size(side)
    if (frame.bitmap != null) Image(frame.bitmap.asImageBitmap(), description, bounds)
    else Box(bounds, contentAlignment = Alignment.Center) {
        Text(if (frame.loading) "正在生成二维码…" else "二维码生成失败", color = Color.DarkGray)
    }
}

@Composable
internal fun rememberQrBitmap(slot: QrSlot, payload: String?, side: Int): QrFrame? {
    val cache = LocalQrImages.current
    if (payload == null) return null
    // A new payload must hide the old code even while the next bitmap is rendering.
    return key(cache, slot, payload, side) {
        val cached = remember { cache?.lookup(slot, payload, side) }
        produceState(QrFrame(cached, cached == null)) {
            if (value.loading) {
                val generated = withContext(Dispatchers.Default) {
                    QrCodeUtils.generateQrBitmap(payload, side)
                }
                if (generated != null) cache?.save(slot, payload, side, generated)
                value = QrFrame(generated, false)
            }
        }.value
    }
}
