package com.fastdrop.transfer.platform

import org.junit.Assert.*
import org.junit.Test

class ForegroundRequestsTest {
    @Test fun idleDoesNotStartAndEarlyCompletionWaitsForPromotion() {
        var starts = 0
        val requests = ForegroundRequests { starts++; true }
        val events = mutableListOf<String?>()
        requests.update(null)
        assertEquals(0, starts)
        repeat(50) {
            requests.update("verify")
            requests.update(null)
        }
        assertEquals(1, starts)
        requests.promoted { events.add(it) }
        assertEquals(listOf<String?>(null), events)
    }

    @Test fun firstUploadSupersedesPendingVerificationAndProgressReusesService() {
        var starts = 0
        val requests = ForegroundRequests { starts++; true }
        val events = mutableListOf<String?>()
        requests.update("verify")
        requests.update(null)
        requests.update("file 1")
        requests.promoted { events.add(it) }
        requests.update("progress")
        requests.update(null)
        requests.update("file 2")
        assertEquals(listOf("file 1", "progress", null, "file 2"), events)
        assertEquals("file 2", requests.message)
        assertEquals(1, starts)
    }

    @Test fun lateDestroyCannotClearNewOwner() {
        var starts = 0
        val requests = ForegroundRequests { starts++; true }
        val first: (String?) -> Unit = {}
        val second: (String?) -> Unit = {}
        requests.update("one")
        requests.promoted(first)
        requests.update(null)
        assertTrue(requests.detach(first))
        requests.update("two")
        assertFalse(requests.detach(first))
        requests.promoted(second)
        assertFalse(requests.detach(first))
        requests.update("standby")
        assertEquals("standby", requests.message)
        assertTrue(requests.detach(second))
        assertEquals(2, starts)
    }

    @Test fun launchOrPromotionFailureDoesNotBlockRetry() {
        var starts = 0
        val requests = ForegroundRequests { ++starts > 1 }
        assertFalse(requests.update("start denied"))
        assertNull(requests.message)
        assertTrue(requests.update("retry"))
        requests.failed()
        assertNull(requests.message)
        assertTrue(requests.update("retry promotion"))
        assertEquals(3, starts)
    }
}
