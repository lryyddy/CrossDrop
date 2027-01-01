package com.fastdrop.transfer

import com.fastdrop.transfer.protocol.*
import com.fastdrop.transfer.ui.AppPickerState
import com.fastdrop.transfer.ui.isPhoto
import com.fastdrop.transfer.ui.WindowMode
import com.fastdrop.transfer.ui.windowMode
import com.fastdrop.transfer.ui.PaneLayout
import com.fastdrop.transfer.ui.paneLayout
import org.junit.Assert.*
import org.junit.Test

class AdaptiveUiTest {
    @Test fun recognizeQueuedPhotoAndKeepSelectedDevicesDuringConfirmation() {
        val photo = SendableFile("id", "图片.JPEG", 2, "application/octet-stream") { error("must not read") }
        assertTrue(photo.isPhoto)
        assertFalse(photo.copy(name = "not.jpeg.zip").isPhoto)
        assertTrue(photo.copy(name = "no-suffix", mimeType = "image/heif").isPhoto)
        val peer = PeerDevice("a".repeat(64), "Windows", "PC", "Windows", "127.0.0.1", 3333)
        val recipients = listOf(peer, peer.copy(deviceId = "b".repeat(64)))
        val ui = TransferUiState()
        ui.chosen = recipients.map { it.deviceId }.toSet()
        ui.confirmSend.value = SendConfirmation(peer, null, listOf(photo), recipients)
        ui.chosen = null
        assertEquals(2, ui.confirmSend.value!!.recipients.size)
        assertEquals(listOf("id"), ui.confirmSend.value!!.fileIds)
    }

    @Test fun thresholdsUseWindowWidthIncludingFractionalDp() {
        assertEquals(WindowMode.PHONE, windowMode(320f))
        assertEquals(WindowMode.PHONE, windowMode(599.9f))
        assertEquals(WindowMode.MEDIUM, windowMode(600f))
        assertEquals(WindowMode.MEDIUM, windowMode(839.9f))
        assertEquals(WindowMode.EXPANDED, windowMode(840f))
        assertEquals(WindowMode.EXPANDED, windowMode(1440f))
    }

    private fun offer(id: String) = IncomingTransferOffer(
        id, "peer", "PC", "Windows", "192.168.1.33",
        listOf(FileMeta("a","a.jpg",15), FileMeta("b","b.jpg",20)), 0,
        SavePreview(ReceiveTarget()), false, true, { SavePreview(it) }, { _, _ -> }
    )

    @Test fun rebuildingAnOfferRetainsItsOwnSelectionDirectoryAndTrust() {
        val state = TransferUiState()
        val selection = state.selectionFor(offer("first"))!!
        selection.selected.value = setOf("b")
        selection.trust.value = true
        val chosen = SavePreview(ReceiveTarget("content://local/tree/abc","Pictures"))
        selection.alternate = chosen
        val restored = state.selectionFor(offer("first"))!!
        assertSame(selection, restored)
        assertEquals(setOf("b"), restored.selected.value)
        assertSame(chosen, restored.alternate)
        assertTrue(restored.trust.value)
        val next = state.selectionFor(offer("second"))!!
        assertEquals(setOf("a", "b"), next.selected.value)
        assertNull(next.alternate)
        assertFalse(next.trust.value)
        assertNull(state.selectionFor(null))
        assertNotSame(next, state.selectionFor(offer("second")))
    }

    @Test fun draftAndMultiSelectAreIndependentOfPageChanges() {
        val state = TransferUiState()
        state.draft.value = "链接".repeat(30000)
        val picker = AppPickerState()
        state.picker = picker
        picker.query.value = "音乐"
        picker.selectedPackages.addAll(listOf("one","two"))
        repeat(4) { state.tab.value = it }
        assertEquals(60000, state.draft.value.length)
        assertEquals("音乐", state.picker!!.query.value)
        assertEquals(listOf("one","two"), state.picker!!.selectedPackages.toList())
        assertNull(TransferUiState().picker)
    }

    @Test fun finalPaneWidthAndPhysicalHingeOverrideWindowClass() {
        assertEquals(PaneLayout.SINGLE, paneLayout(true, 679f, 400f, 0f, 0f, false, false))
        assertEquals(PaneLayout.DOUBLE, paneLayout(true, 680f, 400f, 0f, 0f, false, false))
        assertEquals(PaneLayout.AFTER, paneLayout(false, 660f, 660f, 120f, 20f, true, true))
        assertEquals(PaneLayout.BEFORE, paneLayout(true, 900f, 480f, 360f, 20f, false, true))
        assertEquals(PaneLayout.ACROSS, paneLayout(false, 660f, 660f, 320f, 20f, true, true))
    }

    @Test fun confirmingOneBatchNeverSendsLaterAdditionsOrTrustsAnotherRequest() {
        val peer = PeerDevice("a","PC","","Windows","127.0.0.1",1234)
        val file = SendableFile("a","test",41,"text/plain") { error("should not read") }
        val b = file.copy(id="b")
        val queue = mutableListOf(file, b)
        val snapshot = SendConfirmation(peer, null, queue)
        snapshot.rememberDevice = true
        queue.reverse()
        queue.add(file.copy(id="c"))
        assertEquals(listOf(file, b), confirmedFiles(queue, snapshot.fileIds))
        assertEquals(82L, snapshot.bytes)
        queue.remove(b)
        assertNull(confirmedFiles(queue, snapshot.fileIds))
        assertFalse(SendConfirmation(peer, null, queue).rememberDevice)
    }

    @Test fun onlyAnUnattendedRequestWithoutForegroundServiceNeedsAnAlert() {
        val p = StandbyPolicy()
        assertEquals(StandbyPolicy.Decision(true,false,true), p.evaluate(0,false,false,10,false,true))
        assertEquals(StandbyPolicy.Decision(true,false), p.evaluate(1,true,false,10,false,true))
        assertEquals(StandbyPolicy.Decision(true,true), p.evaluate(2,false,false,10,true,true))
        assertEquals(StandbyPolicy.Decision(true,true), p.evaluate(3,false,true,10,false,true))
        assertEquals(StandbyPolicy.Decision(true,false), p.evaluate(4,false,false,10,false,false))
        assertFalse(p.evaluate(60_005,false,false,10,false,false).listen)
    }

    @Test fun verificationIndicatorsAreThrottledAndClearedEvenOnFailure() {
        var now = 0L
        val tracker = VerificationTracker { now }
        assertThrows(java.io.IOException::class.java) {
            tracker.track<Unit>("a", 100) { progress ->
                now = 100_000_000
                progress(5)
                assertNull(tracker.progress.value)
                now = 1_000_000_000
                progress(25)
                assertEquals(VerificationProgress(25,100,3), tracker.progress.value)
                throw java.io.IOException()
            }
        }
        assertNull(tracker.progress.value)
    }

    @Test fun incrementalProgressMatchesFullBatchIncludingCompletedItems() {
        val uploading = TransferRecord("a","session","a","text/plain","PC",TransferDirection.SEND,
            100,12,5,TransferStatus.TRANSFERRING)
        val completed = uploading.copy(id="b",transferredBytes=100,status=TransferStatus.COMPLETED)
        val history = completed.copy(id="c",sessionId="earlier")
        val initial = TransferSummary.from(listOf(history,completed,uploading))
        assertEquals(200L,initial.total)
        val update = uploading.copy(transferredBytes=33,speedBytesPerSec=7)
        assertEquals(TransferSummary.from(listOf(history,completed,update)), initial.progress(uploading,update))
    }
}
