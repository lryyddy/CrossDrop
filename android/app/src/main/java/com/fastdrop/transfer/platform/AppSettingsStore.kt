package com.fastdrop.transfer.platform

import androidx.core.content.edit
import android.content.Context
import com.fastdrop.transfer.protocol.ReceiveTarget
import com.fastdrop.transfer.protocol.TransferPersistenceStore
import com.fastdrop.transfer.protocol.TransferRecord
import com.fastdrop.transfer.protocol.TrustedDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import android.util.AtomicFile

data class AppSettings(
    val receiveTree: String = "",
    val receiveLabel: String = "Download/极速互传",
    val askDestination: Boolean = false,
    val saveMediaToGallery: Boolean = true,
    val autoClearQueueOnSend: Boolean = false,
    val keepScreenOnDuringTransfer: Boolean = false,
    val vibrateOnComplete: Boolean = true,
    val standbyEnabled: Boolean = false,
    val standbyMinutes: Int = 10,
    val manualOnly: Boolean = false,
    val privateMode: Boolean = false
) {
    val destination get() = ReceiveTarget(receiveTree,receiveLabel,saveMediaToGallery)
}

/**
 * Manages persisted user settings, transfer history JSON, and trusted devices JSON.
 */
class AppSettingsStore(context: Context) : TransferPersistenceStore {

    private val prefs = context.getSharedPreferences("fastdrop_prefs", Context.MODE_PRIVATE)
    private val historyFile = File(context.filesDir, "transfer_history.json")
    private val trustedFile = File(context.filesDir, "trusted_devices_v3.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun readSettings(): AppSettings = AppSettings(
        receiveTree = prefs.getString("receive_tree",null).orEmpty(),
        receiveLabel = prefs.getString("receive_label",null) ?: "Download/极速互传",
        askDestination = prefs.getBoolean("ask_destination",false),
        saveMediaToGallery = prefs.getBoolean(KEY_SAVE_MEDIA_GALLERY, true),
        autoClearQueueOnSend = prefs.getBoolean(KEY_AUTO_CLEAR_QUEUE, false),
        keepScreenOnDuringTransfer = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false),
        vibrateOnComplete = prefs.getBoolean(KEY_VIBRATE_COMPLETE, true),
        standbyEnabled = prefs.getBoolean("standby_enabled",false),
        standbyMinutes = prefs.getInt("standby_minutes",10),
        manualOnly = prefs.getBoolean(KEY_AUTO_ACCEPT, false),
        privateMode = prefs.getBoolean("private_mode", false)
    )

    @Synchronized fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit {
            putString("receive_tree",next.receiveTree)
            putString("receive_label",next.receiveLabel)
            putBoolean("ask_destination",next.askDestination)
            putBoolean(KEY_SAVE_MEDIA_GALLERY, next.saveMediaToGallery)
            putBoolean(KEY_AUTO_CLEAR_QUEUE, next.autoClearQueueOnSend)
            putBoolean(KEY_KEEP_SCREEN_ON, next.keepScreenOnDuringTransfer)
            putBoolean(KEY_VIBRATE_COMPLETE, next.vibrateOnComplete)
            putBoolean("standby_enabled",next.standbyEnabled)
            putInt("standby_minutes",next.standbyMinutes)
            putBoolean(KEY_AUTO_ACCEPT, next.manualOnly)
            putBoolean("private_mode", next.privateMode)
        }
    }

    override fun loadRecords(): List<TransferRecord> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<TransferRecord>>(AtomicFile(historyFile).readFully().toString(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    override fun saveRecords(records: List<TransferRecord>) {
        atomicWrite(historyFile, json.encodeToString(records))
    }

    override fun loadTrustedDevices(): List<TrustedDevice> {
        if (!trustedFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<TrustedDevice>>(AtomicFile(trustedFile).readFully().toString(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    override fun saveTrustedDevices(devices: List<TrustedDevice>) {
        atomicWrite(trustedFile, json.encodeToString(devices))
    }

    private fun atomicWrite(file: File, content: String) {
        val f = AtomicFile(file)
        val stream = f.startWrite()
        try {
            stream.write(content.toByteArray())
            f.finishWrite(stream)
        } catch (e: Exception) {
            f.failWrite(stream)
            throw e
        }
    }

    companion object {
        private const val KEY_SAVE_MEDIA_GALLERY = "save_media_to_gallery"
        private const val KEY_AUTO_CLEAR_QUEUE = "auto_clear_queue_on_send"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on_during_transfer"
        private const val KEY_VIBRATE_COMPLETE = "vibrate_on_complete"
        private const val KEY_AUTO_ACCEPT = "confirm_trusted"
    }
}
