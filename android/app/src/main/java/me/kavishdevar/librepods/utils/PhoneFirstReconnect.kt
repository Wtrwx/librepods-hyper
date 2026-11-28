package me.kavishdevar.librepods.utils

internal const val PHONE_FIRST_RECONNECT_PREF = "phone_first_reconnect"

/** One bounded reconnect window per case-opening session, regardless of remote ownership. */
internal class PhoneFirstReconnect {
    @Volatile private var deadline = 0L
    private var attempts = 0
    private var nextAttempt = 0L
    var mediaConnected = false

    fun opened(now: Long) {
        deadline = now + 5_000L
        attempts = 0
        nextAttempt = now
        mediaConnected = false
    }

    fun stop() {
        deadline = 0L
    }

    fun deadlineMs(): Long = deadline

    fun isActive(now: Long): Boolean = deadline != 0L && now < deadline

    fun shouldAttempt(
        now: Long,
        enabled: Boolean,
        controlConnected: Boolean,
        lidOpen: Boolean,
        wearing: Boolean,
        bothCharging: Boolean
    ): Boolean {
        if (!enabled || (controlConnected && mediaConnected) || (!lidOpen && bothCharging && !wearing)) {
            stop()
            return false
        }
        if (!isActive(now) || attempts >= 2 || now < nextAttempt || (!lidOpen && !wearing)) return false
        attempts++
        nextAttempt = now + 2_200L
        return true
    }
}
