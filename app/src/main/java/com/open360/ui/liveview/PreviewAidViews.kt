package com.open360.ui.liveview

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Grid3x3
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.open360.core.control.CameraZoom
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.rememberPressScale

/** Thirds grid drawn over the picture; the caller gives it the picture's own box. */
@Composable
internal fun PreviewGrid(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val color = Color.White.copy(alpha = 0.45f)
        val stroke = 1.dp.toPx()
        for (i in 1..2) {
            val x = size.width * i / 3f
            drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
            val y = size.height * i / 3f
            drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
        }
    }
}

/** The seconds left, large and centred, on a soft dark disc behind the digit only. */
@Composable
internal fun PreviewCountdownNumeral(seconds: Int, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(112.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.35f))
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = seconds.toString(),
            style = MaterialTheme.typography.displayLarge.merge(TabularFigures),
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
            softWrap = false
        )
    }
}

/** Grid on and off; [onDark] for the fullscreen preview, where the colours are fixed. */
@Composable
internal fun PreviewGridToggle(
    gridOn: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onDark: Boolean = false
) {
    IconToggleButton(
        checked = gridOn,
        onCheckedChange = { onToggle() },
        modifier = modifier,
        colors = if (onDark) {
            IconButtonDefaults.iconToggleButtonColors(
                contentColor = Color.White,
                checkedContentColor = MaterialTheme.colorScheme.primary
            )
        } else {
            IconButtonDefaults.iconToggleButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                checkedContentColor = MaterialTheme.colorScheme.primary
            )
        }
    ) {
        Icon(imageVector = Icons.Default.Grid3x3, contentDescription = "Grid")
    }
}

/**
 * The camera's zoom as compact choices, the one equal to [zoom] selected. A zoom that is none of
 * the choices is written out beside them. Nothing is drawn while [zoom] is null.
 */
@Composable
internal fun PreviewZoomChoices(
    zoom: Int?,
    enabled: Boolean,
    onZoom: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onDark: Boolean = false
) {
    if (zoom == null) return
    Row(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CameraZoom.choices.forEach { choice ->
            val isSelected = choice == zoom
            val interaction = remember { MutableInteractionSource() }
            val pressScale by rememberPressScale(interaction, targetScale = 0.97f)
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .selectable(
                        selected = isSelected,
                        enabled = enabled && !isSelected,
                        role = Role.RadioButton,
                        interactionSource = interaction,
                        indication = null,
                        onClick = { onZoom(choice) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = CircleShape,
                    color = when {
                        isSelected -> MaterialTheme.colorScheme.primary
                        onDark -> Color.Black.copy(alpha = 0.55f)
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = when {
                        isSelected -> MaterialTheme.colorScheme.onPrimary
                        onDark -> Color.White
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    border = if (isSelected) {
                        null
                    } else {
                        BorderStroke(
                            width = 1.dp,
                            color = if (onDark) {
                                Color.White.copy(alpha = 0.24f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            }
                        )
                    },
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                            alpha = if (!enabled && !isSelected) 0.45f else 1f
                        }
                ) {
                    Text(
                        text = CameraZoom.label(choice),
                        style = MaterialTheme.typography.labelMedium.merge(TabularFigures),
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        // The pill is taller than its label, which is centred in it
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .wrapContentHeight()
                    )
                }
            }
        }
        if (zoom !in CameraZoom.choices) {
            Text(
                text = CameraZoom.label(zoom),
                style = MaterialTheme.typography.labelMedium.merge(TabularFigures),
                color = if (onDark) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}

/**
 * The Live View toolbar's aids row: zoom on the left (absent until the camera reports one, and in
 * a mode that does not use it), after it the [summary] in a toolbar of one row, grid on the right,
 * or in the middle without the zoom when [centerGridAlone], and the camera's note on a zoom change
 * as one line under it. The row is as tall as its tallest part whether or not the zoom shows.
 */
@Composable
internal fun PreviewAidsRow(
    aids: PreviewAidsUi,
    onToggleGrid: () -> Unit,
    onZoom: (Int) -> Unit,
    modifier: Modifier = Modifier,
    centerGridAlone: Boolean = false,
    summary: String? = null
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (centerGridAlone && aids.zoom == null) {
                Arrangement.Center
            } else {
                Arrangement.SpaceBetween
            }
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PreviewZoomChoices(
                    zoom = aids.zoom,
                    enabled = aids.zoomEnabled && !aids.zoomBusy,
                    onZoom = onZoom,
                    // With large words they may be wider than their row
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                )
                if (summary != null) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.labelMedium.merge(TabularFigures),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                }
            }
            PreviewGridToggle(gridOn = aids.gridOn, onToggle = onToggleGrid)
        }
        aids.zoomNotice?.let { notice ->
            Text(
                text = notice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}
