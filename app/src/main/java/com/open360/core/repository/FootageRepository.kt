package com.open360.core.repository

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.util.Size
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import com.open360.core.control.CameraDeleteResult
import com.open360.core.control.CameraFileClient
import com.open360.core.control.CameraFileDetails
import com.open360.core.control.ClipGpsStart
import com.open360.core.control.GpsStartCheckResult
import com.open360.core.control.TransportCommandChannel
import com.open360.core.gps.GpxParser
import com.open360.core.gps.GpxTrackSummary
import com.open360.core.model.CameraMediaFile
import com.open360.core.network.CameraWifiConnector
import com.open360.core.protocol.CameraTransportClient
import com.open360.core.socket.CameraSocketClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A camera file's exact size and the details in its metadata record, each null when not given. */
data class CameraFileInfo(val sizeBytes: Long?, val details: CameraFileDetails?)

/** A GPX file on the phone. Written again, it has another size or date. */
private data class GpxFile(val uri: Uri, val sizeBytes: Long, val modifiedAt: Long)

/** What the app's folders on the phone hold: the clips and photos, and the GPX and FIT files by name without the extension. */
private class PhoneFiles(val media: List<CameraMediaFile>, val gpx: Map<String, GpxFile>, val fit: Map<String, Uri>)

/**
 * Remembers, by file name, which camera clips have already been looked at for a wrong GPS start.
 * Persists to SharedPreferences on Android and stays in memory when preferences are absent.
 */
class CheckedGpsClips(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val names = stored(KEY_CHECKED)

    // Clips sent a right start that could not be read back, and not downloaded since: one found right
    // was corrected then, and a copy of it on the phone is from before
    private val unconfirmed = stored(KEY_UNCONFIRMED)

    private fun stored(key: String): MutableSet<String> = HashSet(prefs?.getStringSet(key, null).orEmpty())

    @Synchronized
    fun contains(name: String): Boolean = name in names

    @Synchronized
    fun markChecked(name: String) {
        if (names.add(name)) persistLocked()
    }

    @Synchronized
    fun rememberUnconfirmed(name: String) {
        if (unconfirmed.add(name)) persistLocked()
    }

    /** Whether [name] was remembered as unconfirmed. It no longer is after this. */
    @Synchronized
    fun forgetUnconfirmed(name: String): Boolean = unconfirmed.remove(name).also { if (it) persistLocked() }

    /**
     * Runs [tell] if [name] was remembered as unconfirmed, which it no longer is after this. A download
     * of it that ends meanwhile waits, so that its copy is not taken for one from before.
     */
    @Synchronized
    fun settleUnconfirmed(name: String, tell: () -> Unit) {
        if (forgetUnconfirmed(name)) tell()
    }

    @Synchronized
    fun retainOnly(listedNames: Set<String>) {
        val fewerNames = names.retainAll(listedNames)
        if (unconfirmed.retainAll(listedNames) || fewerNames) persistLocked()
    }

    private fun persistLocked() {
        prefs?.edit {
            putStringSet(KEY_CHECKED, HashSet(names))
            putStringSet(KEY_UNCONFIRMED, HashSet(unconfirmed))
        }
    }

    private companion object {
        const val PREFS_NAME = "open360_checked_gps_clips"
        const val KEY_CHECKED = "checked"
        const val KEY_UNCONFIRMED = "unconfirmed"
    }
}

class FootageRepository(
    private val context: Context,
    private val openLink: (hostIp: String, network: Network?) -> CameraTransportClient = { hostIp, network ->
        CameraSocketClient(host = hostIp, network = network)
    },
    private val checkedGpsClips: CheckedGpsClips = CheckedGpsClips(context)
) {
    companion object {
        private const val TAG = "FootageRepository"
        private const val FOLDER = "Open360"
        private const val BUFFER_SIZE = 64 * 1024
        private const val CAMERA_BASE_URL = "http://${CameraWifiConnector.DEFAULT_CAMERA_IP}"

        // Thumbnails: longest side in pixels, how many are kept, how many are fetched at once,
        // and how much of a photo is read for the small picture in its EXIF data
        private const val THUMBNAIL_SIZE = 256
        private const val THUMBNAILS_KEPT = 100
        private const val THUMBNAIL_FETCHES = 2
        private const val PHOTO_HEADER_BYTES = 256 * 1024

        // Short background GPS-start check sessions so list, details, delete and download never wait long
        private const val GPS_CHECK_SESSION_CLIPS = 3
        private const val GPS_CHECK_SESSION_MAX_NS = 500_000_000L
        private const val BACKGROUND_YIELD_MS = 50L
        private const val MAX_CONSECUTIVE_NO_ANSWERS = 2
        private const val PORT_FREE_PROBE_MS = 50L
        private const val PRE_DOWNLOAD_TIMEOUT_MS = 2_500L
    }

    private val thumbnails = LruCache<String, Bitmap>(THUMBNAILS_KEPT)
    private val thumbnailFetches = Semaphore(THUMBNAIL_FETCHES)
    private val cameraLink = Mutex()
    private val foregroundWaiters = AtomicInteger(0)

    // The phone's GPX files as last looked for, and the figures of those read so far, one at a time
    @Volatile
    private var gpxFiles: Map<String, GpxFile> = emptyMap()
    private val gpxSummaries = ConcurrentHashMap<GpxFile, GpxTrackSummary>()
    private val gpxReading = Mutex()

    /** Waits until Live View is not running and has closed its link to port 6666. */
    @Volatile
    var awaitFilePort: suspend () -> Unit = {}

    /** True while Live View is holding or closing port 6666, so pre-download checks skip at once. */
    @Volatile
    var isFilePortBusy: () -> Boolean = { false }

    /** The link direct control has to port 6666 of the camera at an address, or null. */
    @Volatile
    var directLink: suspend (hostIp: String) -> CameraTransportClient? = { null }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Lists camera files available over Wi-Fi, enriched with whether each file is already
     * downloaded locally and if a companion GPX track exists. A track not read before has no
     * figures yet: reading a phone's many can take seconds, so they are left to [gpxSummary].
     */
    suspend fun fetchCameraFiles(
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null
    ): Result<List<CameraMediaFile>> = withContext(Dispatchers.IO) {
        val remoteList = try {
            CameraFileList.toMediaFiles(listCameraPaths(hostIp, network), "http://$hostIp")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Could not list the camera's files", e)
            return@withContext Result.failure(e)
        }
        checkedGpsClips.retainOnly(remoteList.mapTo(HashSet()) { it.name })
        val phone = findPhoneFiles()
        val localMap = phone.media.associateBy { it.baseNameWithoutExtension }

        val enriched = remoteList.map { remote ->
            val base = remote.baseNameWithoutExtension
            val match = localMap[base]
            val gpx = phone.gpx[base]
            remote.copy(
                isImported = match != null,
                localPath = match?.localPath,
                contentUri = match?.contentUri,
                hasCompanionGpx = gpx != null,
                gpxSummary = gpx?.let { gpxSummaries[it] },
                companionGpxUri = gpx?.uri?.toString(),
                companionFitUri = phone.fit[base]?.toString()
            )
        }
        Result.success(enriched)
    }

    /** The figures of the GPX track the phone has for [file], read when they have not been before. */
    suspend fun gpxSummary(file: CameraMediaFile): GpxTrackSummary? =
        gpxFiles[file.baseNameWithoutExtension]?.let { summaryOf(it) }

    private suspend fun summaryOf(gpx: GpxFile): GpxTrackSummary? = gpxReading.withLock {
        // Kept even when nobody waits for it any more
        gpxSummaries[gpx] ?: withContext(Dispatchers.IO) { readGpxSummary(gpx.uri)?.also { gpxSummaries[gpx] = it } }
    }

    /**
     * Asks the camera for the path of every file on its storage, over its own protocol on
     * Wi-Fi port 6666 (GetFileList, command 13). The OSC camera.listFiles command is refused by
     * a GO 3S with disabledCommand, and its folder listing over HTTP with 403.
     */
    private suspend fun listCameraPaths(
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null
    ): List<String> = withCameraFiles(hostIp, network) { files ->
        val paths = files.list() ?: throw IOException("The camera did not give its file list")
        Log.i(TAG, "The camera listed ${paths.size} files")
        paths
    }

    // Runs [block] over direct control's link to the camera's port 6666, or over one opened for it
    // and closed afterwards. One at a time: a GO 3S drops the link it has when a second one is opened.
    private suspend fun <T> withCameraFiles(
        hostIp: String,
        network: Network?,
        background: Boolean = false,
        block: suspend (CameraFileClient) -> T
    ): T {
        if (!background) foregroundWaiters.incrementAndGet()
        try {
            return cameraLink.withLock {
                awaitFilePort()
                directLink(hostIp)?.let { return@withLock block(CameraFileClient(TransportCommandChannel(it))) }
                // Own scope so a write + read-back inside NonCancellable keeps its socket reader alive
                val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val client = openLink(hostIp, network)
                try {
                    client.connect(clientScope)
                    block(CameraFileClient(TransportCommandChannel(client)))
                } finally {
                    client.disconnect()
                    clientScope.cancel()
                }
            }
        } finally {
            if (!background) foregroundWaiters.decrementAndGet()
        }
    }

    /**
     * Checks each unchecked video clip in [files] in short sessions over port 6666, newest first,
     * correcting any whose stored GPS start time was saved late. Yields between clips when a list
     * read, details sheet, delete or download is waiting.
     */
    suspend fun checkGpsStarts(
        files: List<CameraMediaFile>,
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null,
        onCorrected: (CameraMediaFile) -> Unit
    ) = withContext(Dispatchers.IO) {
        val pending = files.filter { file ->
            val path = file.cameraPaths.firstOrNull()
            path != null && ClipGpsStart.isCandidatePath(path) && !checkedGpsClips.contains(file.name)
        }
        if (pending.isEmpty()) return@withContext

        var index = 0
        var consecutiveNoAnswers = 0
        while (index < pending.size) {
            currentCoroutineContext().ensureActive()
            while (foregroundWaiters.get() > 0) {
                delay(BACKGROUND_YIELD_MS)
            }
            var stopPass = false
            try {
                withCameraFiles(hostIp, network, background = true) { client ->
                    var inSession = 0
                    val sessionStartNs = System.nanoTime()
                    while (index < pending.size && inSession < GPS_CHECK_SESSION_CLIPS) {
                        if (inSession > 0 && (foregroundWaiters.get() > 0 ||
                                System.nanoTime() - sessionStartNs >= GPS_CHECK_SESSION_MAX_NS)
                        ) {
                            break
                        }
                        currentCoroutineContext().ensureActive()
                        val file = pending[index]
                        if (checkedGpsClips.contains(file.name)) {
                            index++
                            continue
                        }
                        val path = file.cameraPaths.first()
                        val result = client.correctGpsStart(path)
                        // Record the result before any cancellation check so a completed write+readback is kept
                        handleGpsStartResult(file, result, onCorrected)
                        index++
                        inSession++
                        when (result) {
                            GpsStartCheckResult.CameraBusy -> {
                                stopPass = true
                                break
                            }
                            GpsStartCheckResult.NoAnswer,
                            GpsStartCheckResult.WriteUnconfirmed -> {
                                consecutiveNoAnswers++
                                if (consecutiveNoAnswers >= MAX_CONSECUTIVE_NO_ANSWERS) {
                                    stopPass = true
                                }
                                // Close this link so the next session opens a fresh one if we continue
                                break
                            }
                            else -> consecutiveNoAnswers = 0
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "GPS start check session failed", e)
                return@withContext
            }
            if (stopPass) return@withContext
            if (index < pending.size) yield()
        }
    }

    /**
     * Checks one clip's GPS start time before its HTTP download begins, so the phone receives the
     * corrected file. Skips at once if the file port is busy or the clip was already looked at,
     * and never fails the download. It holds it up for 2.5 s at most, or up to 6 s longer when the
     * camera stops answering during a write (3 s each for the write and for reading it back).
     */
    suspend fun checkClipGpsStartBeforeDownload(
        file: CameraMediaFile,
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null,
        onCorrected: (CameraMediaFile) -> Unit
    ) = withContext(Dispatchers.IO) {
        val path = file.cameraPaths.firstOrNull() ?: return@withContext
        if (!ClipGpsStart.isCandidatePath(path) || checkedGpsClips.contains(file.name)) return@withContext
        if (isFilePortBusy()) return@withContext
        val portFree = withTimeoutOrNull(PORT_FREE_PROBE_MS) {
            awaitFilePort()
            true
        } ?: return@withContext
        if (!portFree) return@withContext

        try {
            withTimeoutOrNull(PRE_DOWNLOAD_TIMEOUT_MS) {
                withCameraFiles(hostIp, network, background = false) { client ->
                    if (checkedGpsClips.contains(file.name)) return@withCameraFiles
                    val result = client.correctGpsStart(path)
                    handleGpsStartResult(file, result, onCorrected)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Pre-download GPS start check failed for ${file.name}", e)
        }
    }

    private fun handleGpsStartResult(
        file: CameraMediaFile,
        result: GpsStartCheckResult,
        onCorrected: (CameraMediaFile) -> Unit
    ) {
        if (result.markChecked) {
            checkedGpsClips.markChecked(file.name)
        }
        when (result) {
            is GpsStartCheckResult.Corrected -> {
                Log.i(
                    TAG,
                    "Corrected GPS start of ${file.name}: ${result.oldStartMs} -> ${result.newStartMs} " +
                        "(GPS ${result.firstGpsMs}..${result.lastGpsMs})"
                )
                checkedGpsClips.forgetUnconfirmed(file.name)
                onCorrected(file)
            }
            GpsStartCheckResult.WriteUnconfirmed -> {
                Log.w(TAG, "GPS start of ${file.name} sent, but not read back")
                checkedGpsClips.rememberUnconfirmed(file.name)
            }
            GpsStartCheckResult.Fine -> checkedGpsClips.settleUnconfirmed(file.name) {
                Log.i(TAG, "GPS start of ${file.name} was corrected when it could not be read back")
                onCorrected(file)
            }
            GpsStartCheckResult.CameraBusy ->
                Log.i(TAG, "Skipped GPS start write for ${file.name}: camera is capturing")
            GpsStartCheckResult.StillBeingWritten ->
                Log.i(TAG, "Deferred GPS start check for ${file.name}: clip still being written")
            GpsStartCheckResult.NoAnswer ->
                Log.w(TAG, "GPS start check got no answer for ${file.name}")
            is GpsStartCheckResult.Refused ->
                Log.w(TAG, "Camera refused GPS start check for ${file.name} (status ${result.status})")
            GpsStartCheckResult.NotTaken ->
                Log.w(TAG, "Camera answered the GPS start write for ${file.name} but kept the old one")
            is GpsStartCheckResult.PutBack ->
                Log.e(TAG, "Camera stored something else than the GPS start sent for ${file.name}; old metadata put back: ${result.restored}")
            GpsStartCheckResult.NoGps,
            GpsStartCheckResult.NotApplicable -> Unit
        }
    }

    /**
     * Deletes [files] from the camera's card: each one's own paths there, so a clip goes with
     * its low-resolution copy. A photo's DNG goes with its JPG by itself. The result says which
     * paths the camera no longer lists; it answers 200 even for a file it then keeps.
     */
    suspend fun deleteCameraFiles(
        files: List<CameraMediaFile>,
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null
    ): CameraDeleteResult = withContext(Dispatchers.IO) {
        val paths = files.flatMap { it.cameraPaths }
        try {
            withCameraFiles(hostIp, network) { it.delete(paths) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Could not delete from the camera", e)
            CameraDeleteResult.NoAnswer
        }
    }

    /**
     * What the camera says about one of its files: the size its HTTP server gives (the metadata's
     * own figure is rounded down to a megabyte) and the details in its metadata record. Either
     * is null when the camera does not give it.
     */
    suspend fun cameraFileInfo(
        file: CameraMediaFile,
        hostIp: String = CameraWifiConnector.DEFAULT_CAMERA_IP,
        network: Network? = null
    ): CameraFileInfo = withContext(Dispatchers.IO) {
        val size = try {
            val request = Request.Builder().url(file.fileUrl).head().header("User-Agent", "Open360/1.0").build()
            httpClient.newCall(request).execute().use { response ->
                response.header("Content-Length")?.toLongOrNull()?.takeIf { response.isSuccessful && it > 0 }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "No size for ${file.name}", e)
            null
        }
        val details = file.cameraPaths.firstOrNull()?.let { path ->
            try {
                withCameraFiles(hostIp, network) { it.details(path) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "No details for ${file.name}", e)
                null
            }
        }
        CameraFileInfo(size, details)
    }

    /**
     * A small picture of a file on the camera: the first frame of a video's low-resolution
     * copy, or the thumbnail in a photo's EXIF data. The camera has no thumbnail command of its
     * own (a GO 3S answers GetMiniThumbnail with "unknown msg code"). Null when there is none.
     */
    suspend fun loadCameraThumbnail(file: CameraMediaFile): Bitmap? {
        thumbnails.get(file.fileUrl)?.let { return it }
        return thumbnailFetches.withPermit {
            withContext(Dispatchers.IO) {
                thumbnails.get(file.fileUrl) ?: try {
                    val bitmap = if (file.isVideo) videoFrame(file.previewUrl ?: file.fileUrl) else photoThumbnail(file.fileUrl)
                    bitmap?.also { thumbnails.put(file.fileUrl, it) }
                } catch (e: Exception) {
                    Log.w(TAG, "No thumbnail for ${file.name}", e)
                    null
                }
            }
        }
    }

    private fun videoFrame(url: String): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(url, emptyMap())
            return extractFrame(retriever)
        } finally {
            retriever.release()
        }
    }

    /** Loads and caches a thumbnail for a downloaded or USB/SAF clip or photo. */
    suspend fun loadLocalThumbnail(file: CameraMediaFile): Bitmap? {
        val key = file.playableUri
        thumbnails.get(key)?.let { return it }
        return thumbnailFetches.withPermit {
            withContext(Dispatchers.IO) {
                thumbnails.get(key) ?: try {
                    val bitmap = if (file.isVideo) localVideoThumbnail(file) else localPhotoThumbnail(file)
                    bitmap?.also { thumbnails.put(key, it) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "No local thumbnail for ${file.name}", e)
                    null
                }
            }
        }
    }

    private fun extractFrame(retriever: MediaMetadataRetriever): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMBNAIL_SIZE, THUMBNAIL_SIZE)
        }
        val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val scale = THUMBNAIL_SIZE.toFloat() / maxOf(frame.width, frame.height)
        return frame.scale(
            (frame.width * scale).toInt().coerceAtLeast(1),
            (frame.height * scale).toInt().coerceAtLeast(1)
        )
    }

    private fun localVideoThumbnail(file: CameraMediaFile): Bitmap? {
        val contentUri = file.contentUri?.toUri()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && contentUri?.scheme == "content") {
            try {
                return context.contentResolver.loadThumbnail(
                    contentUri,
                    Size(THUMBNAIL_SIZE, THUMBNAIL_SIZE),
                    null
                )
            } catch (_: Exception) {
                // Fall back to MediaMetadataRetriever (e.g. SAF document URIs)
            }
        }
        val retriever = MediaMetadataRetriever()
        try {
            when {
                file.localPath != null -> retriever.setDataSource(file.localPath)
                contentUri != null -> retriever.setDataSource(context, contentUri)
                else -> return null
            }
            return extractFrame(retriever)
        } finally {
            retriever.release()
        }
    }

    private fun localPhotoThumbnail(file: CameraMediaFile): Bitmap? {
        val contentUri = file.contentUri?.toUri()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && contentUri?.scheme == "content") {
            try {
                return context.contentResolver.loadThumbnail(
                    contentUri,
                    Size(THUMBNAIL_SIZE, THUMBNAIL_SIZE),
                    null
                )
            } catch (_: Exception) {
                // Fall back to BitmapFactory
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openLocalStream(file)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        var sample = 1
        while (longest / sample > THUMBNAIL_SIZE * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return openLocalStream(file)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun openLocalStream(file: CameraMediaFile): InputStream? {
        file.localPath?.let { path ->
            val f = File(path)
            if (f.exists()) return FileInputStream(f)
        }
        val uri = file.contentUri?.toUri() ?: return null
        return if (uri.scheme == "file") {
            uri.path?.let { FileInputStream(File(it)) }
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }

    private fun photoThumbnail(url: String): Bitmap? {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${PHOTO_HEADER_BYTES - 1}")
            .header("User-Agent", "Open360/1.0")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val header = response.body?.byteStream()?.use { it.readNBytesCompat(PHOTO_HEADER_BYTES) } ?: return null
            return ExifInterface(ByteArrayInputStream(header)).thumbnailBitmap
        }
    }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read == -1) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Scans local storage (Download/Open360 on Android 10+ and app-specific downloads/tracks
     * directories) for downloaded videos, photos, and their companion GPX and FIT files.
     */
    suspend fun getLocalFiles(): List<CameraMediaFile> = withContext(Dispatchers.IO) {
        val phone = findPhoneFiles()
        phone.media.map { media ->
            val base = media.baseNameWithoutExtension
            val gpx = phone.gpx[base]
            media.copy(
                hasCompanionGpx = gpx != null,
                gpxSummary = gpx?.let { summaryOf(it) },
                companionGpxUri = gpx?.uri?.toString(),
                companionFitUri = phone.fit[base]?.toString()
            )
        }
    }

    /** Looks through the app's folders on the phone, reading none of the files. */
    private fun findPhoneFiles(): PhoneFiles {
        val startedAt = SystemClock.elapsedRealtime()
        val files = mutableListOf<CameraMediaFile>()
        val gpxMap = mutableMapOf<String, GpxFile>()
        val fitMap = mutableMapOf<String, Uri>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.IS_PENDING} = 0"
            val selectionArgs = arrayOf("%$FOLDER%")

            try {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val size = cursor.getLong(sizeCol)
                        val dateSec = cursor.getLong(dateCol)
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)

                        if (name.endsWith(".gpx", ignoreCase = true)) {
                            gpxMap[name.substringBeforeLast(".")] = GpxFile(uri, size, dateSec)
                        } else if (name.endsWith(".fit", ignoreCase = true)) {
                            fitMap[name.substringBeforeLast(".")] = uri
                        } else if (isMediaFile(name)) {
                            files.add(
                                CameraMediaFile(
                                    name = name,
                                    fileUrl = uri.toString(),
                                    contentUri = uri.toString(),
                                    sizeBytes = size,
                                    dateTime = CameraFileList.parseDateTimeFromName(name) ?: dateSec.toString(),
                                    isVideo = isVideoFile(name),
                                    isImported = true
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error querying MediaStore for local files", e)
            }
        }

        // Check app-specific downloads (used on API 26-28) and tracks directories without storage permissions
        val dirsToCheck = listOfNotNull(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, FOLDER) },
            context.getExternalFilesDir(null)?.let { File(it, "tracks") }
        )

        for (dir in dirsToCheck) {
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.forEach { file ->
                    val name = file.name
                    if (name.endsWith(".gpx", ignoreCase = true)) {
                        val base = name.substringBeforeLast(".")
                        if (!gpxMap.containsKey(base)) {
                            gpxMap[base] = GpxFile(Uri.fromFile(file), file.length(), file.lastModified())
                        }
                    } else if (name.endsWith(".fit", ignoreCase = true)) {
                        val base = name.substringBeforeLast(".")
                        if (!fitMap.containsKey(base)) {
                            fitMap[base] = Uri.fromFile(file)
                        }
                    } else if (isMediaFile(name)) {
                        val base = name.substringBeforeLast(".")
                        if (files.none { it.baseNameWithoutExtension == base }) {
                            files.add(
                                CameraMediaFile(
                                    name = name,
                                    fileUrl = Uri.fromFile(file).toString(),
                                    localPath = file.absolutePath,
                                    contentUri = Uri.fromFile(file).toString(),
                                    sizeBytes = file.length(),
                                    dateTime = CameraFileList.parseDateTimeFromName(name) ?: (file.lastModified() / 1000).toString(),
                                    isVideo = isVideoFile(name),
                                    isImported = true
                                )
                            )
                        }
                    }
                }
            }
        }

        gpxFiles = gpxMap
        Log.i(TAG, "Found ${files.size} clips and photos and ${gpxMap.size} tracks on the phone in ${SystemClock.elapsedRealtime() - startedAt} ms")
        return PhoneFiles(files, gpxMap, fitMap)
    }

    /**
     * Scans an external directory or USB OTG drive granted via Storage Access Framework (SAF).
     */
    suspend fun getUsbFiles(treeUri: Uri): List<CameraMediaFile> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
        val mediaDocs = mutableListOf<DocumentFile>()
        val gpxMap = mutableMapOf<String, Uri>()
        val fitMap = mutableMapOf<String, Uri>()

        // Look in Camera01 subfolder if present, or search root
        val targetFolder = findDcimCameraFolder(root) ?: root

        for (doc in targetFolder.listFiles()) {
            val name = doc.name ?: continue
            when {
                name.endsWith(".gpx", ignoreCase = true) -> gpxMap[name.substringBeforeLast(".")] = doc.uri
                name.endsWith(".fit", ignoreCase = true) -> fitMap[name.substringBeforeLast(".")] = doc.uri
                isMediaFile(name) -> mediaDocs.add(doc)
            }
        }

        // Pair .lrv previews with their full clips via CameraFileList, keeping USB URIs
        val usbByName = mediaDocs.associateBy { it.name!! }
        val paired = CameraFileList.toMediaFiles(usbByName.keys.toList(), "usb://")
        val localFiles = getLocalFiles().associateBy { it.baseNameWithoutExtension }

        paired.mapNotNull { entry ->
            val doc = usbByName[entry.name] ?: return@mapNotNull null
            val previewName = entry.previewUrl?.substringAfterLast('/')
            val previewDoc = previewName?.let { usbByName[it] }
            val base = entry.baseNameWithoutExtension
            val localMatch = localFiles[base]
            val gpxUri = gpxMap[base] ?: localMatch?.companionGpxUri?.toUri() ?: findLocalCompanionUri(base, ".gpx")
            val fitUri = fitMap[base] ?: localMatch?.companionFitUri?.toUri() ?: findLocalCompanionUri(base, ".fit")
            val summary = localMatch?.gpxSummary ?: gpxUri?.let { readGpxSummary(it) }
            val fallbackTime = (doc.lastModified() / 1000).takeIf { it > 0 }?.toString().orEmpty()
            CameraMediaFile(
                name = entry.name,
                fileUrl = doc.uri.toString(),
                contentUri = doc.uri.toString(),
                sizeBytes = doc.length(),
                dateTime = entry.dateTime.ifEmpty { fallbackTime },
                isVideo = entry.isVideo,
                isImported = localMatch != null,
                hasCompanionGpx = gpxUri != null,
                gpxSummary = summary,
                companionGpxUri = gpxUri?.toString(),
                companionFitUri = fitUri?.toString(),
                previewUrl = previewDoc?.uri?.toString()
            )
        }
    }

    /**
     * Downloads a file from the camera's HTTP server over Wi-Fi directly into Download/Open360/.
     */
    suspend fun downloadCameraFile(
        file: CameraMediaFile,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit
    ): Result<Uri> = withContext(Dispatchers.IO) {
        var destinationUri: Uri? = null
        var finalized = false
        try {
            val request = Request.Builder()
                .url(file.fileUrl)
                .header("User-Agent", "Open360/1.0")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code} downloading ${file.name}"))
                }
                val body = response.body ?: return@withContext Result.failure(Exception("Empty body"))
                val totalBytes = if (body.contentLength() > 0) body.contentLength() else file.sizeBytes

                val dest = createDestinationUri(file.name, file.isVideo)
                destinationUri = dest
                val out = context.contentResolver.openOutputStream(dest)
                    ?: throw IOException("Could not open output stream for ${file.name}")

                out.use { outputStream ->
                    body.byteStream().use { inputStream ->
                        copyStreamWithProgress(inputStream, outputStream, totalBytes, onProgress)
                    }
                }

                checkedGpsClips.forgetUnconfirmed(file.name)
                finalizeDownloadUri(dest)
                finalized = true
                Result.success(dest)
            }
        } catch (e: Exception) {
            if (!finalized) deleteUnfinalizedUri(destinationUri)
            if (e is CancellationException) throw e
            Log.e(TAG, "Download failed for ${file.name}", e)
            Result.failure(e)
        }
    }

    /**
     * Copies a file from USB OTG (SAF DocumentFile) into local Download/Open360/.
     */
    suspend fun importFromUsb(
        sourceUri: Uri,
        name: String,
        sizeBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): Result<Uri> = withContext(Dispatchers.IO) {
        var destinationUri: Uri? = null
        var finalized = false
        try {
            val dest = createDestinationUri(name, isVideoFile(name))
            destinationUri = dest
            val inStream = context.contentResolver.openInputStream(sourceUri)
                ?: throw IOException("Could not open source stream")
            val outStream = context.contentResolver.openOutputStream(dest)
                ?: throw IOException("Could not open destination stream")

            inStream.use { input ->
                outStream.use { output ->
                    copyStreamWithProgress(input, output, sizeBytes, onProgress)
                }
            }

            checkedGpsClips.forgetUnconfirmed(name)
            finalizeDownloadUri(dest)
            finalized = true
            Result.success(dest)
        } catch (e: Exception) {
            if (!finalized) deleteUnfinalizedUri(destinationUri)
            if (e is CancellationException) throw e
            Log.e(TAG, "USB Import failed for $name", e)
            Result.failure(e)
        }
    }

    private fun deleteUnfinalizedUri(uri: Uri?) {
        if (uri == null) return
        try {
            if (uri.scheme == "content") {
                context.contentResolver.delete(uri, null, null)
            } else {
                uri.path?.let { File(it).delete() }
            }
        } catch (_: Exception) {}
    }

    suspend fun deleteLocalFile(file: CameraMediaFile): Boolean = withContext(Dispatchers.IO) {
        try {
            if (file.contentUri != null) {
                val uri = file.contentUri.toUri()
                if (uri.scheme == "content") {
                    return@withContext context.contentResolver.delete(uri, null, null) > 0
                }
            }
            if (file.localPath != null) {
                return@withContext File(file.localPath).delete()
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete file ${file.name}", e)
            false
        }
    }

    private fun findDcimCameraFolder(root: DocumentFile): DocumentFile? {
        val dcim = root.findFile("DCIM") ?: root
        return dcim.findFile("Camera01") ?: dcim
    }

    private fun createDestinationUri(name: String, isVideo: Boolean): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            return context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore refused to create file $name")
        } else {
            val downloadsRoot = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, Environment.DIRECTORY_DOWNLOADS)
            val dir = File(downloadsRoot, FOLDER).apply {
                mkdirs()
            }
            val target = File(dir, name)
            return Uri.fromFile(target)
        }
    }

    private fun finalizeDownloadUri(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }
    }

    private suspend fun copyStreamWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        var bytesReadTotal = 0L
        var read: Int
        var lastReported = 0L

        while (input.read(buffer).also { read = it } != -1) {
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, read)
            bytesReadTotal += read

            // Throttle progress updates to avoid flooding UI threads
            if (bytesReadTotal - lastReported >= 256 * 1024 || bytesReadTotal == totalBytes) {
                lastReported = bytesReadTotal
                onProgress(bytesReadTotal, totalBytes)
            }
        }
        output.flush()
    }

    private fun readGpxSummary(uri: Uri): GpxTrackSummary? {
        return try {
            val stream = if (uri.scheme == "file") {
                FileInputStream(File(uri.path ?: return null))
            } else {
                context.contentResolver.openInputStream(uri) ?: return null
            }
            stream.use { GpxParser.parse(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GPX at $uri", e)
            null
        }
    }

    private fun findLocalCompanionUri(baseName: String, extension: String): Uri? {
        val targetName = "$baseName$extension"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.Downloads._ID)
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.IS_PENDING} = 0"
            val selectionArgs = arrayOf(targetName, "%$FOLDER%")
            try {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    }
                }
            } catch (_: Exception) {}
        }

        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { downloadsDir ->
            val appDownloadsFile = File(File(downloadsDir, FOLDER), targetName)
            if (appDownloadsFile.exists()) return Uri.fromFile(appDownloadsFile)
        }

        context.getExternalFilesDir(null)?.let { filesRoot ->
            val appDirFile = File(File(filesRoot, "tracks"), targetName)
            if (appDirFile.exists()) return Uri.fromFile(appDirFile)
        }

        return null
    }

    private fun isMediaFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".insv") ||
                lower.endsWith(".lrv") || lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg")
    }

    private fun isVideoFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".insv") || lower.endsWith(".lrv")
    }
}
