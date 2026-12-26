@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.open360.ui.footage

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.open360.core.model.CameraMediaFile
import com.open360.core.network.CameraWifiStatus
import com.open360.ui.LowWindow
import com.open360.ui.fitWidth
import com.open360.ui.scrollIfLow
import com.open360.ui.theme.BlurBehindDialog
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.PillSegmentOption
import com.open360.ui.theme.PillSegmentedControl
import com.open360.ui.theme.SurfaceCard
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.middleEllipsize
import com.open360.ui.theme.pluralize
import com.open360.ui.theme.rememberPressScale
import com.open360.ui.theme.rememberReducedMotion
import com.open360.ui.underGestureBar
import kotlin.math.roundToInt

/**
 * Camera, Downloaded and USB as a recessed capsule segmented control, matching Video/Photo on the
 * Remote screen.
 */
@Composable
fun FootageTabSegmentedControl(
    currentTab: FootageTab,
    onTabSelected: (FootageTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val tabs = FootageTab.entries
    PillSegmentedControl(
        options = tabs.map { tab ->
            PillSegmentOption(
                when (tab) {
                    FootageTab.CAMERA -> "Camera"
                    FootageTab.DOWNLOADED -> "Downloaded"
                    FootageTab.USB -> "USB"
                }
            )
        },
        selectedIndex = tabs.indexOf(currentTab).coerceAtLeast(0),
        onSelect = { index -> onTabSelected(tabs[index]) },
        role = Role.Tab,
        minHeight = 46.dp,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
fun FootageScreen(
    viewModel: FootageViewModel,
    modifier: Modifier = Modifier,
    isSpeedMph: Boolean = false,
    lowWindow: LowWindow? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var pendingDeleteFile by remember { mutableStateOf<CameraMediaFile?>(null) }
    var pendingCameraDelete by remember { mutableStateOf<List<CameraMediaFile>?>(null) }

    BackHandler(enabled = uiState.isSelecting && uiState.currentTab == FootageTab.CAMERA) {
        viewModel.stopSelecting()
    }

    val safFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            viewModel.setUsbTree(uri)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.onScreenEntered()
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (uiState.currentTab == FootageTab.CAMERA) {
        LaunchedEffect(viewModel, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.keepCameraListUpToDate() }
        }
    }

    val bannerError = uiState.errorMessage?.takeIf {
        uiState.currentTab != FootageTab.CAMERA || uiState.cameraFiles.isNotEmpty()
    }

    // In a low window what stands above a list gives way to it while it is scrolled down, and is back
    // with the first scroll up, for another list, and when it has something to say
    val aboveList = TopAppBarDefaults.enterAlwaysScrollBehavior(
        state = remember(lowWindow != null, uiState.currentTab, uiState.cameraFilter, bannerError, uiState.shownNotice) {
            TopAppBarState(-Float.MAX_VALUE, 0f, 0f)
        },
        snapAnimationSpec = if (rememberReducedMotion()) snap() else tween(200, easing = EaseOutCubic)
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .then(if (lowWindow != null) Modifier.nestedScroll(aboveList.nestedScrollConnection) else Modifier)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (lowWindow != null) Modifier.givesWay(aboveList.state) else Modifier)
                .fitWidth(lowWindow, FILES_WIDTH)
        ) {
            FootageTabSegmentedControl(
                currentTab = uiState.currentTab,
                onTabSelected = { viewModel.selectTab(it) },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )

            if (bannerError != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = bannerError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { viewModel.clearError() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss error",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            uiState.shownNotice?.let { notice ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (notice.startsWith("Deleted")) Icons.Default.Check else Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { viewModel.dismissNotice() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss message",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            if (uiState.currentTab == FootageTab.USB) {
                UsbFolderCard(
                    selectedUri = uiState.usbTreeUri,
                    onPickFolder = { safFolderLauncher.launch(null) }
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when (uiState.currentTab) {
                FootageTab.CAMERA -> CameraWifiTabContent(
                    files = uiState.cameraFiles,
                    isLoading = uiState.isLoading,
                    wifiStatus = uiState.wifiStatus,
                    wifiSsid = uiState.wifiSsid,
                    wifiStatusMessage = uiState.wifiStatusMessage,
                    downloadedCount = uiState.downloadedFiles.size,
                    errorMessage = uiState.errorMessage,
                    downloadProgressMap = uiState.downloadProgressMap,
                    isSpeedMph = isSpeedMph,
                    onConnectWifi = { viewModel.connectCameraWifi() },
                    onOpenWifiSettings = { viewModel.openWifiSettings(context) },
                    onSelectDownloadedTab = { viewModel.selectTab(FootageTab.DOWNLOADED) },
                    onPlay = { viewModel.playFile(it) },
                    onDownload = { viewModel.downloadCameraFile(it) },
                    onCancelTransfer = { viewModel.cancelTransfer(it.name) },
                    cameraFilter = uiState.cameraFilter,
                    isSelecting = uiState.isSelecting,
                    selectedFiles = uiState.selectedCameraFiles,
                    queuedDownloads = uiState.queuedDownloads,
                    isDeleting = uiState.isDeleting,
                    onFilterChange = viewModel::setCameraFilter,
                    onStartSelecting = { viewModel.startSelecting(it) },
                    onToggleSelected = viewModel::toggleSelected,
                    onSelectAll = viewModel::selectAllShown,
                    onStopSelecting = viewModel::stopSelecting,
                    onDownloadSelected = viewModel::downloadSelected,
                    onRequestDelete = { pendingCameraDelete = it },
                    onDetails = viewModel::showDetails,
                    loadThumbnail = viewModel::cameraThumbnail,
                    lowWindow = lowWindow
                )

                FootageTab.DOWNLOADED -> DownloadedTabContent(
                    files = uiState.downloadedFiles,
                    isSpeedMph = isSpeedMph,
                    onPlay = { viewModel.playFile(it) },
                    onShare = { shareMedia(context, it) },
                    onDelete = { pendingDeleteFile = it },
                    loadThumbnail = viewModel::localThumbnail,
                    lowWindow = lowWindow
                )

                FootageTab.USB -> UsbTabContent(
                    files = uiState.usbFiles,
                    selectedUri = uiState.usbTreeUri,
                    isLoading = uiState.isLoading,
                    downloadProgressMap = uiState.downloadProgressMap,
                    isSpeedMph = isSpeedMph,
                    onPlay = { viewModel.playFile(it) },
                    onImport = { viewModel.importUsbFile(it) },
                    onCancelTransfer = { viewModel.cancelTransfer(it.name) },
                    loadThumbnail = viewModel::localThumbnail,
                    lowWindow = lowWindow
                )
            }

            uiState.activePlayerFile?.let { mediaFile ->
                FootagePlayerDialog(
                    file = mediaFile,
                    isSpeedMph = isSpeedMph,
                    onDismiss = { viewModel.closePlayer() }
                )
            }
        }
    }

    uiState.detailsFile?.let { detailsFile ->
        CameraFileDetailsSheet(
            file = detailsFile,
            lines = uiState.detailLines,
            isDeleting = uiState.isDeleting,
            onDelete = { pendingCameraDelete = listOf(detailsFile) },
            onDismiss = { viewModel.closeDetails() },
            lowWindow = lowWindow
        )
    }

    pendingCameraDelete?.let { picked ->
        val filesToDelete = CameraFileActions.asListed(picked, uiState.cameraFiles)
        AlertDialog(
            onDismissRequest = { pendingCameraDelete = null },
            title = { Text("Delete From Camera?") },
            text = {
                BlurBehindDialog()
                Text(
                    text = CameraFileActions.deleteQuestion(filesToDelete),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteFromCamera(filesToDelete)
                        pendingCameraDelete = null
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCameraDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingDeleteFile?.let { fileToDelete ->
        AlertDialog(
            onDismissRequest = { pendingDeleteFile = null },
            title = { Text("Delete File?") },
            text = {
                BlurBehindDialog()
                Text("Remove ${fileToDelete.name} from downloaded footage?")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteDownloadedFile(fileToDelete)
                        pendingDeleteFile = null
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteFile = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

// LoadingIndicator, LinearWavyProgressIndicator
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CameraWifiTabContent(
    files: List<CameraMediaFile>,
    isLoading: Boolean,
    wifiStatus: CameraWifiStatus,
    wifiSsid: String?,
    wifiStatusMessage: String?,
    downloadedCount: Int,
    errorMessage: String?,
    downloadProgressMap: Map<String, Float>,
    isSpeedMph: Boolean,
    onConnectWifi: () -> Unit,
    onOpenWifiSettings: () -> Unit,
    onSelectDownloadedTab: () -> Unit,
    onPlay: (CameraMediaFile) -> Unit,
    onDownload: (CameraMediaFile) -> Unit,
    onCancelTransfer: (CameraMediaFile) -> Unit,
    cameraFilter: CameraFileFilter,
    isSelecting: Boolean,
    selectedFiles: Set<String>,
    queuedDownloads: List<String>,
    isDeleting: Boolean,
    onFilterChange: (CameraFileFilter) -> Unit,
    onStartSelecting: (CameraMediaFile?) -> Unit,
    onToggleSelected: (CameraMediaFile) -> Unit,
    onSelectAll: () -> Unit,
    onStopSelecting: () -> Unit,
    onDownloadSelected: () -> Unit,
    onRequestDelete: (List<CameraMediaFile>) -> Unit,
    onDetails: (CameraMediaFile) -> Unit,
    loadThumbnail: suspend (CameraMediaFile) -> Bitmap?,
    lowWindow: LowWindow?
) {
    if (wifiStatus == CameraWifiStatus.CONNECTING && files.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scrollIfLow(lowWindow, rememberScrollState())
                .fitWidth(lowWindow)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            SurfaceCard {
                Column(
                    modifier = Modifier
                        .fitWidth(lowWindow)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    LoadingIndicator(modifier = Modifier.size(48.dp))
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Connecting to Camera Wi-Fi",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = wifiStatusMessage ?: "Requesting connection to ${wifiSsid ?: "camera AP"}...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "If Android asks to connect, tap Connect on the system prompt.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    OutlinedButton(onClick = onOpenWifiSettings) {
                        Text(text = "Open Wi-Fi Settings")
                    }
                }
            }
        }
        return
    }

    if (isLoading && files.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scrollIfLow(lowWindow, rememberScrollState()),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LoadingIndicator()
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Loading Camera Footage...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    if ((errorMessage != null || wifiStatus == CameraWifiStatus.FAILED || wifiStatus == CameraWifiStatus.IDLE) && files.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .fitWidth(lowWindow)
                .padding(20.dp)
                .padding(bottom = lowWindow.underGestureBar),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SurfaceCard {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Wifi,
                        contentDescription = "Wi-Fi",
                        modifier = Modifier.size(44.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Camera Wi-Fi Connection",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "High-speed Wi-Fi streams and downloads clips directly from the camera. You can also import recordings over USB-C in the Local tab.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                MaterialTheme.shapes.medium
                            )
                            .padding(12.dp)
                    ) {
                        Text(
                            text = "1. Connect over Bluetooth for automatic Wi-Fi credentials, or set a manual Wi-Fi SSID/password or Station IP in Connection Methods.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "2. Tap Connect Wi-Fi (or join the camera AP in Wi-Fi Settings) once camera Wi-Fi is active.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (errorMessage != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onConnectWifi,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Connect Wi-Fi",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenWifiSettings,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Wi-Fi Settings",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (downloadedCount > 0) {
                        Spacer(modifier = Modifier.height(16.dp))
                        FilledTonalButton(
                            onClick = onSelectDownloadedTab,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "View ${pluralize(downloadedCount, "Downloaded Clip", "Downloaded Clips")}",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
        return
    }

    if (files.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scrollIfLow(lowWindow, rememberScrollState())
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Default.VideoLibrary,
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "No Media Files Found",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Record videos or photos with the camera to view them here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    CameraFileList(
        files = files,
        filter = cameraFilter,
        isSelecting = isSelecting,
        selected = selectedFiles,
        queued = queuedDownloads,
        downloadProgressMap = downloadProgressMap,
        isDeleting = isDeleting,
        isSpeedMph = isSpeedMph,
        onFilterChange = onFilterChange,
        onStartSelecting = onStartSelecting,
        onToggle = onToggleSelected,
        onSelectAll = onSelectAll,
        onStopSelecting = onStopSelecting,
        onPlay = onPlay,
        onDownload = onDownload,
        onCancelTransfer = onCancelTransfer,
        onDownloadSelected = onDownloadSelected,
        onRequestDelete = onRequestDelete,
        onDetails = onDetails,
        loadThumbnail = loadThumbnail,
        lowWindow = lowWindow
    )
}

@Composable
private fun DownloadedTabContent(
    files: List<CameraMediaFile>,
    isSpeedMph: Boolean,
    onPlay: (CameraMediaFile) -> Unit,
    onShare: (CameraMediaFile) -> Unit,
    onDelete: (CameraMediaFile) -> Unit,
    loadThumbnail: suspend (CameraMediaFile) -> Bitmap?,
    lowWindow: LowWindow?
) {
    if (files.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scrollIfLow(lowWindow, rememberScrollState())
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Default.VideoLibrary,
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "No Downloaded Footage",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Download clips over Wi-Fi from the Camera tab or import footage directly from USB storage.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + lowWindow.underGestureBar)
    ) {
        items(files, key = { it.fileUrl }) { file ->
            MediaFileCard(
                file = file,
                isSpeedMph = isSpeedMph,
                primaryActionLabel = if (file.isVideo) "Play" else "View",
                onPrimaryAction = { onPlay(file) },
                onShare = { onShare(file) },
                onDelete = { onDelete(file) },
                loadThumbnail = loadThumbnail,
                lowWindow = lowWindow
            )
        }
    }
}

// LoadingIndicator, LinearWavyProgressIndicator
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UsbTabContent(
    files: List<CameraMediaFile>,
    selectedUri: Uri?,
    isLoading: Boolean,
    downloadProgressMap: Map<String, Float>,
    isSpeedMph: Boolean,
    onPlay: (CameraMediaFile) -> Unit,
    onImport: (CameraMediaFile) -> Unit,
    onCancelTransfer: (CameraMediaFile) -> Unit,
    loadThumbnail: suspend (CameraMediaFile) -> Bitmap?,
    lowWindow: LowWindow?
) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scrollIfLow(lowWindow, rememberScrollState()),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator()
            }
            return
        }

        if (selectedUri == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scrollIfLow(lowWindow, rememberScrollState())
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Usb,
                        contentDescription = "USB",
                        modifier = Modifier.size(56.dp),
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Import From USB-C or Local Folder",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Connect a USB-C camera drive (DCIM/Camera01) or choose any local folder (such as DCIM/Insta360Download) via Android's folder picker — no broad gallery permissions required.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
            return
        }

        if (files.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scrollIfLow(lowWindow, rememberScrollState())
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Usb,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "No Media Files Found in Folder",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Select the camera's DCIM/Camera01 directory or a local folder containing Insta360 clips (such as DCIM/Insta360Download).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + lowWindow.underGestureBar)
        ) {
            items(files, key = { it.fileUrl }) { file ->
                val progress = downloadProgressMap[file.name]
                MediaFileCard(
                    file = file,
                    downloadProgress = progress,
                    isSpeedMph = isSpeedMph,
                    primaryActionLabel = if (file.isVideo) "Play" else "View",
                    secondaryActionLabel = when {
                        progress != null -> "Cancel"
                        file.isImported -> "Imported"
                        else -> "Import"
                    },
                    secondaryActionEnabled = !file.isImported || progress != null,
                    onPrimaryAction = { onPlay(file) },
                    onSecondaryAction = {
                        if (progress != null) onCancelTransfer(file) else onImport(file)
                    },
                    loadThumbnail = loadThumbnail,
                    lowWindow = lowWindow
                )
            }
        }
    }
}

/** The folder whose files the USB part lists, and the button that picks it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UsbFolderCard(selectedUri: Uri?, onPickFolder: () -> Unit) {
    SurfaceCard(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp)
            ) {
                Text(
                    text = "USB-C Drive or Local Folder",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (selectedUri != null) {
                        "Folder Selected"
                    } else {
                        "Pick USB-C camera storage (DCIM/Camera01) or any local folder (e.g. DCIM/Insta360Download)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(onClick = onPickFolder, shapes = ButtonDefaults.shapes()) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = "Open Folder",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (selectedUri != null) "Change" else "Select",
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/** How wide the files get in a low window: a card's name, details and buttons fill that on one line. */
internal val FILES_WIDTH = 672.dp

/**
 * As high as what is in it less what [state] has scrolled away, which goes from the top. A finger on it
 * scrolls it too, as with large words it may leave the list no room for one.
 */
@Composable
private fun Modifier.givesWay(state: TopAppBarState): Modifier = clipToBounds()
    .scrollable(rememberScrollableState { 0f }, Orientation.Vertical)
    .layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        state.heightOffsetLimit = -placeable.height.toFloat()
        val height = (placeable.height + state.heightOffset).roundToInt().coerceAtLeast(0)
        layout(placeable.width, height) { placeable.place(0, height - placeable.height) }
    }

// LoadingIndicator, LinearWavyProgressIndicator
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MediaFileCard(
    file: CameraMediaFile,
    downloadProgress: Float? = null,
    isSpeedMph: Boolean = false,
    primaryActionLabel: String,
    secondaryActionLabel: String? = null,
    secondaryActionEnabled: Boolean = true,
    onPrimaryAction: () -> Unit,
    onSecondaryAction: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    // Camera tab only: waiting in the download queue, selection mode and the tools that go with it
    isQueued: Boolean = false,
    isSelecting: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelected: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onDetails: (() -> Unit)? = null,
    loadThumbnail: (suspend (CameraMediaFile) -> Bitmap?)? = null,
    lowWindow: LowWindow? = null
) {
    val cardInteraction = remember { MutableInteractionSource() }
    val cardScale by rememberPressScale(cardInteraction, targetScale = 0.985f)
    val currentLongPress by rememberUpdatedState(onLongPress)
    val cardModifier = when {
        isSelecting -> Modifier
            .graphicsLayer {
                scaleX = cardScale
                scaleY = cardScale
            }
            .selectable(
                selected = isSelected,
                interactionSource = cardInteraction,
                indication = null,
                role = Role.Checkbox,
                onClick = { onToggleSelected?.invoke() }
            )
        onLongPress != null -> Modifier
            .pointerInput(Unit) {
                detectTapGestures(onLongPress = { currentLongPress?.invoke() })
            }
            .semantics {
                onLongClick(label = "Select") {
                    currentLongPress?.invoke()
                    true
                }
            }
        else -> Modifier
    }

    // Compact action buttons, under the file's details or, where there is room, beside them
    val buttonsBeside = lowWindow?.fileButtonsBeside(LocalDensity.current.fontScale) == true
    val buttons: @Composable () -> Unit = {
        if (onShare != null) {
            IconButton(
                onClick = onShare,
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = "Share",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
        }

        if (secondaryActionLabel != null && onSecondaryAction != null) {
            OutlinedButton(
                onClick = onSecondaryAction,
                enabled = secondaryActionEnabled && !isSelecting,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp),
                shapes = ButtonDefaults.shapes()
            ) {
                val secondaryIcon = when {
                    downloadProgress != null || isQueued -> Icons.Default.Close
                    !secondaryActionEnabled && file.isImported -> Icons.Default.Check
                    else -> Icons.Default.Download
                }
                Icon(
                    imageVector = secondaryIcon,
                    contentDescription = secondaryActionLabel,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = secondaryActionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
        }

        FilledTonalButton(
            onClick = onPrimaryAction,
            enabled = !isSelecting,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            modifier = Modifier.heightIn(min = 40.dp),
            shapes = ButtonDefaults.shapes()
        ) {
            Icon(
                imageVector = if (file.isVideo) Icons.Default.PlayArrow else Icons.Default.Visibility,
                contentDescription = primaryActionLabel,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = primaryActionLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    SurfaceCard(modifier = Modifier.fitWidth(lowWindow, FILES_WIDTH - 32.dp).then(cardModifier)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Thumbnail with play overlay for video, tappable for videos and photos alike
                ThumbnailBox(
                    file = file,
                    onClick = if (isSelecting) null else onPrimaryAction,
                    onLongClick = if (isSelecting) null else onLongPress,
                    loadThumbnail = loadThumbnail
                )

                Spacer(modifier = Modifier.width(12.dp))

                // File metadata
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = middleEllipsize(file.name, 30),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = mediaSummary(file),
                        style = MaterialTheme.typography.bodySmall.merge(TabularFigures),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (file.hasCompanionGpx || file.hasCompanionFit) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Straighten,
                                contentDescription = "Route Tracked",
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            val summary = file.gpxSummary
                            val gpxLabel = when {
                                summary != null -> "${summary.formattedDistance(isSpeedMph)} (${summary.formattedDuration})"
                                file.hasCompanionGpx -> "GPX Route Tracked"
                                else -> null
                            }
                            val fitLabel = if (file.hasCompanionFit) "FIT" else null
                            val label = listOfNotNull(gpxLabel, fitLabel).joinToString(" • ")
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall.merge(TabularFigures),
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (buttonsBeside) {
                    Spacer(modifier = Modifier.width(8.dp))
                    buttons()
                }

                if (isSelecting) {
                    SelectionMark(isSelected)
                } else if (onDetails != null) {
                    IconButton(onClick = onDetails) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = "Details",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Delete action if available
                if (onDelete != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Delete",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // Progress bar if downloading/importing
            if (downloadProgress != null) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearWavyProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "${(downloadProgress * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall.merge(TabularFigures),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.End)
                )
            } else if (isQueued) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Queued",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!buttonsBeside) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    buttons()
                }
            }
        }
    }
}

/**
 * The line under a file's name: the date the camera gave it, its size when known (the camera's
 * file list has no sizes) and whether it is a video or a photo.
 */
internal fun mediaSummary(file: CameraMediaFile): String =
    listOfNotNull(
        file.displayDateTime,
        file.formattedSize.takeIf { file.sizeBytes > 0 },
        if (file.isVideo) "Video" else "Photo"
    ).joinToString(" • ")

@Composable
private fun ThumbnailBox(
    file: CameraMediaFile,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    loadThumbnail: (suspend (CameraMediaFile) -> Bitmap?)? = null
) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, file.fileUrl, loadThumbnail) {
        value = loadThumbnail?.invoke(file)?.asImageBitmap()
    }
    val reducedMotion = rememberReducedMotion()
    val thumbAlpha by animateFloatAsState(
        targetValue = if (bitmap != null) 1f else 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 120 else 180, easing = EaseOutCubic),
        label = "thumbFadeIn"
    )
    val thumbInteraction = remember { MutableInteractionSource() }
    val thumbScale by rememberPressScale(thumbInteraction, targetScale = 0.96f)

    Box(
        modifier = Modifier
            .size(68.dp)
            .graphicsLayer {
                scaleX = thumbScale
                scaleY = thumbScale
            }
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(
                if (onClick != null) {
                    Modifier.combinedClickable(
                        interactionSource = thumbInteraction,
                        indication = null,
                        onClick = onClick,
                        onLongClick = onLongClick
                    )
                } else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = file.name,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = thumbAlpha },
                contentScale = ContentScale.Crop
            )
            // Subtle play overlay for video playback
            if (file.isVideo) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.25f)),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = "Play",
                            modifier = Modifier.size(18.dp),
                            tint = Color.White
                        )
                    }
                }
            }
        } else {
            Icon(
                imageVector = if (file.isVideo) Icons.Default.Movie else Icons.Default.Photo,
                contentDescription = if (file.isVideo) "Video" else "Photo",
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun shareMedia(context: Context, file: CameraMediaFile) {
    val mimeType = if (file.isVideo) "video/*" else "image/*"
    shareUri(context, file.playableUri, mimeType, "Share Footage")
}

internal fun shareUri(context: Context, uriString: String, mimeType: String, title: String) {
    try {
        val rawUri = uriString.toUri()
        val shareableUri = if (rawUri.scheme == "file") {
            val filePath = rawUri.path ?: return
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(filePath))
        } else {
            rawUri
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, shareableUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, title))
    } catch (_: Exception) {
        Toast.makeText(context, "Unable to share this file", Toast.LENGTH_SHORT).show()
    }
}
