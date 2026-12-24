package com.open360.core.gps

/**
 * A recording's GPS records on their way to the camera, which keeps every record it gets in the
 * order it gets them: one that is lost leaves a gap in the clip's GPS, and one sent twice is in it
 * twice. So a record stays here until the write it went out in is confirmed by the camera's
 * Bluetooth.
 */
class GpsSendQueue(private val maxWaiting: Int) {

    private val waiting = ArrayDeque<ByteArray>()

    // In the write under way
    private var writing: List<ByteArray> = emptyList()

    // In a write that was not confirmed in time. It still gets there as long as the link holds
    private var unconfirmed: List<ByteArray> = emptyList()

    /** How many records are waiting to be written. */
    val size: Int
        @Synchronized get() = waiting.size

    /** Adds a record after the others. False when too many were waiting and the oldest was dropped. */
    @Synchronized
    fun add(record: ByteArray): Boolean {
        waiting.addLast(record)
        if (waiting.size <= maxWaiting) return true
        waiting.removeFirst()
        return false
    }

    /** Takes up to [max] records to write, oldest first. What became of them is to be told below. */
    @Synchronized
    fun take(max: Int): List<ByteArray> {
        writing = List(minOf(max, waiting.size)) { waiting.removeFirst() }
        return writing
    }

    /**
     * The write is confirmed, and so is one before it that was not in time: the phone's Bluetooth
     * takes the next only then.
     */
    @Synchronized
    fun onConfirmed() {
        writing = emptyList()
        unconfirmed = emptyList()
    }

    /** The write went out, but was not confirmed in time. */
    @Synchronized
    fun onUnconfirmed() {
        if (writing.isEmpty()) return
        unconfirmed = writing
        writing = emptyList()
    }

    /** The write did not go out: its records wait again, in front of the others. */
    @Synchronized
    fun onNotSent() {
        waiting.addAll(0, writing)
        writing = emptyList()
    }

    /** The link has ended: the records it had not confirmed go out first on the next one. */
    @Synchronized
    fun onLinkEnded() {
        waiting.addAll(0, unconfirmed + writing)
        writing = emptyList()
        unconfirmed = emptyList()
    }

    @Synchronized
    fun clear() {
        waiting.clear()
        writing = emptyList()
        unconfirmed = emptyList()
    }
}
