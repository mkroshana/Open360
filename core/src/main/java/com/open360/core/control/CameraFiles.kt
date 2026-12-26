package com.open360.core.control

import com.open360.core.ble.Go2BleProtocol
import com.open360.core.protocol.ProtoField
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import com.open360.core.protocol.WireType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What a file on the camera says about itself in its metadata record (ExtraMetadata, the clip's
 * trailer record 0x101). Read from a GO 3S for videos, their low-resolution copies and photos
 * alike. A photo has no frame rate or length.
 */
data class CameraFileDetails(
    val width: Int,
    val height: Int,
    val frameRate: Double?,
    val lengthSeconds: Int?,
    /** Image_FovType, which is not the numbering the shooting parameters use. */
    val fieldOfView: Int?,
    /** The colour profile by the camera's own name for it, such as "flat" or "NcFilm". */
    val colourProfile: String?,
    /** RawCaptureType: 0 and 4 are a JPG alone, 1 and 3 a JPG with a DNG beside it. */
    val rawCaptureType: Int?
)

/** Requests and replies for the camera's file commands, written by hand from the published definitions. */
object CameraFileCodec {
    const val CMD_GET_FILE_EXTRA = 11
    const val CMD_DELETE_FILES = 12
    const val CMD_SET_FILE_EXTRA = 16

    /** The record type of a file's metadata: trailer record 0x101. */
    const val EXTRA_METADATA = 1

    /** The record type of a clip's GPS records: trailer record 0x700. */
    const val EXTRA_GPS = 7

    /** GetFileExtra: the file's path, then the record type. The reply's body is the record itself. */
    fun fileExtraRequest(path: String, type: Int): ByteArray =
        ProtoWriter().string(1, path).varint(2, type.toLong()).toByteArray()

    /** SetFileExtra: the file's path, the record type and the whole record. */
    fun setFileExtraRequest(path: String, type: Int, data: ByteArray): ByteArray =
        ProtoWriter().string(1, path).varint(2, type.toLong()).bytes(3, data).toByteArray()

    /** DeleteFiles: one path per file. */
    fun deleteFilesRequest(paths: List<String>): ByteArray {
        val writer = ProtoWriter()
        for (path in paths) writer.string(1, path)
        return writer.toByteArray()
    }

    /** DeleteFilesResp: the paths the camera says it could not delete. Null when the body is malformed. */
    fun parseDeleteFilesReply(body: ByteArray): List<String>? {
        val fields = ProtoReader.parse(body) ?: return null
        return ProtoReader.all(fields, 1)
            .filter { it.wireType == WireType.LEN }
            .map { it.bytes.toString(Charsets.UTF_8) }
    }

    /** Null when [metadata] is not a whole protobuf body or holds no picture size. */
    fun parseFileDetails(metadata: ByteArray): CameraFileDetails? {
        val fields = ProtoReader.parse(metadata) ?: return null
        val size = ProtoReader.first(fields, 19)?.takeIf { it.wireType == WireType.LEN }
            ?.let { ProtoReader.parse(it.bytes) } ?: return null
        val width = size.varint(1)?.toInt() ?: return null
        val height = size.varint(2)?.toInt() ?: return null
        if (width <= 0 || height <= 0) return null

        val length = fields.varint(10)?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        return CameraFileDetails(
            width = width,
            height = height,
            frameRate = frameRate(fields),
            lengthSeconds = length,
            fieldOfView = fields.varint(47)?.toInt(),
            colourProfile = ProtoReader.first(fields, 22)?.takeIf { it.wireType == WireType.LEN }
                ?.bytes?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() },
            rawCaptureType = fields.varint(63)?.toInt()
        )
    }

    // The exact rate (30000/1001) when the file gives it, otherwise the whole number
    private fun frameRate(fields: List<ProtoField>): Double? {
        val rational = ProtoReader.first(fields, 78)?.takeIf { it.wireType == WireType.LEN }
            ?.let { ProtoReader.parse(it.bytes) }
        val num = rational?.varint(1) ?: 0L
        val den = rational?.varint(2) ?: 0L
        if (num > 0 && den > 0) return num.toDouble() / den.toDouble()
        return fields.varint(20)?.takeIf { it > 0 }?.toDouble()
    }

    private fun List<ProtoField>.varint(number: Int): Long? =
        ProtoReader.first(this, number)?.takeIf { it.wireType == WireType.VARINT }?.numeric
}

/** What became of a request to delete files from the camera. */
sealed interface CameraDeleteResult {
    /** The link is down or the camera did not answer. Nothing is known about the files. */
    data object NoAnswer : CameraDeleteResult

    /** The camera turned the request down with [status]. */
    data class Refused(val status: Int) : CameraDeleteResult

    /**
     * The camera was asked and its file list read again: [removed] are gone from it and
     * [remaining] are still listed. A GO 3S answers 200 for files it then keeps.
     */
    data class Checked(val removed: List<String>, val remaining: List<String>) : CameraDeleteResult

    /** The camera accepted the request but its file list could not be read afterwards. */
    data object Unconfirmed : CameraDeleteResult
}

/** Lists, describes and deletes the files on the camera over the link it is given. */
class CameraFileClient(private val channel: CameraCommandChannel) {

    /** The path of every video and photo on the camera, newest first, or null when it cannot be read. */
    suspend fun list(): List<String>? {
        val paths = ArrayList<String>()
        while (true) {
            val reply = channel.request(
                Go2BleProtocol.CMD_GET_FILE_LIST,
                Go2BleProtocol.buildFileListRequest(paths.size, LIST_PAGE)
            ) ?: return null
            if (!reply.isOk) return null
            val page = Go2BleProtocol.parseFileListReply(reply.body)
            paths += page.paths
            if (page.paths.isEmpty() || paths.size >= page.totalCount) return paths
        }
    }

    /**
     * The details in the file's metadata record, or null when the camera gives none. The record
     * is over a kilobyte, more than one Bluetooth notification holds, and a reply that long
     * stops a Bluetooth link, so nothing is asked on a link that limits replies.
     */
    suspend fun details(path: String): CameraFileDetails? {
        if (channel.maxReplyBodyBytes != null) return null
        val reply = channel.request(
            CameraFileCodec.CMD_GET_FILE_EXTRA,
            CameraFileCodec.fileExtraRequest(path, CameraFileCodec.EXTRA_METADATA),
            DETAILS_TIMEOUT_MS
        ) ?: return null
        if (!reply.isOk) return null
        return CameraFileCodec.parseFileDetails(reply.body)
    }

    /**
     * Asks the camera to delete [paths] and reads its file list again to see which are gone.
     * Stops at the first request the camera does not take; files in requests before that one
     * may already be gone, so the caller should read the list again whatever the result.
     */
    suspend fun delete(paths: List<String>): CameraDeleteResult {
        val wanted = paths.distinct()
        if (wanted.isEmpty()) return CameraDeleteResult.Checked(emptyList(), emptyList())
        for (batch in wanted.chunked(DELETE_BATCH)) {
            val reply = channel.request(
                CameraFileCodec.CMD_DELETE_FILES,
                CameraFileCodec.deleteFilesRequest(batch),
                DELETE_TIMEOUT_MS
            ) ?: return CameraDeleteResult.NoAnswer
            if (!reply.isOk) return CameraDeleteResult.Refused(reply.status)
        }
        val listed = list()?.toHashSet() ?: return CameraDeleteResult.Unconfirmed
        val (remaining, removed) = wanted.partition { it in listed }
        return CameraDeleteResult.Checked(removed, remaining)
    }

    /**
     * Checks one clip's GPS start time and, if the camera saved a late one, writes the corrected
     * metadata once the camera confirms it is idle and reads it back to verify, putting the old
     * metadata back should the clip hold neither. Never runs on a link that limits reply sizes
     * (Bluetooth).
     */
    suspend fun correctGpsStart(path: String): GpsStartCheckResult {
        if (!ClipGpsStart.isCandidatePath(path)) return GpsStartCheckResult.NotApplicable
        if (channel.maxReplyBodyBytes != null) return GpsStartCheckResult.NoAnswer

        val metaReply = channel.request(
            CameraFileCodec.CMD_GET_FILE_EXTRA,
            CameraFileCodec.fileExtraRequest(path, CameraFileCodec.EXTRA_METADATA),
            DETAILS_TIMEOUT_MS
        ) ?: return GpsStartCheckResult.NoAnswer
        if (!metaReply.isOk) {
            return if (metaReply.status == 500) GpsStartCheckResult.StillBeingWritten
            else GpsStartCheckResult.Refused(metaReply.status)
        }

        val metadata = metaReply.body
        val parsedMeta = ClipGpsStart.parseMetadata(metadata) ?: return GpsStartCheckResult.NotApplicable
        // A GO 3S never answers a request for the GPS of a PRO Video clip that has none
        if (!parsedMeta.hasPosition) return GpsStartCheckResult.NoGps

        val gpsReply = channel.request(
            CameraFileCodec.CMD_GET_FILE_EXTRA,
            CameraFileCodec.fileExtraRequest(path, CameraFileCodec.EXTRA_GPS),
            GPS_TIMEOUT_MS
        ) ?: return GpsStartCheckResult.NoAnswer
        if (!gpsReply.isOk) {
            return if (gpsReply.status == 500) GpsStartCheckResult.NoGps
            else GpsStartCheckResult.Refused(gpsReply.status)
        }

        val gpsBounds = ClipGpsStart.parseGpsBounds(gpsReply.body) ?: return GpsStartCheckResult.NotApplicable
        val fix = when (val decision = ClipGpsStart.judge(path, metadata, parsedMeta, gpsBounds)) {
            ClipGpsStart.Decision.NotApplicable -> return GpsStartCheckResult.NotApplicable
            ClipGpsStart.Decision.Fine -> return GpsStartCheckResult.Fine
            is ClipGpsStart.Decision.Fix -> decision.fix
        }

        // Ask the camera over the same link whether it is recording or taking something before writing
        val statusReply = channel.request(
            Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS,
            timeoutMs = CAPTURE_STATUS_TIMEOUT_MS
        ) ?: return GpsStartCheckResult.NoAnswer
        if (!statusReply.isOk) return GpsStartCheckResult.Refused(statusReply.status)
        val captureStatus = Go2BleProtocol.parseCaptureStatusReply(statusReply.body)
            ?: return GpsStartCheckResult.NoAnswer
        if (captureStatus.captureState != 0) return GpsStartCheckResult.CameraBusy

        // Keep the write and the reading back together even if the caller is cancelled meanwhile
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val setReply = writeMetadata(path, fix.metadata)
            val held = metadataHeld(path) ?: return@withContext GpsStartCheckResult.WriteUnconfirmed
            when {
                held.contentEquals(fix.metadata) -> GpsStartCheckResult.Corrected(
                    oldStartMs = fix.oldStartMs,
                    newStartMs = fix.newStartMs,
                    firstGpsMs = fix.firstGpsMs,
                    lastGpsMs = fix.lastGpsMs
                )
                held.contentEquals(metadata) -> when {
                    // The camera may still be writing
                    setReply == null -> GpsStartCheckResult.WriteUnconfirmed
                    setReply.isOk -> GpsStartCheckResult.NotTaken
                    else -> GpsStartCheckResult.Refused(setReply.status)
                }
                else -> {
                    try {
                        writeMetadata(path, metadata)
                    } catch (_: IOException) {
                        // The link has ended, so the clip cannot be read either and counts as not restored
                    }
                    GpsStartCheckResult.PutBack(restored = metadataHeld(path).contentEquals(metadata))
                }
            }
        }
    }

    private suspend fun writeMetadata(path: String, metadata: ByteArray): CameraReply? = channel.request(
        CameraFileCodec.CMD_SET_FILE_EXTRA,
        CameraFileCodec.setFileExtraRequest(path, CameraFileCodec.EXTRA_METADATA, metadata),
        GPS_WRITE_TIMEOUT_MS
    )

    // What the clip holds after a write. Null when the camera does not say, also as the link has ended since
    private suspend fun metadataHeld(path: String): ByteArray? = try {
        channel.request(
            CameraFileCodec.CMD_GET_FILE_EXTRA,
            CameraFileCodec.fileExtraRequest(path, CameraFileCodec.EXTRA_METADATA),
            GPS_WRITE_TIMEOUT_MS
        )?.takeIf { it.isOk }?.body
    } catch (_: IOException) {
        null
    }

    private companion object {
        // A GO 3S sent all 74 of its files in one reply
        const val LIST_PAGE = 500
        const val DELETE_BATCH = 20
        const val DELETE_TIMEOUT_MS = 15_000L
        const val DETAILS_TIMEOUT_MS = 6_000L
        const val GPS_TIMEOUT_MS = 10_000L
        const val GPS_WRITE_TIMEOUT_MS = 3_000L
        const val CAPTURE_STATUS_TIMEOUT_MS = 3_000L
    }
}

/** A file's details as lines to show, worded as the shooting settings word them. */
object CameraFileDetailLines {

    /** [size] is the file's size as it should be shown, when it is known. */
    fun lines(details: CameraFileDetails?, size: String?, isVideo: Boolean): List<CameraInfoLine> = buildList {
        if (size != null) add(CameraInfoLine("Size", size))
        if (details == null) return@buildList
        add(CameraInfoLine("Resolution", "${details.width} x ${details.height}"))
        if (isVideo) {
            details.frameRate?.let { add(CameraInfoLine("Frame Rate", frameRate(it))) }
            details.lengthSeconds?.let { add(CameraInfoLine("Length", length(it))) }
        } else {
            details.rawCaptureType?.let { add(CameraInfoLine("Format", if (it == 1 || it == 3) "JPG + DNG" else "JPG")) }
        }
        details.fieldOfView?.let { fieldOfView(it) }?.let { add(CameraInfoLine("Field of View", it)) }
        details.colourProfile?.let { add(CameraInfoLine("Filter", filter(it))) }
    }

    /** "29.97 fps" for 30000/1001, "200 fps" for a whole rate. */
    fun frameRate(rate: Double): String {
        val whole = rate.roundToInt()
        return if (abs(rate - whole) < 0.005) "$whole fps" else String.format(Locale.US, "%.2f fps", rate)
    }

    /** "0:08", "9:49", "1:02:09". */
    fun length(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
    }

    // Image_FovType. Seen in clips from a GO 3S: 3, 4 and 15. The rest are the published names
    // of the fields of view its shooting settings offer; any other value has no line.
    private fun fieldOfView(type: Int): String? = when (type) {
        3 -> "UltraWide"
        4 -> "Narrow"
        5 -> "ActionView"
        7 -> "45° Horizon Lock"
        12 -> "360° Horizon Lock"
        14 -> "Dewarp"
        15 -> "MegaView"
        else -> null
    }

    // The names a GO 3S wrote in clips recorded with each of the filters its shooting settings
    // offer. A name not among them is shown as the camera wrote it.
    private fun filter(profile: String): String = when (profile) {
        "standard" -> "Standard"
        "vivid" -> "Vivid"
        "flat" -> "Flat"
        "Urban_1" -> "Urban"
        "Snow_1" -> "Snow"
        "Biking_1" -> "Biking"
        "Portrait" -> "Rosy"
        "NcFilm" -> "NC Film"
        "CcFilm" -> "CC Film"
        "Vacation" -> "Vintage Vacation"
        "BWHC" -> "Monochrome"
        "Negative_Film" -> "GR-F"
        else -> profile
    }
}
