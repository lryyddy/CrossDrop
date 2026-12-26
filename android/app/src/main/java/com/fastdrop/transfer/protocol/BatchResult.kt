package com.fastdrop.transfer.protocol

// A work item has one terminal outcome, even if it is removed from UI history
// while another worker is running. Count these only after both workers exit.
internal data class ItemOutcome(val state: TransferStatus, val message: String? = null)

internal data class BatchResult(val completed: Int, val message: String)

internal fun summarizeBatch(name: String, sending: Boolean, outcomes: List<ItemOutcome>,
                            declined: Int = 0, beforeTransferError: String? = null): BatchResult {
    if (outcomes.isEmpty() && beforeTransferError != null)
        return BatchResult(0, beforeTransferError)
    val total = outcomes.size + declined
    val counts = outcomes.groupingBy { it.state }.eachCount()
    val ok = counts[TransferStatus.COMPLETED] ?: 0
    val skipped = declined + (counts[TransferStatus.SKIPPED] ?: 0)
    val paused = counts[TransferStatus.PAUSED] ?: 0
    val cancelled = counts[TransferStatus.CANCELLED] ?: 0
    val failed = counts[TransferStatus.FAILED] ?: 0
    if (ok == total && total > 0) {
        val action = if (sending) "发送" else "接收"
        return BatchResult(ok,"已成功$action $ok 个文件")
    }
    val message = buildString {
        append("$name · 成功 $ok / $total")
        if (skipped > 0) append(" · 跳过 $skipped")
        if (paused > 0) append(" · 暂停 $paused")
        if (cancelled > 0) append(" · 取消 $cancelled")
        if (failed > 0) {
            append(" · 失败 $failed")
            val reasons = outcomes.asSequence().filter { it.state == TransferStatus.FAILED }
                .mapNotNull { it.message?.trim()?.takeIf(String::isNotBlank) }
                .distinct().take(2).map { it.take(60) }.toList()
            if (reasons.isNotEmpty()) append("\n").append(reasons.joinToString("、"))
        }
        if (paused > 0 && failed == 0) append("\n可在接收页继续")
    }
    return BatchResult(ok,message)
}

// Only a retry created by a previously accepted selection can use this path.
// The token and full peer pin are never reconstructed from the visible device code.
internal data class DirectRetry(
    val token: String,
    val pin: String,
    val manifest: Map<String, FileMeta>,
    val rowsByFile: Map<String, String>,
    val target: ReceiveTarget = ReceiveTarget()
) {
    val rowIds = rowsByFile.values.toSet()
    fun unchanged(session: String, current: DirectManifest): Boolean =
        token == session && pin == current.deviceId && manifest.size == current.files.size &&
            current.files.all { manifest[it.id] == it }
}
