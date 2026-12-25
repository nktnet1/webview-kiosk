package uk.nktnet.webviewkiosk.managers

/** Session intervals use a monotonic clock that includes time spent asleep. */
internal class AuthenticationSession(private val now: () -> Long) {
    private var generation = 0L
    private var lastAuthenticatedAt: Long? = null
    private var externalActivityStartedAt: Long? = null
    private var externalActivityWindowMs = 0L
    private var externalActivityRoundTrip = false

    fun isValid(): Boolean = remainingMillis() > 0

    @Synchronized fun remainingMillis(): Long = remainingAt(now())

    private fun remainingAt(time: Long): Long {
        fun remaining(start: Long?, duration: Long): Long =
            if (start != null && time >= start) {
                (duration - (time - start)).coerceAtLeast(0)
            } else {
                0
            }

        return maxOf(
            remaining(lastAuthenticatedAt, AUTH_TIMEOUT_MS),
            remaining(externalActivityStartedAt, externalActivityWindowMs),
        )
    }

    @Synchronized
    fun authenticate() {
        generation++
        lastAuthenticatedAt = now()
        clearExternalActivityWindow()
    }

    /** An approval belongs to this authentication, not to a later session. */
    @Synchronized
    fun captureApproval(): (() -> Boolean)? {
        if (!isValid()) {
            return null
        }
        val approvedGeneration = generation
        return {
            synchronized(this) {
                generation == approvedGeneration && isValid()
            }
        }
    }

    @Synchronized
    fun refreshIfValid(): Boolean {
        val time = now()
        val valid = remainingAt(time) > 0
        if (valid) {
            lastAuthenticatedAt = time
        }
        clearExternalActivityWindow()
        return valid
    }

    @Synchronized
    fun reset(preserveExternalActivitySession: Boolean = false) {
        val preserveWindow =
            preserveExternalActivitySession && externalActivityRoundTrip && isValid()
        generation++
        lastAuthenticatedAt = null
        if (!preserveWindow) {
            clearExternalActivityWindow()
        }
        externalActivityRoundTrip = false
    }

    @Synchronized
    fun preserveForExternalActivity(durationMs: Long) {
        val time = now()
        if (durationMs <= 0 || remainingAt(time) == 0L) {
            return
        }
        externalActivityStartedAt = time
        externalActivityWindowMs = durationMs
        externalActivityRoundTrip = true
    }

    private fun clearExternalActivityWindow() {
        externalActivityStartedAt = null
        externalActivityWindowMs = 0L
        externalActivityRoundTrip = false
    }

    private companion object {
        const val AUTH_TIMEOUT_MS = 5 * 60 * 1000L
    }
}
