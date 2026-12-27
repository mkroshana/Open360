package com.open360.ui.footage

import android.app.Application
import android.graphics.Bitmap
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.open360.core.model.CameraMediaFile
import com.open360.core.repository.FootageRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

import android.content.Context
import androidx.core.net.toUri
import com.open360.core.ble.GpsRemoteBleManager
import com.open360.core.connection.ConnectionPreferences
import com.open360.core.control.CameraFileDetailLines
import com.open360.core.control.CameraInfoLine
import com.open360.core.model.CameraTransportMode
import com.open360.core.network.CameraWifiConnector
import com.open360.core.network.CameraWifiResolver
import com.open360.core.network.CameraWifiStatus
import com.open360.core.protocol.CameraTransportClient

enum class FootageTab(val title: String) {
    CAMERA("Camera Wi-Fi"),
    DOWNLOADED("Downloaded"),
    USB("USB / Folder")
}

data class FootageUiState(
    val currentTab: FootageTab = FootageTab.CAMERA,
    val cameraFiles: List<CameraMediaFile> = emptyList(),
    val downloadedFiles: List<CameraMediaFile> = emptyList(),
    val usbFiles: List<CameraMediaFile> = emptyList(),
    val usbTreeUri: Uri? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    // What went wrong when the camera's list was last read, null when it worked; shown as errorMessage
    val listProblem: String? = null,
    val downloadProgressMap: Map<String, Float> = emptyMap(),
    val activePlayerFile: CameraMediaFile? = null,
    val wifiStatus: CameraWifiStatus = CameraWifiStatus.IDLE,
    val wifiSsid: String? = null,
    val wifiStatusMessage: String? = null,
    val cameraFilter: CameraFileFilter = CameraFileFilter.ALL,
    val isSelecting: Boolean = false,
    // File URLs of the selected camera files
    val selectedCameraFiles: Set<String> = emptySet(),
    // Names of the files waiting for their turn to download, in order
    val queuedDownloads: List<String> = emptyList(),
    val isDeleting: Boolean = false,
    // A neutral message, apart from errorMessage
    val notice: String? = null,
    // Clips whose GPS start time was corrected on the camera (file name -> whether a copy with the wrong one is on the phone)
    val gpsStartCorrected: Map<String, Boolean> = emptyMap(),
    val detailsFile: CameraMediaFile? = null,
    // The details sheet's lines; null while they are being read
    val detailLines: List<CameraInfoLine>? = null
) {
    /** The notice banner to show: an explicit [notice] first, then any undismissed GPS start corrections. */
    val shownNotice: String?
        get() = notice ?: CameraFileActions.gpsStartCorrectedNotice(gpsStartCorrected)
}

private data class CameraTarget(val host: String, val network: Network?)

// Whether the camera is recording, and from when, on the elapsed clock, its last file is on its list
private data class CaptureState(val isCapturing: Boolean = false, val listedFromMs: Long = 0L)

class FootageViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = FootageRepository(application)
    val wifiConnector = CameraWifiConnector(application)

    // The Bluetooth link to the camera, set by the activity. The camera gives its Wi-Fi password over it.
    var cameraLink: GpsRemoteBleManager? = null
    var connectionPreferences: ConnectionPreferences? = null

    /** Waits until Live View has closed its link, set by the activity: the camera's file port takes one at a time. */
    var awaitFilePort: suspend () -> Unit by repository::awaitFilePort

    /** True while Live View holds or is closing port 6666, set by the activity. */
    var isFilePortBusy: () -> Boolean by repository::isFilePortBusy

    /** Direct control's link to that port, set by the activity: used when there is one, and left open. */
    var directLink: suspend (hostIp: String) -> CameraTransportClient? by repository::directLink

    private val _uiState = MutableStateFlow(FootageUiState())
    val uiState: StateFlow<FootageUiState> = _uiState.asStateFlow()

    private var downloadJobs = mutableMapOf<String, Job>()
    private var joinJob: Job? = null
    private val cameraListing = RepeatedRead(viewModelScope) { readCameraFiles() }
    private val phoneListing = RepeatedRead(viewModelScope) { readPhoneFiles() }
    private val listGeneration = MutableStateFlow(0L)

    // Downloads that ended since the last reading of the camera's list began, which it may have missed:
    // where each file is on the phone, by its URL on the camera
    private val savedSinceReading = mutableMapOf<String, String>()

    private var camera = CameraPresence()
    private val capture = MutableStateFlow(CaptureState())

    // Cleared when the app joins the Wi-Fi by itself, so that one refused or not found is not asked for again
    private var mayJoinByItself = true

    // Camera downloads waiting for their turn, run one at a time by queueRunner
    private val downloadQueue = ArrayDeque<CameraMediaFile>()
    private var queueRunner: Job? = null
    private var detailsJob: Job? = null
    private var gpxSummariesJob: Job? = null

    init {
        loadDownloadedFiles()

        // Sync Wi-Fi connector state into FootageUiState
        viewModelScope.launch {
            wifiConnector.status.collect { status ->
                if (status == CameraWifiStatus.CONNECTED) mayJoinByItself = true
                _uiState.update { state ->
                    val stillLoading = if (status == CameraWifiStatus.FAILED ||
                        status == CameraWifiStatus.DISCONNECTED ||
                        status == CameraWifiStatus.IDLE) false else state.isLoading
                    state.copy(wifiStatus = status, isLoading = stillLoading)
                }
            }
        }
        viewModelScope.launch {
            wifiConnector.activeSsid.collect { ssid ->
                _uiState.update { it.copy(wifiSsid = ssid) }
            }
        }
        viewModelScope.launch {
            wifiConnector.statusMessage.collect { msg ->
                _uiState.update { it.copy(wifiStatusMessage = msg) }
            }
        }
    }

    /** Called once when the Footage screen enters composition. */
    fun onScreenEntered() {
        val state = _uiState.value
        when (state.currentTab) {
            FootageTab.CAMERA -> {
                if (state.cameraFiles.isEmpty() && !state.isLoading) {
                    if (wifiConnector.checkAndBindExistingCameraNetwork()) {
                        loadCameraFiles()
                    } else {
                        connectCameraWifi()
                    }
                }
            }
            FootageTab.DOWNLOADED -> loadDownloadedFiles()
            FootageTab.USB -> state.usbTreeUri?.let { loadUsbFiles(it) }
        }
    }

    /** Told of every change in the camera, whichever screen is open. */
    fun onCameraChanged(now: CameraPresence) {
        val before = camera
        camera = now
        if (now.isOn && !before.isOn) mayJoinByItself = true
        val listedFromMs = if (CameraListUpdates.hasCaptured(before, now)) {
            SystemClock.elapsedRealtime() + CameraListUpdates.SAVING_MS
        } else {
            capture.value.listedFromMs
        }
        capture.value = CaptureState(now.isCapturing, listedFromMs)
    }

    /**
     * Keeps the camera's list up to date, for as long as it is on screen: reads it when it comes up and
     * after each recording or photo, once that is on it, and leaves the camera alone while it records.
     * Once the list has been read, checks unchecked clips for a wrong GPS start time in the background.
     */
    suspend fun keepCameraListUpToDate() = coroutineScope {
        val gpsCheckGen = MutableStateFlow(0L)
        launch {
            capture.collectLatest {
                if (it.isCapturing) {
                    gpsCheckGen.value = 0L
                } else {
                    delay(it.listedFromMs - SystemClock.elapsedRealtime())
                    updateCameraList()
                }
            }
        }
        launch {
            listGeneration.drop(1).collect { gen ->
                if (!capture.value.isCapturing) {
                    gpsCheckGen.value = gen
                }
            }
        }
        launch {
            gpsCheckGen.collectLatest { gen ->
                if (gen > 0L && !capture.value.isCapturing) {
                    checkListedClipsGpsStart()
                }
            }
        }
    }

    private suspend fun checkListedClipsGpsStart() {
        val files = _uiState.value.cameraFiles
        if (files.isEmpty()) return
        val target = cameraTarget()
        repository.checkGpsStarts(files, target.host, target.network, ::onClipGpsStartCorrected)
    }

    private fun onClipGpsStartCorrected(file: CameraMediaFile) {
        _uiState.update { state ->
            val onPhone = state.cameraFiles.firstOrNull { it.fileUrl == file.fileUrl }?.isImported
                ?: file.isImported
            state.copy(gpsStartCorrected = state.gpsStartCorrected + (file.name to onPhone))
        }
    }

    private fun updateCameraList() {
        val state = _uiState.value
        val isStation = connectionPreferences?.settings?.value?.preferredTransport == CameraTransportMode.WIFI_STATION
        val update = CameraListUpdates.next(
            camera = camera,
            hasFiles = state.cameraFiles.isNotEmpty(),
            isReading = state.isLoading,
            isJoining = wifiConnector.status.value == CameraWifiStatus.CONNECTING,
            mayJoin = mayJoinByItself,
            isJoined = { wifiConnector.checkAndBindExistingCameraNetwork(allowStationMode = isStation) }
        )
        when (update) {
            ListUpdate.READ -> loadCameraFiles()
            ListUpdate.JOIN_WIFI -> {
                mayJoinByItself = false
                connectCameraWifi()
            }
            ListUpdate.NONE -> Unit
        }
    }

    fun selectTab(tab: FootageTab) {
        _uiState.update {
            if (tab == FootageTab.CAMERA) it.copy(currentTab = tab)
            else it.copy(currentTab = tab, isSelecting = false, selectedCameraFiles = emptySet())
        }
        when (tab) {
            FootageTab.CAMERA -> {
                if (_uiState.value.cameraFiles.isEmpty()) {
                    if (wifiConnector.checkAndBindExistingCameraNetwork()) {
                        loadCameraFiles()
                    } else {
                        connectCameraWifi()
                    }
                }
            }
            FootageTab.DOWNLOADED -> loadDownloadedFiles()
            FootageTab.USB -> {
                val tree = _uiState.value.usbTreeUri
                if (tree != null) {
                    loadUsbFiles(tree)
                }
            }
        }
    }

    /**
     * Refreshes the media list for whichever tab is currently active.
     */
    fun refreshCurrentTab() {
        val settings = connectionPreferences?.settings?.value
        val isStation = settings?.preferredTransport == CameraTransportMode.WIFI_STATION
        when (_uiState.value.currentTab) {
            FootageTab.CAMERA -> {
                clearError()
                if (isStation || wifiConnector.boundNetwork != null || wifiConnector.checkAndBindExistingCameraNetwork(allowStationMode = isStation)) {
                    loadCameraFiles()
                } else {
                    connectCameraWifi()
                }
            }
            FootageTab.DOWNLOADED -> loadDownloadedFiles()
            FootageTab.USB -> _uiState.value.usbTreeUri?.let { loadUsbFiles(it) }
        }
    }

    /**
     * Joins the camera's Wi-Fi using Connection Methods settings (manual SSID/password or Station IP),
     * BLE-supplied credentials, or legacy `"88888888"` default fallback. Then reads the camera's list.
     */
    fun connectCameraWifi() {
        if (joinJob?.isActive == true) return
        joinJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val settings = connectionPreferences?.settings?.value
            val transport = settings?.preferredTransport ?: CameraTransportMode.WIFI_SOFTAP
            if (transport == CameraTransportMode.WIFI_STATION) {
                wifiConnector.checkAndBindExistingCameraNetwork(allowStationMode = true)
                loadCameraFiles()
                return@launch
            }

            val link = cameraLink
            val info = link?.requestWifiInfo() ?: link?.getSavedWifiInfo()
            val creds = CameraWifiResolver.resolveCredentials(
                manualSsid = settings?.manualWifiSsid,
                manualPassword = settings?.manualWifiPassword,
                bleSsid = info?.ssid,
                blePassword = info?.password,
                model = link?.state?.value?.resolvedModel ?: settings?.selectedModelOverride
            )
            if (creds == null) {
                showListProblem("Camera Wi-Fi SSID unknown. Connect over Bluetooth once, or enter SSID/password in Connection Methods.")
                return@launch
            }

            // Shares a join that direct control has under way: a second request would end it
            if (wifiConnector.ensureConnected(creds.ssid, creds.password).isSuccess) {
                loadCameraFiles()
            } else {
                showListProblem("Camera Wi-Fi (${creds.ssid}) not reached. Make sure the camera is on.")
            }
        }
    }

    fun openWifiSettings(context: Context) {
        wifiConnector.openWifiSettings(context)
    }

    // The camera's address and the network that reaches it
    private fun cameraTarget(): CameraTarget {
        val settings = connectionPreferences?.settings?.value
        val endpoint = CameraWifiResolver.resolveEndpoint(
            transportMode = settings?.preferredTransport ?: CameraTransportMode.WIFI_SOFTAP,
            customHostIp = settings?.stationHostIp,
            discoveredGatewayIp = wifiConnector.getBoundGatewayIp()
        )
        return CameraTarget(endpoint.host, wifiConnector.boundNetwork)
    }

    /** Reads the camera's file list. Asked for while it is being read, it is read once more after that. */
    fun loadCameraFiles() {
        // Android reports the camera's Wi-Fi as joined on a thread of its own
        viewModelScope.launch { cameraListing.request() }
    }

    private suspend fun readCameraFiles() {
        val target = cameraTarget()
        savedSinceReading.clear()
        _uiState.update { it.copy(isLoading = true) }
        val result = repository.fetchCameraFiles(target.host, target.network)
        if (result.isSuccess) {
            val files = CameraFileActions.withDownloaded(result.getOrDefault(emptyList()), savedSinceReading)
            _uiState.update { state ->
                val urls = files.map { it.fileUrl }.toSet()
                val hasFiles = state.cameraFiles.isNotEmpty() && files.isNotEmpty()
                state.copy(
                    cameraFiles = files,
                    // A file the camera no longer lists cannot stay selected
                    selectedCameraFiles = state.selectedCameraFiles.filter { it in urls }.toSet(),
                    gpsStartCorrected = CameraFileActions.correctedAfterReading(state.gpsStartCorrected, files),
                    isLoading = false,
                    errorMessage = CameraFileActions.messageAfterReading(state.errorMessage, state.listProblem, null, hasFiles),
                    listProblem = null
                )
            }
            gpxSummariesJob?.cancel()
            gpxSummariesJob = viewModelScope.launch { files.forEach { addGpxSummary(it) } }
            listGeneration.value += 1L
        } else {
            showListProblem("Could not reach camera on ${target.host}. Connect Wi-Fi or adjust Connection Methods.")
        }
    }

    // The listed file's track has no figures until it has been read, which takes a while for many
    private suspend fun addGpxSummary(file: CameraMediaFile) {
        if (!file.hasCompanionGpx || file.gpxSummary != null) return
        val summary = repository.gpxSummary(file) ?: return
        fun CameraMediaFile.withSummary() = if (fileUrl == file.fileUrl) copy(gpxSummary = summary) else this
        _uiState.update { state ->
            state.copy(
                cameraFiles = state.cameraFiles.map { it.withSummary() },
                activePlayerFile = state.activePlayerFile?.withSummary()
            )
        }
    }

    private fun showListProblem(problem: String) {
        _uiState.update {
            it.copy(
                isLoading = false,
                errorMessage = CameraFileActions.messageAfterReading(
                    it.errorMessage, it.listProblem, problem, hasFiles = it.cameraFiles.isNotEmpty()
                ),
                listProblem = problem
            )
        }
    }

    fun setCameraFilter(filter: CameraFileFilter) {
        _uiState.update { state ->
            val shownUrls = CameraFileActions.shown(state.cameraFiles, filter).map { it.fileUrl }.toSet()
            state.copy(
                cameraFilter = filter,
                selectedCameraFiles = state.selectedCameraFiles.filter { it in shownUrls }.toSet()
            )
        }
    }

    fun startSelecting(file: CameraMediaFile? = null) {
        _uiState.update {
            it.copy(
                isSelecting = true,
                selectedCameraFiles = if (file != null) it.selectedCameraFiles + file.fileUrl else it.selectedCameraFiles
            )
        }
    }

    fun toggleSelected(file: CameraMediaFile) {
        _uiState.update {
            val selected = it.selectedCameraFiles
            it.copy(
                selectedCameraFiles = if (file.fileUrl in selected) selected - file.fileUrl else selected + file.fileUrl
            )
        }
    }

    /** Selects every file the filter shows, or clears the selection when they all are selected. */
    fun selectAllShown() {
        _uiState.update { state ->
            val shownUrls = CameraFileActions.shown(state.cameraFiles, state.cameraFilter).map { it.fileUrl }.toSet()
            val allSelected = shownUrls.isNotEmpty() && state.selectedCameraFiles.containsAll(shownUrls)
            state.copy(selectedCameraFiles = if (allSelected) emptySet() else shownUrls)
        }
    }

    fun stopSelecting() {
        _uiState.update { it.copy(isSelecting = false, selectedCameraFiles = emptySet()) }
    }

    /** Reads the files on the phone. Asked for while they are being read, they are read once more after that. */
    fun loadDownloadedFiles() = phoneListing.request()

    private suspend fun readPhoneFiles() {
        val list = repository.getLocalFiles()
        _uiState.update {
            it.copy(
                downloadedFiles = list,
                // A copy saved since this reading began may be missing from it: the next one tells which are gone
                gpsStartCorrected = if (phoneListing.isAskedAgain) it.gpsStartCorrected
                else CameraFileActions.correctedAfterReadingPhone(it.gpsStartCorrected, list)
            )
        }
    }

    fun setUsbTree(uri: Uri) {
        _uiState.update { it.copy(usbTreeUri = uri) }
        loadUsbFiles(uri)
    }

    fun loadUsbFiles(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val list = repository.getUsbFiles(uri)
            _uiState.update {
                it.copy(
                    usbFiles = list,
                    isLoading = false
                )
            }
        }
    }

    /** Puts a camera file in the download queue. One file downloads at a time. */
    fun downloadCameraFile(file: CameraMediaFile) {
        clearError()
        enqueueDownload(file)
    }

    /** Queues the selected files that are not on the phone yet, in list order, and leaves selection mode. */
    fun downloadSelected() {
        clearError()
        val state = _uiState.value
        CameraFileActions.toDownload(state.cameraFiles, state.selectedCameraFiles).forEach { enqueueDownload(it) }
        stopSelecting()
    }

    private fun enqueueDownload(file: CameraMediaFile) {
        val state = _uiState.value
        if (state.downloadProgressMap.containsKey(file.name) || file.name in state.queuedDownloads) return
        downloadQueue.addLast(file)
        _uiState.update { it.copy(queuedDownloads = it.queuedDownloads + file.name) }
        if (queueRunner?.isActive != true) {
            queueRunner = viewModelScope.launch {
                while (true) {
                    val next = downloadQueue.removeFirstOrNull() ?: break
                    _uiState.update { it.copy(queuedDownloads = it.queuedDownloads - next.name) }
                    // A child job, so cancelling one file leaves the queue running
                    val job = launch { runCameraDownload(next) }
                    downloadJobs[next.name] = job
                    job.join()
                }
            }
        }
    }

    private suspend fun runCameraDownload(file: CameraMediaFile) {
        _uiState.update {
            it.copy(downloadProgressMap = it.downloadProgressMap + (file.name to 0.0f))
        }
        try {
            if (!camera.isCapturing) {
                val target = cameraTarget()
                repository.checkClipGpsStartBeforeDownload(file, target.host, target.network, ::onClipGpsStartCorrected)
            }
            val result = repository.downloadCameraFile(file) { bytesRead, totalBytes ->
                if (totalBytes > 0) {
                    val progress = (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    _uiState.update {
                        it.copy(downloadProgressMap = it.downloadProgressMap + (file.name to progress))
                    }
                }
            }
            val saved = result.getOrNull()
            if (saved != null) {
                // Shown at once: reading the camera's list again to find the file on the phone can take seconds
                savedSinceReading[file.fileUrl] = saved.toString()
                _uiState.update { it.copy(cameraFiles = CameraFileActions.withDownloaded(it.cameraFiles, savedSinceReading)) }
                loadDownloadedFiles()
            } else {
                _uiState.update {
                    it.copy(errorMessage = "Download failed: ${result.exceptionOrNull()?.message}")
                }
            }
        } finally {
            downloadJobs.remove(file.name)
            _uiState.update {
                it.copy(downloadProgressMap = it.downloadProgressMap - file.name)
            }
        }
    }

    fun importUsbFile(file: CameraMediaFile) {
        val uriStr = file.contentUri ?: return
        if (_uiState.value.downloadProgressMap.containsKey(file.name)) return

        val job = viewModelScope.launch {
            _uiState.update {
                it.copy(downloadProgressMap = it.downloadProgressMap + (file.name to 0.0f))
            }
            try {
                val result = repository.importFromUsb(
                    sourceUri = uriStr.toUri(),
                    name = file.name,
                    sizeBytes = file.sizeBytes
                ) { bytesRead, totalBytes ->
                    if (totalBytes > 0) {
                        val progress = (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                        _uiState.update {
                            it.copy(downloadProgressMap = it.downloadProgressMap + (file.name to progress))
                        }
                    }
                }

                if (result.isSuccess) {
                    loadDownloadedFiles()
                    val tree = _uiState.value.usbTreeUri
                    if (tree != null) loadUsbFiles(tree)
                } else {
                    _uiState.update {
                        it.copy(errorMessage = "Import failed: ${result.exceptionOrNull()?.message}")
                    }
                }
            } finally {
                downloadJobs.remove(file.name)
                _uiState.update {
                    it.copy(downloadProgressMap = it.downloadProgressMap - file.name)
                }
            }
        }
        downloadJobs[file.name] = job
    }

    /** Takes a file out of the queue, or cancels it if it is the one downloading. */
    fun cancelTransfer(fileName: String) {
        downloadQueue.removeAll { it.name == fileName }
        downloadJobs.remove(fileName)?.cancel()
        _uiState.update {
            it.copy(
                downloadProgressMap = it.downloadProgressMap - fileName,
                queuedDownloads = it.queuedDownloads - fileName
            )
        }
    }

    fun deleteSelectedFromCamera() {
        val state = _uiState.value
        deleteFromCamera(state.cameraFiles.filter { it.fileUrl in state.selectedCameraFiles })
    }

    fun deleteFromCamera(files: List<CameraMediaFile>) {
        if (files.isEmpty() || _uiState.value.isDeleting) return
        files.forEach { cancelTransfer(it.name) }
        _uiState.update { it.copy(isDeleting = true) }
        val target = cameraTarget()
        viewModelScope.launch {
            try {
                val result = repository.deleteCameraFiles(files, target.host, target.network)
                val outcome = CameraFileActions.deleteOutcome(files, result)
                val urls = files.map { it.fileUrl }.toSet()
                _uiState.update {
                    it.copy(
                        notice = outcome.notice,
                        errorMessage = outcome.error,
                        // The copy on the phone may be the only one now, so nothing asks for it to be deleted
                        gpsStartCorrected = it.gpsStartCorrected - files.map { file -> file.name }.toSet(),
                        isSelecting = false,
                        selectedCameraFiles = emptySet(),
                        detailsFile = it.detailsFile?.takeUnless { open -> open.fileUrl in urls },
                        detailLines = if (it.detailsFile?.fileUrl in urls) null else it.detailLines
                    )
                }
                if (_uiState.value.detailsFile == null) detailsJob?.cancel()
            } finally {
                _uiState.update { it.copy(isDeleting = false) }
            }
            // Earlier batches may be gone even after a refusal, so the list is read again whatever happened
            cameraListing.restart()
        }
    }

    fun showDetails(file: CameraMediaFile) {
        detailsJob?.cancel()
        _uiState.update { it.copy(detailsFile = file, detailLines = null) }
        val target = cameraTarget()
        detailsJob = viewModelScope.launch {
            val info = repository.cameraFileInfo(file, target.host, target.network)
            val size = info.sizeBytes?.let { file.copy(sizeBytes = it).formattedSize }
            val lines = CameraFileDetailLines.lines(info.details, size, file.isVideo)
            _uiState.update {
                // Closed, or another file opened, meanwhile
                if (it.detailsFile?.fileUrl == file.fileUrl) it.copy(detailLines = lines) else it
            }
        }
    }

    fun closeDetails() {
        detailsJob?.cancel()
        _uiState.update { it.copy(detailsFile = null, detailLines = null) }
    }

    fun dismissNotice() {
        _uiState.update { state ->
            if (state.notice != null) state.copy(notice = null)
            else state.copy(gpsStartCorrected = emptyMap())
        }
    }

    fun deleteDownloadedFile(file: CameraMediaFile) {
        viewModelScope.launch {
            repository.deleteLocalFile(file)
            loadDownloadedFiles()
            if (wifiConnector.boundNetwork != null || _uiState.value.cameraFiles.isNotEmpty()) {
                loadCameraFiles()
            }
            val tree = _uiState.value.usbTreeUri
            if (tree != null && _uiState.value.usbFiles.isNotEmpty()) {
                loadUsbFiles(tree)
            }
        }
    }

    /** A thumbnail for a file on the camera, or null when it has none. */
    suspend fun cameraThumbnail(file: CameraMediaFile): Bitmap? = repository.loadCameraThumbnail(file)

    /** A thumbnail for a downloaded or USB file, or null when none could be read. */
    suspend fun localThumbnail(file: CameraMediaFile): Bitmap? = repository.loadLocalThumbnail(file)

    fun playFile(file: CameraMediaFile) {
        _uiState.update { it.copy(activePlayerFile = file) }
        viewModelScope.launch { addGpxSummary(file) }
    }

    fun closePlayer() {
        _uiState.update { it.copy(activePlayerFile = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        wifiConnector.disconnect()
    }
}
