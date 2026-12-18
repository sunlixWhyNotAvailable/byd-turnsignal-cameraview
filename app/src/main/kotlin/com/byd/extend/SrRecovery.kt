package com.byd.extend

/** On the distance handler. A failed cold attempt cannot recursively retry its own death. */
internal class SrRecovery {
    private var target: Long? = null
    private var attempted = false
    fun demand(id: Long) {
        if (target != id) {
            target = id
            attempted = false
        }
    }
    fun lost(): Boolean {
        if (attempted || target == null) return false
        attempted = true
        return true
    }
    fun presented() { attempted = false }
    fun hidden() { target = null }
    fun replaced() { attempted = true }
}
