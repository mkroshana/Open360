package com.open360.core.sensors

/**
 * Decides what to do when a sports sensor's Bluetooth link ends.
 *
 * Android 13 and later refuses to wait in the background (autoConnect) for an unpaired device
 * whose address is a resolvable private one, answering with status [GATT_ILLEGAL_PARAMETER] (135)
 * at once. A direct link is allowed instead, once until a reading arrives; if it does not come up
 * or drops without ever sending, the sensor is left unlinked for the user's Reconnect.
 *
 * A waiting link that ends without having come up for any other reason is asked for again after a
 * pause rather than at once, so a repeated failure cannot spin.
 */
object SensorLinkPolicy {

    /** GATT_ILLEGAL_PARAMETER (0x87): Android refuses a background link to an unpaired private address. */
    const val GATT_ILLEGAL_PARAMETER = 135

    /** Pause before asking to wait again after a waiting link ended without coming up. */
    const val RETRY_WAIT_MS = 10_000L

    enum class Action {
        /** Keep waiting on the same link at once. */
        WAIT_AGAIN,
        /** Keep waiting on the same link after [RETRY_WAIT_MS]. */
        WAIT_LATER,
        /** Close this direct link and open a waiting one in its place. */
        OPEN_WAITING,
        /** Close this refused waiting link and open a direct one in its place. */
        OPEN_DIRECT,
        /** Close this link and leave the sensor unlinked. */
        STOP
    }

    /**
     * @param direct whether the link that ended was opened directly (autoConnect = false)
     * @param wasUp whether the link had reached connected before ending
     * @param status GATT status passed to onConnectionStateChange
     * @param canTryDirect whether an automatic direct link is allowed for this sensor
     */
    fun onDisconnected(direct: Boolean, wasUp: Boolean, status: Int, canTryDirect: Boolean): Action {
        if (direct) return Action.OPEN_WAITING
        if (wasUp) return Action.WAIT_AGAIN
        if (status == GATT_ILLEGAL_PARAMETER) {
            return if (canTryDirect) Action.OPEN_DIRECT else Action.STOP
        }
        return Action.WAIT_LATER
    }
}
