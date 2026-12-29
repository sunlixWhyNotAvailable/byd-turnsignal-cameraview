package com.byd.extend

import com.byd.extend.sr.SrWire

/** One monotonic deadline for the first presentation, including a cold retry. */
internal class SrStartup(val started: Long) {
    val deadline = started + SrWire.START_MS
    fun publisherDeadline(now: Long) = minOf(deadline, now + 15_000L)
    fun serviceDeadline(now: Long) = minOf(deadline, now + 7_000L)
    fun remaining(now: Long) = (deadline - now).coerceAtLeast(0)
}

/** On the distance handler. A failed cold attempt cannot recursively retry its own death. */
internal class SrRecovery {
    private var target: Long? = null
    private var attempted = false
    private var startup: SrStartup? = null
    fun begin(now: Long) = startup ?: SrStartup(now).also { startup = it }
    fun demand(id: Long) {
        if (target != id) {
            target = id
            attempted = false
            startup = null
        }
    }
    fun lost(retryAt: Long): Boolean {
        if (attempted || target == null || startup?.remaining(retryAt) == 0L) return false
        attempted = true
        return true
    }
    fun presented() { attempted = false; startup = null }
    fun hidden() { target = null; startup = null }
    fun replaced() { attempted = true; startup = null }
}
