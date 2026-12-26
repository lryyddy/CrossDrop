package com.fastdrop.transfer.platform

import com.fastdrop.transfer.protocol.*
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Color
import com.fastdrop.transfer.protocol.QrDirectPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object QrCodeUtils {
    private const val PREFIX = "FASTDROP:"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encodeDirectPayload(payload: QrDirectPayload): String {
        return PREFIX + json.encodeToString(payload)
    }

    fun decodeDirectPayload(raw: String): QrDirectPayload? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(PREFIX) || trimmed.length > 4096) return null
        val body = if (trimmed.startsWith(PREFIX)) trimmed.removePrefix(PREFIX) else trimmed
        return runCatching { json.decodeFromString<QrDirectPayload>(body) }.getOrNull()?.takeIf {
            NetworkUtils.allowed(it.ip) && it.port in 1..65535 && it.deviceName.length <= 80 &&
                (it.pin.isEmpty() || it.pin.isPin()) && (it.kind == "LAN_DIRECT" ||
                (it.kind == "HOTSPOT_DIRECT" && it.ssid.toByteArray().size in 1..32 &&
                    it.password.length in 8..63 && it.password.all { c -> c.code in 32..126 } &&
                    it.security in setOf("WPA2", "WPA3") && it.token.isId()))
        }
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
        if (content.isBlank()) return null
        return runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 1
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val offset = y * w
                for (x in 0 until w) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            createBitmap(w, h).apply {
                setPixels(pixels, 0, w, 0, 0, w, h)
            }
        }.getOrNull()
    }
}
