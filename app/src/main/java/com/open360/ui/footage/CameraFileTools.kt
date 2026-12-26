@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package com.open360.ui.footage

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.open360.core.control.CameraInfoLine
import com.open360.core.model.CameraMediaFile
import com.open360.ui.LowWindow
import com.open360.ui.besideCutout
import com.open360.ui.fitWidth
import com.open360.ui.scrollIfLow
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.middleEllipsize
import com.open360.ui.theme.rememberPressScale
import com.open360.ui.theme.rememberReducedMotion
import com.open360.ui.underGestureBar

/**
 * The Camera tab's files: a tools row (filter, select), the list, and while selecting a bar with
 * Download and Delete. [selected] holds file URLs; [queued] holds names waiting to download.
 */
@Composable
internal fun CameraFileList(
    files: List<CameraMediaFile>,
    filter: CameraFileFilter,
    isSelecting: Boolean,
    selected: Set<String>,
    queued: List<String>,
    downloadProgressMap: Map<String, Float>,
    isDeleting: Boolean,
    isSpeedMph: Boolean,
    onFilterChange: (CameraFileFilter) -> Unit,
    onStartSelecting: (CameraMediaFile?) -> Unit,
    onToggle: (CameraMediaFile) -> Unit,
    onSelectAll: () -> Unit,
    onStopSelecting: () -> Unit,
    onPlay: (CameraMediaFile) -> Unit,
    onDownload: (CameraMediaFile) -> Unit,
    onCancelTransfer: (CameraMediaFile) -> Unit,
    onDownloadSelected: () -> Unit,
    onRequestDelete: (List<CameraMediaFile>) -> Unit,
    onDetails: (CameraMediaFile) -> Unit,
    loadThumbnail: suspend (CameraMediaFile) -> Bitmap?,
    lowWindow: LowWindow? = null
) {
    val shown = remember(files, filter) { CameraFileActions.shown(files, filter) }
    val reducedMotion = rememberReducedMotion()

    val listState = rememberLazyListState()
    val top = ListTop(filter, shown.firstOrNull()?.fileUrl)
    val lastTop = remember { arrayOf(top) }
    // Before the list is laid out with its new files, so it is never seen at its old place
    SideEffect {
        val isAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        if (CameraFileActions.goesToTop(lastTop[0], top, isAtTop)) listState.requestScrollToItem(0)
        lastTop[0] = top
    }

    Column(modifier = Modifier.fillMaxSize()) {
        CameraFileToolsRow(
            filter = filter,
            isSelecting = isSelecting,
            selectedCount = selected.size,
            onFilterChange = onFilterChange,
            onStartSelecting = { onStartSelecting(null) },
            onSelectAll = onSelectAll,
            onStopSelecting = onStopSelecting,
            modifier = Modifier.fitWidth(lowWindow, FILES_WIDTH)
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (shown.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .scrollIfLow(lowWindow, rememberScrollState())
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when (filter) {
                            CameraFileFilter.PHOTOS -> "No photos on the camera."
                            CameraFileFilter.VIDEOS -> "No videos on the camera."
                            CameraFileFilter.ALL -> "No files on the camera."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        top = 8.dp,
                        end = 16.dp,
                        // The bar for the selected files is over the gesture bar while it is there
                        bottom = 16.dp + if (isSelecting) 0.dp else lowWindow.underGestureBar
                    )
                ) {
                    items(shown, key = { it.fileUrl }) { file ->
                        val progress = downloadProgressMap[file.name]
                        val isQueued = file.name in queued
                        MediaFileCard(
                            file = file,
                            downloadProgress = progress,
                            isSpeedMph = isSpeedMph,
                            // A clip not on the phone yet plays its low-resolution copy
                            primaryActionLabel = when {
                                !file.isVideo -> "View"
                                file.isImported -> "Play"
                                file.previewUrl != null -> "Preview"
                                else -> "Stream"
                            },
                            secondaryActionLabel = when {
                                progress != null || isQueued -> "Cancel"
                                file.isImported -> "Downloaded"
                                else -> "Download"
                            },
                            secondaryActionEnabled = !file.isImported || progress != null || isQueued,
                            onPrimaryAction = { onPlay(file) },
                            onSecondaryAction = {
                                if (progress != null || isQueued) onCancelTransfer(file) else onDownload(file)
                            },
                            isQueued = isQueued,
                            isSelecting = isSelecting,
                            isSelected = file.fileUrl in selected,
                            onToggleSelected = { onToggle(file) },
                            onLongPress = { onStartSelecting(file) },
                            onDetails = { onDetails(file) },
                            loadThumbnail = loadThumbnail,
                            lowWindow = lowWindow
                        )
                    }
                }
            }

            if (isDeleting) {
                // Taps are swallowed while the camera works
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        LoadingIndicator(modifier = Modifier.size(48.dp))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Deleting From Camera...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        val selectedFiles = files.filter { it.fileUrl in selected }
        AnimatedVisibility(
            visible = isSelecting,
            enter = fadeIn(tween(150, easing = EaseOutCubic)) +
                if (reducedMotion) androidx.compose.animation.EnterTransition.None
                else slideInVertically(tween(200, easing = EaseOutCubic)) { it / 2 },
            exit = fadeOut(tween(120, easing = EaseOutCubic)) +
                if (reducedMotion) androidx.compose.animation.ExitTransition.None
                else slideOutVertically(tween(150, easing = EaseOutCubic)) { it / 2 }
        ) {
            CameraSelectionBar(
                canDownload = CameraFileActions.toDownload(files, selected).isNotEmpty(),
                canDelete = selectedFiles.isNotEmpty() && !isDeleting,
                onDownload = onDownloadSelected,
                onDelete = { onRequestDelete(selectedFiles) },
                lowWindow = lowWindow
            )
        }
    }
}

/**
 * Filter chips and Select, or while selecting the count with All and Done. Both states have the
 * same height so the list below does not move.
 */
@Composable
private fun CameraFileToolsRow(
    filter: CameraFileFilter,
    isSelecting: Boolean,
    selectedCount: Int,
    onFilterChange: (CameraFileFilter) -> Unit,
    onStartSelecting: () -> Unit,
    onSelectAll: () -> Unit,
    onStopSelecting: () -> Unit,
    modifier: Modifier = Modifier
) {
    Crossfade(
        targetState = isSelecting,
        animationSpec = tween(120, easing = EaseOutCubic),
        label = "cameraToolsRow",
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
    ) { selecting ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selecting) {
                Text(
                    text = "$selectedCount Selected",
                    style = MaterialTheme.typography.titleSmall.merge(TabularFigures),
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onSelectAll) { Text("All") }
                TextButton(onClick = onStopSelecting) { Text("Done") }
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CameraFilterChip(
                        label = CameraFileFilter.ALL.label,
                        selected = filter == CameraFileFilter.ALL,
                        onClick = { onFilterChange(CameraFileFilter.ALL) }
                    )
                    CameraFilterChip(
                        label = CameraFileFilter.VIDEOS.label,
                        selected = filter == CameraFileFilter.VIDEOS,
                        onClick = { onFilterChange(CameraFileFilter.VIDEOS) }
                    )
                    CameraFilterChip(
                        label = CameraFileFilter.PHOTOS.label,
                        selected = filter == CameraFileFilter.PHOTOS,
                        onClick = { onFilterChange(CameraFileFilter.PHOTOS) }
                    )
                }
                TextButton(onClick = onStartSelecting) { Text("Select") }
            }
        }
    }
}

@Composable
private fun CameraFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val scale by rememberPressScale(interaction, targetScale = 0.96f)
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, softWrap = false) },
        leadingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize)
                )
            }
        } else null,
        interactionSource = interaction,
        modifier = Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    )
}

/** Download and Delete for the selected files, pinned to the bottom of the tab. */
@Composable
private fun CameraSelectionBar(
    canDownload: Boolean,
    canDelete: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    lowWindow: LowWindow?
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .fitWidth(lowWindow, FILES_WIDTH)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .padding(bottom = lowWindow.underGestureBar),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FilledTonalButton(
                onClick = onDownload,
                enabled = canDownload,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Download", maxLines = 1, softWrap = false)
            }
            Button(
                onClick = onDelete,
                enabled = canDelete,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Delete", maxLines = 1, softWrap = false)
            }
        }
    }
}

/** The mark in a card's trailing slot while selecting: a filled check when selected, an empty ring otherwise. */
@Composable
internal fun SelectionMark(selected: Boolean) {
    Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Crossfade(
            targetState = selected,
            animationSpec = tween(120, easing = EaseOutCubic),
            label = "selectionMark"
        ) { isSelected ->
            Icon(
                imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
            )
        }
    }
}

/**
 * What the camera says about one file: its name and date, then the lines read from the camera
 * ([lines] is null while they load), and a way to delete it from the card.
 */
@Composable
internal fun CameraFileDetailsSheet(
    file: CameraMediaFile,
    lines: List<CameraInfoLine>?,
    isDeleting: Boolean,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    lowWindow: LowWindow? = null
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.besideCutout(lowWindow),
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)
        ) {
            Text(
                text = middleEllipsize(file.name, 32),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = mediaSummary(file),
                style = MaterialTheme.typography.bodySmall.merge(TabularFigures),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .heightIn(min = 140.dp)
                    .padding(vertical = 12.dp),
                contentAlignment = if (lines.isNullOrEmpty()) Alignment.Center else Alignment.TopStart
            ) {
                when {
                    lines == null -> LoadingIndicator(modifier = Modifier.size(48.dp))
                    lines.isEmpty() -> Text(
                        text = "The camera gave no details for this file.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    else -> Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        lines.forEach { line ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = line.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(16.dp))
                                Text(
                                    text = line.value,
                                    style = MaterialTheme.typography.bodyMedium.merge(TabularFigures),
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            Button(
                onClick = onDelete,
                enabled = !isDeleting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Text("Delete From Camera", maxLines = 1, softWrap = false)
            }
        }
    }
}
