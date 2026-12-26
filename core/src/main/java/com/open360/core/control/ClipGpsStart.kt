package com.open360.core.control

import com.open360.core.ble.Go2BleProtocol
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import com.open360.core.protocol.WireType

/** What became of checking one clip's stored GPS start time on the camera. */
sealed interface GpsStartCheckResult {
    /** Whether this clip counts as looked at and need not be read again. */
    val markChecked: Boolean

    /** Not a clip we can judge (e.g. photo, copy, later split part, malformed metadata or GPS). */
    data object NotApplicable : GpsStartCheckResult {
        override val markChecked = true
    }

    /** The clip has no GPS records. */
    data object NoGps : GpsStartCheckResult {
        override val markChecked = true
    }

    /** The clip's stored GPS start time is fine. */
    data object Fine : GpsStartCheckResult {
        override val markChecked = true
    }

    /** The corrected metadata was written and read back equal to what was sent. */
    data class Corrected(
        val oldStartMs: Long,
        val newStartMs: Long,
        val firstGpsMs: Long,
        val lastGpsMs: Long
    ) : GpsStartCheckResult {
        override val markChecked = true
    }

    /** The camera is recording or taking a photo; try again when idle. */
    data object CameraBusy : GpsStartCheckResult {
        override val markChecked = false
    }

    /** The camera answered 500 for metadata, as for a clip still being written. */
    data object StillBeingWritten : GpsStartCheckResult {
        override val markChecked = false
    }

    /** The link dropped or the camera gave no answer. */
    data object NoAnswer : GpsStartCheckResult {
        override val markChecked = false
    }

    /** The camera refused a command with [status], and the clip is as it was. */
    data class Refused(val status: Int) : GpsStartCheckResult {
        override val markChecked = false
    }

    /** The camera answered the write, but the clip still holds the old metadata. */
    data object NotTaken : GpsStartCheckResult {
        override val markChecked = false
    }

    /**
     * The corrected metadata was sent, but the camera did not say what the clip holds now, as when
     * the link ended. Whether it was corrected shows when the clip is looked at again.
     */
    data object WriteUnconfirmed : GpsStartCheckResult {
        override val markChecked = false
    }

    /**
     * The clip held neither the old metadata nor the new one after the write, so the old one was
     * written back; [restored] says whether it was read back as it had been. The clip is left alone
     * from then on. Not seen on a GO 3S.
     */
    data class PutBack(val restored: Boolean) : GpsStartCheckResult {
        override val markChecked = true
    }
}

/**
 * Checks whether a clip's metadata holds a late `first_gps_timestamp` (field 36, Unix ms) saved
 * when a GPS record arrived while the camera was closing the clip, and prepares the replacement
 * metadata with only field 36's value bytes changed.
 */
object ClipGpsStart {
    const val FIRST_FRAME_OFFSET_PRO_VID_MS = 900L
    const val FIRST_FRAME_OFFSET_VID_MS = 2_000L

    // 2020-01-01T00:00:00Z to 2100-01-01T00:00:00Z
    const val MIN_TIME_MS = 1_577_836_800_000L
    const val MAX_TIME_MS = 4_102_444_800_000L
    private const val MIN_EPOCH_SEC = MIN_TIME_MS / 1000L
    private const val MAX_EPOCH_SEC = MAX_TIME_MS / 1000L

    const val MIN_SPAN_MS = 10_000L
    const val MAX_SPAN_OVER_LENGTH_MS = 60_000L
    const val MAX_BEFORE_LAST_MS = 1_000L
    const val MAX_AFTER_LAST_MS = 60_000L

    private const val FIELD_CAMERA_TYPE = 2
    private const val FIELD_TOTAL_TIME = 10
    private const val FIELD_POSITION = 11
    private const val FIELD_FILE_GROUP_INFO = 26
    private const val FIELD_GROUP_INDEX = 2
    private const val FIELD_FIRST_GPS_TIMESTAMP = 36

    const val CAMERA_TYPE_GO_3S = "Insta360 GO 3S"

    data class MetadataForGpsStart(
        val storedStartMs: Long,
        val lengthSeconds: Int,
        /** The camera names a position in the metadata of a clip with GPS records, void ones too, and of no other. */
        val hasPosition: Boolean,
        val valueStart: Int,
        val valueEnd: Int
    )

    data class GpsTimeBounds(val firstMs: Long, val lastMs: Long)

    data class GpsStartFix(
        val oldStartMs: Long,
        val newStartMs: Long,
        val firstGpsMs: Long,
        val lastGpsMs: Long,
        val metadata: ByteArray
    )

    sealed interface Decision {
        data object NotApplicable : Decision
        data object Fine : Decision
        data class Fix(val fix: GpsStartFix) : Decision
    }

    /** True only for a full video clip (`VID_…` or `PRO_VID_…`, `.mp4`), not `.lrv` or photos. */
    fun isCandidatePath(path: String): Boolean = firstFrameOffsetMs(path) != null

    /** How long after the first GPS record the first frame falls, or null for non-candidate files. */
    fun firstFrameOffsetMs(path: String): Long? {
        val name = path.substringAfterLast('/')
        if (!name.endsWith(".mp4", ignoreCase = true)) return null
        return when {
            name.startsWith("PRO_VID_", ignoreCase = true) -> FIRST_FRAME_OFFSET_PRO_VID_MS
            name.startsWith("VID_", ignoreCase = true) -> FIRST_FRAME_OFFSET_VID_MS
            else -> null
        }
    }

    /**
     * Reads what the rule needs from a clip's metadata record (trailer 0x101). Returns null
     * whenever the body is malformed, does not name a GO 3S once in field 2, lacks a single
     * positive varint field 36, lacks `file_group_info` with index 0, or lacks a positive clip
     * length in field 10.
     */
    fun parseMetadata(metadata: ByteArray): MetadataForGpsStart? {
        val fields = ProtoReader.parse(metadata) ?: return null

        // The offsets and write behaviour are only verified for the GO 3S
        val cameraFields = ProtoReader.all(fields, FIELD_CAMERA_TYPE)
        if (cameraFields.size != 1) return null
        val cameraField = cameraFields.first()
        if (cameraField.wireType != WireType.LEN ||
            cameraField.bytes.toString(Charsets.UTF_8) != CAMERA_TYPE_GO_3S
        ) {
            return null
        }

        val startFields = ProtoReader.all(fields, FIELD_FIRST_GPS_TIMESTAMP)
        if (startFields.size != 1) return null
        val startField = startFields.first()
        if (startField.wireType != WireType.VARINT || startField.numeric <= 0L) return null
        if (startField.valueStart < 0 || startField.valueEnd <= startField.valueStart) return null

        // file_group_info (field 26) must be present with index (field 2) equal to 0
        val groupFields = ProtoReader.all(fields, FIELD_FILE_GROUP_INFO)
        if (groupFields.size != 1) return null
        val groupField = groupFields.first()
        if (groupField.wireType != WireType.LEN) return null
        val groupSubFields = ProtoReader.parse(groupField.bytes) ?: return null
        val indexFields = ProtoReader.all(groupSubFields, FIELD_GROUP_INDEX)
        if (indexFields.size > 1) return null
        val indexField = indexFields.firstOrNull()
        if (indexField != null && (indexField.wireType != WireType.VARINT || indexField.numeric != 0L)) {
            return null
        }

        val lengthFields = ProtoReader.all(fields, FIELD_TOTAL_TIME)
        if (lengthFields.size != 1) return null
        val lengthField = lengthFields.first()
        if (lengthField.wireType != WireType.VARINT || lengthField.numeric !in 1L..Int.MAX_VALUE) {
            return null
        }

        return MetadataForGpsStart(
            storedStartMs = startField.numeric,
            lengthSeconds = lengthField.numeric.toInt(),
            hasPosition = ProtoReader.all(fields, FIELD_POSITION).isNotEmpty(),
            valueStart = startField.valueStart,
            valueEnd = startField.valueEnd
        )
    }

    /**
     * Reads the first and last GPS record's timestamps from a clip's raw GPS body (record 0x700).
     * Returns null when the body is not a whole number of 53-byte records (at least two) or either
     * time is outside 2020..2100.
     */
    fun parseGpsBounds(gps: ByteArray): GpsTimeBounds? {
        val recordSize = Go2BleProtocol.GPS_RECORD_SIZE
        if (gps.size < 2 * recordSize || gps.size % recordSize != 0) return null
        val firstMs = readRecordTimeMs(gps, 0) ?: return null
        val lastMs = readRecordTimeMs(gps, gps.size - recordSize) ?: return null
        return GpsTimeBounds(firstMs, lastMs)
    }

    private fun readRecordTimeMs(data: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset + Go2BleProtocol.GPS_RECORD_SIZE > data.size) return null
        var sec = 0L
        for (i in 0 until 8) {
            sec = sec or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        val ms = (data[offset + 8].toInt() and 0xFF) or ((data[offset + 9].toInt() and 0xFF) shl 8)
        if (ms !in 0..999) return null
        if (sec < MIN_EPOCH_SEC || sec > MAX_EPOCH_SEC) return null
        val timeMs = sec * 1000L + ms
        if (timeMs !in MIN_TIME_MS..MAX_TIME_MS) return null
        return timeMs
    }

    /** Judges a clip from its already-parsed metadata and GPS bounds. */
    fun judge(
        path: String,
        metadata: ByteArray,
        parsedMeta: MetadataForGpsStart,
        gpsBounds: GpsTimeBounds
    ): Decision {
        val offsetMs = firstFrameOffsetMs(path) ?: return Decision.NotApplicable
        val spanMs = gpsBounds.lastMs - gpsBounds.firstMs
        val maxSpanMs = parsedMeta.lengthSeconds.toLong() * 1000L + MAX_SPAN_OVER_LENGTH_MS
        if (spanMs < MIN_SPAN_MS || spanMs > maxSpanMs) return Decision.NotApplicable

        if (parsedMeta.storedStartMs < gpsBounds.lastMs - MAX_BEFORE_LAST_MS ||
            parsedMeta.storedStartMs > gpsBounds.lastMs + MAX_AFTER_LAST_MS
        ) {
            return Decision.Fine
        }

        val newStartMs = gpsBounds.firstMs + offsetMs
        val encoded = ProtoWriter.encodeVarint(newStartMs)
        // Only field 36's value bytes may change; the metadata's total length must stay the same
        if (encoded.size != parsedMeta.valueEnd - parsedMeta.valueStart) return Decision.NotApplicable

        val patched = metadata.copyOf()
        System.arraycopy(encoded, 0, patched, parsedMeta.valueStart, encoded.size)
        return Decision.Fix(
            GpsStartFix(
                oldStartMs = parsedMeta.storedStartMs,
                newStartMs = newStartMs,
                firstGpsMs = gpsBounds.firstMs,
                lastGpsMs = gpsBounds.lastMs,
                metadata = patched
            )
        )
    }

    /** Judges a clip from its path, raw metadata bytes and raw GPS bytes. */
    fun judge(path: String, metadata: ByteArray, gps: ByteArray): Decision {
        if (!isCandidatePath(path)) return Decision.NotApplicable
        val parsedMeta = parseMetadata(metadata) ?: return Decision.NotApplicable
        val gpsBounds = parseGpsBounds(gps) ?: return Decision.NotApplicable
        return judge(path, metadata, parsedMeta, gpsBounds)
    }
}
