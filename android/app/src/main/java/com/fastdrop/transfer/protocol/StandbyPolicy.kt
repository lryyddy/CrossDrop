package com.fastdrop.transfer.protocol

/** Evaluated by one worker, using elapsed time rather than the wall clock. */
class StandbyPolicy {
    data class Decision(val listen: Boolean, val notify: Boolean, val offerAlert: Boolean = false)
    private var idleSince: Long? = null
    var nextCheckMs: Long? = null
        private set

    fun evaluate(now: Long, visible: Boolean, enabled: Boolean, minutes: Int,
                 active: Boolean, waiting: Boolean = false): Decision {
        if (visible || active || waiting) idleSince = null
        else if (idleSince == null) idleSince = now
        val elapsed = now - (idleSince ?: now)
        val standby = enabled && (minutes == 0 || elapsed < minutes * 60_000L)
        // An event restarts evaluation when foreground, transfer or settings change.
        val until = maxOf(60_000L, if (enabled) minutes * 60_000L else 0L)
        nextCheckMs = (until - elapsed).takeIf {
            idleSince != null && !(enabled && minutes == 0) && it > 0
        }
        // A picker or a quick trip to another app must not tear down discovery.
        return Decision(visible || active || waiting || standby || elapsed < 60_000L,
            active || standby, waiting && !visible && !active && !standby)
    }
}
