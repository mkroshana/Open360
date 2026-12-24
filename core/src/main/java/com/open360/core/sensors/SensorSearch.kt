package com.open360.core.sensors

/**
 * Which saved sensors are being looked for, and when the next search for them may start.
 *
 * Android forgets what kind of address an unpaired sensor has when its Bluetooth restarts. It then
 * takes the address for a public one, and never links to a sensor whose address is a random one
 * until it has seen the sensor's advertisement again. So such a sensor is looked for, each until
 * it has been seen, linked to or removed ([drop]).
 *
 * Android refuses an app's sixth scan in 30 s, and the camera is looked for as well once Bluetooth
 * is back, so a search starts at least [apartMs] after the one before it.
 */
class SensorSearch(private val apartMs: Long) {

    private val sought = mutableSetOf<String>()
    private var lastStartMs: Long? = null

    /** Whether no sensor is left to look for. */
    val isOver: Boolean get() = sought.isEmpty()

    operator fun contains(address: String): Boolean = address in sought

    fun add(address: String) {
        sought += address
    }

    fun drop(address: String) {
        sought -= address
    }

    fun clear() = sought.clear()

    /** How long to wait at [nowMs] before a search may start. */
    fun waitMs(nowMs: Long): Long {
        val last = lastStartMs ?: return 0
        return (last + apartMs - nowMs).coerceAtLeast(0)
    }

    fun onStart(nowMs: Long) {
        lastStartMs = nowMs
    }
}
