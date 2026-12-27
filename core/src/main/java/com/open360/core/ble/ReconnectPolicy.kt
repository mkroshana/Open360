package com.open360.core.ble

/**
 * Decides whether a link that has ended is opened again by itself.
 *
 * A link asked for in the app, or opened again after the phone's Bluetooth was off, is tried for
 * a time if it ends before the camera has answered on it, however often that happens
 * ([keepTryingUntil]): a camera that had another link a moment ago turns new ones away for some
 * seconds.
 *
 * Once the camera has answered, a link that drops within [earlyDropMs] of that is opened again,
 * and so is one opened again that fails before the camera answers, at most [maxInARow] times in a
 * row. A link that held past [earlyDropMs] is left as it is, and makes these available again.
 */
class ReconnectPolicy(private val earlyDropMs: Long, private val maxInARow: Int) {

    enum class Action {
        STAY_DISCONNECTED,
        RECONNECT,
        // The link would be opened again, but its time is up or the reconnections in a row are used up
        GIVE_UP
    }

    private var left = maxInARow

    // Until when a link the camera has not answered on is tried again, null when that is counted instead
    private var keepTryingUntilMs: Long? = null

    /** Reconnections still allowed before giving up, null while a link is tried for a time instead. */
    val reconnectsLeft: Int?
        @Synchronized get() = if (keepTryingUntilMs == null) left else null

    /** Starts over, with a link that ends before the camera has answered tried again until [untilMs]. */
    @Synchronized
    fun keepTryingUntil(untilMs: Long) {
        left = maxInARow
        keepTryingUntilMs = untilMs
    }

    /** @param answeredAtMs when the camera first answered on the link that has ended, null if it never did */
    @Synchronized
    fun onDrop(nowMs: Long, answeredAtMs: Long?): Action {
        val until = keepTryingUntilMs
        if (answeredAtMs == null && until != null) return if (nowMs < until) Action.RECONNECT else Action.GIVE_UP
        keepTryingUntilMs = null
        if (answeredAtMs != null && nowMs - answeredAtMs >= earlyDropMs) {
            left = maxInARow
            return Action.STAY_DISCONNECTED
        }
        if (left <= 0) return Action.GIVE_UP
        left--
        return Action.RECONNECT
    }
}
