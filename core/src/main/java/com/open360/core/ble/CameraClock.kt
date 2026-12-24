package com.open360.core.ble

/**
 * The GO 3S's own clock, and what Insta360 Studio does with it.
 *
 * A clip's `first_gps_timestamp` is the later of its first GPS record's time and the camera's
 * clock reading taken a little before the first frame, and Studio shows at each video moment the
 * record whose time is that plus the video time. It goes by the records' own times, leaves out
 * void ones and fills in between the rest (Studio 6.0.8, 2026-12-24). So once the stream starts
 * before the first frame, the camera's clock decides where Studio puts the GPS, and each record
 * is stamped with its moment moved onto that clock (see [RecordStamps]).
 *
 * The clock is read with option 12, in whole seconds, 10 s below the clock clips are stamped
 * with. A set only replaces its count of seconds: it keeps its own fraction of a second, so it
 * lands at the value sent less the last tick before the set was handled.
 */
object CameraClock {

    /** Option 12 reads this much below the clock the camera stamps clips with. */
    const val READING_BEHIND_CLIP_CLOCK_MS = 10_000L

    // How long before the first frame the camera reads its clock for first_gps_timestamp, by
    // recording. PRO Video: 0.15, 0.25, 0.15 and 0.16 s on four clips. Video: 0.64, 0.82, 1.46,
    // 0.98, 0.55 and 0.61 s on six, following nothing found; their average is taken, so a Video
    // clip can be 0.3 s out, and on one of the six 0.6 s. Slow Motion: 0.41, 0.25, 0.05 and
    // 0.54 s on four, again following nothing found; their average is taken, so a clip can be
    // 0.25 s out, which Studio's eightfold slow playback shows as 2 s. Other modes have not been
    // measured and are taken as PRO Video.
    private const val READ_BEFORE_FIRST_FRAME_VIDEO_MS = 850L
    private const val READ_BEFORE_FIRST_FRAME_SLOW_MOTION_MS = 300L
    private const val READ_BEFORE_FIRST_FRAME_OTHER_MS = 200L

    /** CameraCaptureState of a normal Video recording. */
    const val CAPTURE_STATE_VIDEO = 1

    /** CameraCaptureState of a Slow Motion recording (Capture_MODE_BULLETTIME on a GO 3S). */
    const val CAPTURE_STATE_SLOW_MOTION = 7

    /**
     * One reading of option 12: when it was asked for and answered, on this device's running
     * clock (elapsedRealtime), and the whole UTC second it gave.
     */
    data class Reading(val askedMs: Long, val answeredMs: Long, val utcSeconds: Long)

    /**
     * The clip clock reads this device's running clock plus somewhere from [lowMs] to just under
     * [highMs]: what it read when that clock started.
     */
    data class Offset(val lowMs: Long, val highMs: Long) {
        val ms: Long get() = (lowMs + highMs) / 2
        val uncertaintyMs: Long get() = (highMs - lowMs) / 2
    }

    /**
     * How far the clip clock is from this device's running clock. Each reading shows the clock
     * had reached its second, and not the next, somewhere between asking and the answer; readings
     * taken across the clock's ticks narrow that down. Null when there are none or they disagree.
     */
    fun offset(readings: List<Reading>): Offset? {
        if (readings.isEmpty()) return null
        var low = Long.MIN_VALUE
        var high = Long.MAX_VALUE
        for (r in readings) {
            val clipMs = r.utcSeconds * 1000 + READING_BEHIND_CLIP_CLOCK_MS
            low = maxOf(low, clipMs - r.answeredMs)
            high = minOf(high, clipMs + 1000 - r.askedMs)
        }
        return if (low < high) Offset(low, high) else null
    }

    /**
     * A set of the clock: the UTC second to send, the GPS time at which the camera should handle
     * it, and how far ahead of GPS time the clock should then be.
     */
    data class Set(val utcSeconds: Long, val handleAtUtcMs: Long, val expectedOffsetMs: Long)

    /**
     * Plans putting the clock as near GPS time as its own fraction of a second allows, within
     * half a second. The set is timed for halfway between two of the clock's ticks, so it lands
     * the same with up to 0.4 s of delay either way. [nowUtcMs] is GPS time now, [offsetMs] how
     * far the clock is ahead of it and [leadMs] the soonest the set could be handled.
     */
    fun planSet(nowUtcMs: Long, offsetMs: Long, leadMs: Long): Set {
        // The clock reaches a whole second at GPS times t where t + offset is one
        val tickPhase = Math.floorMod(-offsetMs, 1000L)
        val earliest = nowUtcMs + leadMs
        val handleAt = earliest + Math.floorMod(tickPhase + 500 - earliest, 1000L)
        val lastTick = handleAt - 500
        val seconds = Math.floorDiv(lastTick + 500, 1000L)
        return Set(seconds, handleAt, seconds * 1000 - lastTick)
    }

    /** How long before the first frame the camera reads its clock for a recording in [captureState]. */
    fun readBeforeFirstFrameMs(captureState: Int?): Long = when (captureState) {
        CAPTURE_STATE_VIDEO -> READ_BEFORE_FIRST_FRAME_VIDEO_MS
        CAPTURE_STATE_SLOW_MOTION -> READ_BEFORE_FIRST_FRAME_SLOW_MOTION_MS
        else -> READ_BEFORE_FIRST_FRAME_OTHER_MS
    }
}

/**
 * The times one recording's GPS records carry, so that Studio shows each at its moment: what the
 * camera's clock reads then, less how long before the first frame the camera reads it.
 *
 * [cameraClockAtBootMs] is what that clock read when this device's running clock started, so a
 * moment needs neither a GPS fix nor this device's date and time to be stamped, and a first fix
 * during the recording changes nothing. A clip's GPS was put seconds out when it did: its first
 * records, still without a fix, took their time from the phone, and with that ahead of the
 * camera's clock the clip counted from them. Null when the clock could not be read: it is then
 * taken as right, as it was set on an earlier connection, and [timeAt] gives a moment's time.
 */
class RecordStamps(private val cameraClockAtBootMs: Long?, captureState: Int?, private val timeAt: (Long) -> Long) {
    private val readBeforeFirstFrameMs = CameraClock.readBeforeFirstFrameMs(captureState)

    /** The time on the record for [momentMs], a moment on this device's running clock. */
    fun of(momentMs: Long): Long =
        (cameraClockAtBootMs?.let { it + momentMs } ?: timeAt(momentMs)) - readBeforeFirstFrameMs
}
