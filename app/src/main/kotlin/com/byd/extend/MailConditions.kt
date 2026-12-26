package com.byd.extend

/** Main-thread state, also consulted between pages on the network executor. */
internal class MailConditions {
    @Volatile var running = false
    @Volatile var display = false
    val exchange get() = running && display
    private var request = -1
    val reverse get() = request != 0

    // Wait for retained state on attach. A late stop must not dismiss a newer session.
    fun reverseEvent(kind: String, id: Int): Boolean {
        val previous = reverse
        when (kind) {
            "detached" -> request = -1
            "reverse_camera_state" -> request = id
            "reverse_camera_start" -> if (id > 0) request = id
            "reverse_camera_stopped" -> if (id > 0 && id == request) request = 0
        }
        return previous != reverse
    }

    fun canShow(guide: Boolean, locked: Boolean) = exchange && !reverse && !guide && !locked
}

internal data class MailBannerPresentationAttempt(
    val resultId: Long,
    val number: Int,
    val identity: Long
)

internal data class MailBannerPresentationRetry(
    val attempt: MailBannerPresentationAttempt,
    val delayMs: Long
)

/** Fences presentation retries independently from the stored unread messages. */
internal class MailBannerRetryPolicy {
    private var identity = 0L
    private var current: MailBannerPresentationAttempt? = null
    private var attachedIdentity = 0L

    fun begin(resultId: Long): MailBannerPresentationAttempt =
        MailBannerPresentationAttempt(resultId, 1, ++identity).also {
            current = it
            attachedIdentity = 0L
        }

    fun isCurrent(attempt: MailBannerPresentationAttempt): Boolean = current == attempt

    fun isAttached(attempt: MailBannerPresentationAttempt): Boolean =
        isCurrent(attempt) && attachedIdentity == attempt.identity

    fun attached(attempt: MailBannerPresentationAttempt): Boolean {
        if (!isCurrent(attempt)) return false
        attachedIdentity = attempt.identity
        return true
    }

    fun technicalFailure(attempt: MailBannerPresentationAttempt): MailBannerPresentationRetry? {
        if (!isCurrent(attempt) || isAttached(attempt)) return null
        if (attempt.number >= MAX_ATTEMPTS) {
            current = null
            return null
        }
        val next = attempt.copy(number = attempt.number + 1, identity = ++identity)
        current = next
        return MailBannerPresentationRetry(next, if (attempt.number == 1) FIRST_RETRY_MS else SECOND_RETRY_MS)
    }

    fun cancel(resultId: Long): Boolean {
        if (current?.resultId != resultId) return false
        current = null
        attachedIdentity = 0L
        return true
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val FIRST_RETRY_MS = 1_000L
        const val SECOND_RETRY_MS = 3_000L
    }
}
