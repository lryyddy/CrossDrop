package com.fastdrop.transfer.platform

/**
 * Main-thread only. A successful startForegroundService must be followed by
 * startForeground even if work has finished before Android creates the service.
 * Null means idle. Only a promoted service can act on an idle request.
 */
internal class ForegroundRequests(private val start: () -> Boolean) {
    private var starting = false
    private var owner: ((String?) -> Unit)? = null
    var message: String? = null
        private set

    fun update(text: String?): Boolean {
        message = text
        owner?.let {
            it(text)
            return true
        }
        if (starting || text == null) return true
        starting = true
        if (start()) return true
        failed()
        return false
    }

    fun promoted(listener: (String?) -> Unit) {
        starting = false
        owner = listener
        listener(message)
    }

    fun failed() {
        starting = false
        message = null
    }

    // A late onDestroy from the previous instance must not clear a newer request.
    fun detach(listener: (String?) -> Unit): Boolean {
        if (owner !== listener) return false
        owner = null
        message = null
        return true
    }
}
