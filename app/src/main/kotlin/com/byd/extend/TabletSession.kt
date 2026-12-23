package com.byd.extend

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

// Belongs to the lock session, not to an individual keypad or its 10-second idle timer.
internal data class PinAttempts(val failures: Int = 0, val blockedUntil: Long = 0L) {
    val remaining get() = if (failures < 5) 5 - failures else 3 - (failures - 5) % 3
    private fun pauseAfter(count: Int) = when {
        count <= 5 -> 30
        count <= 8 -> 300
        else -> 1800
    }
    val nextPauseSeconds get() = pauseAfter(failures + 1)
    val currentPauseSeconds get() = pauseAfter(failures)

    fun secondsLeft(now: Long) = ((blockedUntil - now).coerceAtLeast(0L) + 999L) / 1000L

    fun failed(now: Long): PinAttempts {
        if (now < blockedUntil) return this
        return PinAttempts(failures + 1, if (remaining == 1) now + nextPauseSeconds * 1000L else 0L)
    }
}

internal class TabletSession(val until: Long = 0L, private val recovery: String? = null,
    attempts: PinAttempts = PinAttempts()) {
    var attempts by mutableStateOf(attempts)
        private set
    val canRecover get() = recovery != null
    private var sawOff = false

    fun expired(now: Long) = until != 0L && now >= until
    fun endsOnDisconnect() = until == 0L
    fun endsOnPower(known: Boolean, off: Boolean): Boolean {
        if (!known || until != 0L) return false
        if (off) sawOff = true
        return sawOff && !off
    }

    fun canSubmit(byCode: Boolean, now: Long) =
        !expired(now) && if (byCode) canRecover else now >= attempts.blockedUntil

    fun verify(value: String, pin: String, byCode: Boolean, now: Long): Boolean {
        if (!canSubmit(byCode, now)) return false
        val expected = if (byCode) recovery!! else pin
        if (validPin(value) && MessageDigest.isEqual(value.toByteArray(), expected.toByteArray())) return true
        if (!byCode) attempts = attempts.failed(now)
        return false
    }

    companion object {
        fun validPin(pin: String) = pin.length in 4..8 && pin.all { it in '0'..'9' }
        fun validCode(value: String) = value.length == 8 && validPin(value)
        fun newCode(pin: String): String {
            val random = SecureRandom()
            var code: String
            do { code = random.nextInt(100_000_000).toString().padStart(8, '0') } while (code == pin)
            return code
        }

        fun start(now: Long, hours: Int?, code: String?): TabletSession {
            if (hours == null) {
                require(code == null)
                return TabletSession()
            }
            require(hours in 1..24 && code != null && validCode(code))
            return TabletSession(now + hours * 3_600_000L, code)
        }

        // One authenticated record makes recovery (clear session + PIN) a single write.
        fun encode(pin: String, session: TabletSession?): ByteArray {
            require(validPin(pin))
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeUTF(pin)
                val timed = session?.takeIf { it.canRecover }
                out.writeLong(timed?.until ?: 0L)
                if (timed != null) {
                    out.writeUTF(timed.recovery!!)
                    out.writeInt(timed.attempts.failures)
                    out.writeLong(timed.attempts.blockedUntil)
                }
            }
            return bytes.toByteArray()
        }

        fun decode(bytes: ByteArray): Pair<String, TabletSession?> =
            DataInputStream(bytes.inputStream()).use { input ->
                val pin = input.readUTF()
                require(validPin(pin))
                val until = input.readLong()
                pin to if (until == 0L) null else {
                    val code = input.readUTF()
                    require(validCode(code))
                    TabletSession(until, code, PinAttempts(input.readInt(), input.readLong()))
                }
            }
    }
}

// Retain the unfinished prompt across Activity recreation, never in saved state or preferences.
internal class TabletLockPrompt {
    var widget by mutableStateOf(false)
    var sharing = false
    var shareFinished: (() -> Unit)? = null
    var code by mutableStateOf<String?>(null)
        private set

    fun finishShare() {
        val callback = shareFinished
        shareFinished = null
        sharing = false
        callback?.invoke()
    }

    fun prepare(pin: String) {
        if (code == null) code = TabletSession.newCode(pin)
    }

    fun clear() {
        widget = false
        sharing = false
        shareFinished = null
        code = null
    }
}

internal fun tabletLockRefusal(ready: Boolean, active: Boolean, pin: String,
    serviceConnected: Boolean, overlayAllowed: Boolean): Int? = when {
    !ready -> R.string.tablet_storage_error
    active -> R.string.tablet_locked
    !TabletSession.validPin(pin) -> R.string.tablet_no_pin
    !serviceConnected -> R.string.tablet_not_ready
    !overlayAllowed -> R.string.tablet_overlay_denied
    else -> null
}
