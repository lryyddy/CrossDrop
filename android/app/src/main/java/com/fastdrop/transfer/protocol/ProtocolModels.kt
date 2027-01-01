package com.fastdrop.transfer.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

const val DEFAULT_HTTP_PORT = 53317
const val DISCOVERY_UDP_PORT = 53318
const val PROTOCOL_VERSION = 3
const val UPGRADE = "双方传输协议不兼容，请将两台设备上的极速互传更新至最新版本"
private const val UPGRADE_SHORT = "版本不兼容，请更新"
const val MAX_FILES = 2000
const val MAX_CONTROL = 2 * 1024 * 1024
const val MAX_TEXT = 128 * 1024
const val MIME = "application/octet-stream"
const val RESERVE = 16L * 1024 * 1024
const val PART_TTL = 24 * 3600_000L

@Serializable
data class DeviceAnnouncement(
    val type: String = "HELLO", val deviceId: String, val deviceName: String, val brand: String,
    val platform: String = "Android", val port: Int = DEFAULT_HTTP_PORT, val protocolVersion: Int = PROTOCOL_VERSION, val streaming: Boolean = false
)
data class PeerDevice(
    val deviceId: String, val deviceName: String, val brand: String, val platform: String,
    val ip: String, val port: Int, val lastSeenAt: Long = System.currentTimeMillis(),
    val protocolVersion: Int = PROTOCOL_VERSION, val manual: Boolean = false, val streaming: Boolean = false, val verifiedByQr: Boolean = false
)
fun PeerDevice.displayNameWithCompatibility() =
    if (protocolVersion == PROTOCOL_VERSION) deviceName else "$deviceName · $UPGRADE_SHORT"

@Serializable
data class TrustedDevice(val deviceId: String, val deviceName: String, val brand: String, val addedAt: Long = System.currentTimeMillis(), val autoReceive: Boolean = true)

@Serializable
data class FileMeta(
    val id: String, val name: String, val size: Long, val mimeType: String = MIME,
    val folder: String = "", val digest: String = "", val source: String = ""
) {
    val path get() = if (folder.isEmpty()) name else "$folder/$name"
}
@Serializable
data class PrepareRequest(
    val senderId: String, val senderName: String, val senderBrand: String, val files: List<FileMeta>,
    val textBytes: Int = 0, val batch: String = randomId()
)
@Serializable
data class PrepareResponse(
    val accepted: Boolean, val sessionId: String = "", val message: String = "",
    val offsets: Map<String,Long> = emptyMap(), val completed: Set<String> = emptySet(), val parallel: Boolean = false
)
@Serializable
data class Receipt(val bytes: Long, val digest: String)
@Serializable
data class DirectManifest(val deviceId: String, val deviceName: String, val brand: String, val files: List<FileMeta>, val parallel: Boolean = false)
@Serializable
data class QrDirectPayload(
    val kind: String = "HOTSPOT_DIRECT", val ssid: String = "", val password: String = "",
    val ip: String, val port: Int = DEFAULT_HTTP_PORT, val token: String = "", val deviceName: String,
    val fileCount: Int = 0, val pin: String = "", val streaming: Boolean = false, val security: String = "WPA2"
)
data class SendableFile(
    val id: String, val name: String, val size: Long, val mimeType: String,
    val sourceLabel: String = "", val warningNote: String? = null,
    val folder: String = "", val sourceKey: String = id, val dispose: () -> Unit = {},
    val revision: Long = 0, val openAt: ((Long) -> InputStream)? = null,
    val sample: String = "",
    val previewUri: String? = null,
    val checkSource: () -> Boolean = { true },
    val openStream: () -> InputStream
) {
    val path get() = if (folder.isEmpty()) name else "$folder/$name"
    fun toMeta() = FileMeta(id, name, size, mimeType.cleanMime(), folder)
    fun streamingMeta() = toMeta().copy(source = ("$sourceKey|${if (revision > 0) revision.toString() else sample.ifBlank { id }}|$size").toByteArray().sha()).also { it.validate() }
}
interface SavedFileHandle {
    val displayPath: String
    val savedUriString: String?
    val outputStream: OutputStream
    fun commit()
    fun abort()
}
interface PlatformFileSink {
    fun defaultTarget(): ReceiveTarget = ReceiveTarget()
    fun askTarget(): Boolean = false
    fun route(target: ReceiveTarget, meta: FileMeta) = target.route(meta.folder,meta.mimeType)
    fun space(target: ReceiveTarget): VolumeSpace = VolumeSpace(LOCAL_VOLUME,freeBytes())
    fun createAt(target: ReceiveTarget, meta: FileMeta) =
        createIncomingFile(meta.name,meta.mimeType.cleanMime(),meta.size,meta.folder)
    fun createIncomingFile(fileName: String, mimeType: String, expectedSize: Long, folder: String = ""): SavedFileHandle
    fun reopen(meta: FileMeta, uri: String, position: Long): SavedFileHandle? = null
    fun canResume(uri: String, position: Long): Boolean = false
    fun verifyPending(uri: String, position: Long, boundary: String): Boolean = false
    fun discardPending(uri: String) {}
    fun publishedExists(uri: String, length: Long): Boolean = false
    /** Read a previously saved file only during recovery or receipt reconciliation. */
    fun readSaved(uri: String): InputStream
    fun versionOf(uri: String): String? = null
    fun savedLength(uri: String): Long? = null
    fun legacyRoute(uri: String): String? = null
    fun freeBytes(): Long
    val stagingDir: java.io.File
}
interface TransferPersistenceStore {
    fun loadRecords(): List<TransferRecord>
    fun saveRecords(records: List<TransferRecord>)
    fun loadTrustedDevices(): List<TrustedDevice>
    fun saveTrustedDevices(devices: List<TrustedDevice>)
}

@Serializable
enum class TransferDirection {
    SEND,
    RECEIVE
}

@Serializable
enum class TransferStatus {
    PENDING,
    TRANSFERRING,
    COMPLETED,
    FAILED,
    CANCELLED,
    PAUSED,
    SKIPPED
}

@Serializable
data class TransferRecord(
    val id: String,
    val sessionId: String,
    val fileName: String,
    val mimeType: String,
    val peerName: String,
    val direction: TransferDirection,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val status: TransferStatus = TransferStatus.PENDING,
    val savedUriString: String? = null,
    val savedDisplayPath: String? = null,
    val textContent: String? = null,
    val batchSize: Int = 1,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val sourceUri: String? = null,
    @Transient val sendGroup: String? = null,
    @Transient val canPause: Boolean = false,
    @Transient
    val canRetry: Boolean = false,
    @Transient val retrying: Boolean = false
) {
    val isTextMessage: Boolean
        get() = textContent != null

    val progress: Float
        get() = if (totalBytes <= 0L) {
            if (status == TransferStatus.COMPLETED) 1f else 0f
        } else {
            (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        }
}

val TransferRecord.active get() = status == TransferStatus.PENDING || status == TransferStatus.TRANSFERRING
data class IncomingTransferOffer(
    val offerId: String, val senderId: String, val senderName: String, val senderBrand: String,
    val senderIp: String, val files: List<FileMeta>, val textBytes: Int,
    val preview: SavePreview, val browser: Boolean, val askLocation: Boolean,
    val inspect: (ReceiveTarget) -> SavePreview,
    private val answer: (ReceiveChoice?, Boolean) -> Unit
) {
    fun onDecision(ids: Set<String>?, trust: Boolean, target: ReceiveTarget = preview.target,
                   autoReceive: Boolean = trust) =
        answer(ids?.let { ReceiveChoice(it,target,trust && autoReceive) },trust)
    val isTextOffer get() = textBytes > 0
}
fun String.shortPin(): String = if (isPin()) java.math.BigInteger(this,16)
    .mod(java.math.BigInteger.valueOf(1_000_000L)).toString().padStart(6,'0').chunked(3).joinToString(" ") else "待验证"
fun randomId() = java.util.UUID.randomUUID().toString().replace("-", "")
fun extractFirstUrl(text: String): String? {
    val regex = Regex("""https?://[^\s\u4e00-\u9fa5<>"]+""")
    return regex.find(text)?.value?.trimEnd('.', ',', ';', ')', ']', '}', '！', '。', '，')
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 KB/s"
    return "${formatBytes(bytesPerSec)}/s"
}
