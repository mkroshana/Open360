package com.open360.core.control

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/** What came of writing a setting, judged by reading it back. */
sealed interface WriteOutcome {
    /** The camera now reports what was sent. */
    data class Kept(val value: CameraValue) : WriteOutcome

    /** Accepted, but it reports another value. */
    data class Changed(val value: CameraValue) : WriteOutcome

    /** A status other than 200, or the reply did not name the type. */
    data class Refused(val status: Int) : WriteOutcome

    /** Accepted, but the read after it got no answer. */
    data object Unconfirmed : WriteOutcome

    /** The link is down, or no reply came to the write. */
    data object NoAnswer : WriteOutcome

    /** The value does not fit the setting's kind, or the setting is a repeated field. Nothing was sent. */
    data object Invalid : WriteOutcome
}

/**
 * Reads and writes the camera's settings and shooting parameters over whichever link [channel]
 * gives, null when there is none. A GO 3S answers a set with 200 and then can keep another
 * value (a field of view it does not offer, a prompt sound of 1 read back as 2), so every write
 * is followed by a read of the same type. Operations run one at a time, so a write's read-back
 * is never interleaved with another write.
 */
class CameraSettingsClient(private val channel: () -> CameraCommandChannel?) {

    private val mutex = Mutex()

    /** Each of [specs] the camera answered; null when there is no link or a request failed. */
    suspend fun readOptions(specs: List<ParameterSpec>): Map<ParameterSpec, CameraValue>? =
        mutex.withLock { readLocked(specs, functionMode = null) }

    suspend fun writeOption(spec: ParameterSpec, value: CameraValue): WriteOutcome =
        mutex.withLock { writeLocked(spec, value, functionMode = null) }

    /** Each of [specs] the camera answered for [functionMode]; null when there is no link or a request failed. */
    suspend fun readShootingParameters(functionMode: Int, specs: List<ParameterSpec>): Map<ParameterSpec, CameraValue>? =
        mutex.withLock { readLocked(specs, functionMode) }

    suspend fun writeShootingParameter(functionMode: Int, spec: ParameterSpec, value: CameraValue): WriteOutcome =
        mutex.withLock { writeLocked(spec, value, functionMode) }

    /**
     * The interval between frames or photos in milliseconds for a TimelapseMode (1 Timelapse,
     * 2 Interval Photo); null when there is no link or the request failed.
     */
    suspend fun readTimelapseInterval(timelapseMode: Int): Int? =
        mutex.withLock { readIntervalLocked(timelapseMode) }

    /** The camera turns down an interval it does not offer by keeping the one it had: [WriteOutcome.Changed]. */
    suspend fun writeTimelapseInterval(timelapseMode: Int, intervalMs: Int): WriteOutcome = mutex.withLock {
        if (intervalMs <= 0) return@withLock WriteOutcome.Invalid
        val link = channel() ?: return@withLock WriteOutcome.NoAnswer
        val reply = link.request(
            CameraOptionCodec.CMD_SET_TIMELAPSE_OPTIONS,
            CameraOptionCodec.setTimelapseIntervalRequest(timelapseMode, intervalMs)
        ) ?: return@withLock WriteOutcome.NoAnswer
        if (!reply.isOk) return@withLock WriteOutcome.Refused(reply.status)
        val now = readIntervalLocked(timelapseMode) ?: return@withLock WriteOutcome.Unconfirmed
        val value = CameraValue.Number(now.toLong())
        if (now == intervalMs) WriteOutcome.Kept(value) else WriteOutcome.Changed(value)
    }

    /**
     * The zoom of the mode the camera is in, in hundredths (100 is 1x); null when there is no
     * link or the request failed. A GO 3S keeps one zoom for its video modes and one for its
     * photo modes.
     */
    suspend fun readZoom(): Int? = mutex.withLock { readZoomLocked() }

    /** Sets the zoom of the mode the camera is in and reads it back. Nothing below 1x is sent. */
    suspend fun writeZoom(zoom: Int): WriteOutcome = mutex.withLock {
        if (zoom < CameraOptionCodec.ZOOM_NONE) return@withLock WriteOutcome.Invalid
        val link = channel() ?: return@withLock WriteOutcome.NoAnswer
        val reply = link.request(CameraOptionCodec.CMD_SET_ZOOM, CameraOptionCodec.setZoomRequest(zoom))
            ?: return@withLock WriteOutcome.NoAnswer
        if (!reply.isOk) return@withLock WriteOutcome.Refused(reply.status)
        val now = readZoomLocked() ?: return@withLock WriteOutcome.Unconfirmed
        val value = CameraValue.Number(now.toLong())
        if (now == zoom) WriteOutcome.Kept(value) else WriteOutcome.Changed(value)
    }

    private suspend fun readZoomLocked(): Int? {
        val link = channel() ?: return null
        val reply = link.request(CameraOptionCodec.CMD_GET_ZOOM) ?: return null
        if (!reply.isOk) return null
        return CameraOptionCodec.parseZoomReply(reply.body)
    }

    private suspend fun readIntervalLocked(timelapseMode: Int): Int? {
        val link = channel() ?: return null
        val reply = link.request(
            CameraOptionCodec.CMD_GET_TIMELAPSE_OPTIONS,
            CameraOptionCodec.getTimelapseOptionsRequest(timelapseMode)
        ) ?: return null
        if (!reply.isOk) return null
        return CameraOptionCodec.parseTimelapseIntervalReply(reply.body)
    }

    // Settings when functionMode is null, shooting parameters of that mode otherwise
    private suspend fun readLocked(specs: List<ParameterSpec>, functionMode: Int?): Map<ParameterSpec, CameraValue>? {
        if (specs.isEmpty()) return emptyMap()
        val link = channel() ?: return null
        val result = LinkedHashMap<ParameterSpec, CameraValue>()
        for (group in CameraOptionCodec.planReads(specs, link.maxReplyBodyBytes)) {
            val types = group.map { it.type }
            val reply = if (functionMode == null) {
                link.request(CameraOptionCodec.CMD_GET_OPTIONS, CameraOptionCodec.getOptionsRequest(types))
            } else {
                link.request(
                    CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS,
                    CameraOptionCodec.getShootingParametersRequest(functionMode, types)
                )
            } ?: return null
            if (!reply.isOk) return null
            val values = if (functionMode == null) {
                CameraOptionCodec.parseOptionsReply(reply.body, group)
            } else {
                CameraOptionCodec.parseShootingParametersReply(reply.body, group)
            } ?: return null
            result.putAll(values)
        }
        return result
    }

    private suspend fun writeLocked(spec: ParameterSpec, value: CameraValue, functionMode: Int?): WriteOutcome {
        val body = if (functionMode == null) {
            CameraOptionCodec.setOptionRequest(spec, value)
        } else {
            CameraOptionCodec.setShootingParameterRequest(functionMode, spec, value)
        } ?: return WriteOutcome.Invalid

        val link = channel() ?: return WriteOutcome.NoAnswer
        val command = if (functionMode == null) CameraOptionCodec.CMD_SET_OPTIONS else CameraOptionCodec.CMD_SET_PHOTOGRAPHY_OPTIONS
        val reply = link.request(command, body) ?: return WriteOutcome.NoAnswer
        if (!reply.isOk) return WriteOutcome.Refused(reply.status)
        val taken = if (functionMode == null) {
            CameraOptionCodec.parseSetOptionsReply(reply.body)
        } else {
            CameraOptionCodec.parseSetShootingParameterReply(reply.body)
        }
        if (taken == null || spec.type !in taken) return WriteOutcome.Refused(reply.status)

        val now = readLocked(listOf(spec), functionMode)?.get(spec) ?: return WriteOutcome.Unconfirmed
        return if (sameValue(now, value)) WriteOutcome.Kept(now) else WriteOutcome.Changed(now)
    }

    private fun sameValue(a: CameraValue, b: CameraValue): Boolean =
        if (a is CameraValue.Real && b is CameraValue.Real) abs(a.value - b.value) <= 1e-9 else a == b
}
