package app.passage.core.security

/**
 * Decides whether the app stayed in the background long enough to lock. [clock] must keep running
 * during deep sleep (`SystemClock.elapsedRealtime`), unlike the clock of `Handler.postDelayed`.
 */
class AutoLockTimer(private val delayMs: Long, private val clock: () -> Long) {

    private var backgroundedAt: Long? = null

    /** Keeps the earliest time: an activity recreated in the background stops a second time. */
    @Synchronized
    fun onBackground() {
        if (backgroundedAt == null) backgroundedAt = clock()
    }

    /** Returns true when the deadline passed while in the background, and stops counting. */
    @Synchronized
    fun onForeground(): Boolean {
        val expired = isExpired()
        backgroundedAt = null
        return expired
    }

    /** Always false in the foreground. */
    @Synchronized
    fun isExpired(): Boolean = backgroundedAt?.let { clock() - it >= delayMs } ?: false
}
