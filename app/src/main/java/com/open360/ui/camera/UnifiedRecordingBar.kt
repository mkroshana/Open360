package com.open360.ui.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.open360.core.ble.CameraMode
import com.open360.core.model.CaptureMode
import com.open360.core.ui.Insta360Icons
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.PillSegmentOption
import com.open360.ui.theme.PillSegmentedControl
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.rememberPressScale
import com.open360.ui.theme.rememberRecordingPulseAlpha
import com.open360.ui.theme.rememberReducedMotion
import com.open360.ui.theme.statusColors

/**
 * Sticky unified capture bar docked directly above the bottom navigation bar across every main tab.
 * Places capture mode selection and contextual status on the left column with a large, scaled
 * shutter button anchored full-height on the right side of the bar. In a low window it stands at the
 * window's end instead, [sideWidth] wide, as on a camera: the same controls from top to bottom, with
 * the shutter in the middle.
 */
@Composable
fun UnifiedRecordingBar(
    currentMode: CaptureMode,
    isRecording: Boolean,
    isStarting: Boolean,
    isStopping: Boolean,
    isTakingPhoto: Boolean,
    durationSeconds: Long,
    isConnected: Boolean,
    isAsleep: Boolean,
    isMovingLink: Boolean,
    recordingModeName: String?,
    cameraMode: CameraMode?,
    onModeSelected: (CaptureMode) -> Unit,
    onCameraModeSelected: (CameraMode) -> Unit,
    onShutterClick: () -> Unit,
    modifier: Modifier = Modifier,
    canOpenShootingSettings: Boolean = false,
    onOpenShootingSettings: () -> Unit = {},
    countdownSeconds: Int? = null,
    sideWidth: Dp? = null
) {
    val haptic = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val modeLocked = isRecording || isStarting || isStopping || isTakingPhoto || countdownSeconds != null
    val shownMode = cameraMode?.takeIf { it.isPhoto == (currentMode == CaptureMode.PHOTO) }
    val activeModeName = recordingModeName ?: shownMode?.label ?: currentMode.displayName
    val shutterEnabled = isConnected && !isAsleep && !isMovingLink
    val surfaceBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val pulseAlpha = rememberRecordingPulseAlpha(active = isRecording)
    val showSubModeStrip = cameraMode != null
    val atSide = sideWidth != null
    // At the side only the words fit when it is narrow or they are large
    val captureModeIcons = sideWidth == null || sideWidth / LocalDensity.current.fontScale >= 184.dp

    val recordingAlpha by animateFloatAsState(
        targetValue = if (isRecording) 1f else 0f,
        animationSpec = tween(if (isRecording) 160 else 110, easing = EaseOutCubic),
        label = "barRecordingAlpha"
    )

    val shootingSettingsShown = canOpenShootingSettings && !isRecording && countdownSeconds == null
    val settingsAlpha by animateFloatAsState(
        targetValue = if (shootingSettingsShown) 1f else 0f,
        animationSpec = tween(if (reducedMotion) 120 else 150, easing = EaseOutCubic),
        label = "barShootingSettingsAlpha"
    )

    // The controls, which the bar and the panel at the side only arrange in their own ways
    val captureModes: @Composable (Modifier, Dp) -> Unit = { placed, minHeight ->
        PillSegmentedControl(
            options = listOf(
                PillSegmentOption(
                    label = "Video",
                    drawableRes = Insta360Icons.captureModeDrawableRes(CaptureMode.VIDEO).takeIf { captureModeIcons }
                ),
                PillSegmentOption(
                    label = "Photo",
                    drawableRes = Insta360Icons.captureModeDrawableRes(CaptureMode.PHOTO).takeIf { captureModeIcons }
                )
            ),
            selectedIndex = if (currentMode == CaptureMode.PHOTO) 1 else 0,
            onSelect = { index ->
                onModeSelected(if (index == 1) CaptureMode.PHOTO else CaptureMode.VIDEO)
            },
            enabled = shutterEnabled && !modeLocked,
            role = Role.RadioButton,
            minHeight = minHeight,
            textStyle = MaterialTheme.typography.labelMedium,
            modifier = placed
                .graphicsLayer { alpha = 1f - recordingAlpha }
                .then(if (isRecording) Modifier.clearAndSetSemantics {} else Modifier)
        )
    }

    // Always laid out, so the Video and Photo control and the shutter never move;
    // invisible, disabled and silent when there is nothing to open or a recording runs.
    val shootingSettings: @Composable (Modifier) -> Unit = { placed ->
        IconButton(
            onClick = onOpenShootingSettings,
            enabled = shootingSettingsShown,
            modifier = placed
                .graphicsLayer { alpha = settingsAlpha }
                .then(if (shootingSettingsShown) Modifier else Modifier.clearAndSetSemantics {})
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = "Shooting Settings"
            )
        }
    }

    // Shown over the two above while a recording runs
    val whileRecording = Modifier
        .fillMaxWidth()
        .graphicsLayer { alpha = recordingAlpha }
        .then(if (isRecording) Modifier else Modifier.clearAndSetSemantics {})
    val recordingTime: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .size(9.dp)
                .graphicsLayer { alpha = pulseAlpha.value }
                .clip(CircleShape)
                .background(MaterialTheme.statusColors.recording)
        )
        Text(
            text = CameraStatusText.formatRecordingDuration(durationSeconds),
            style = MaterialTheme.typography.titleLarge.merge(TabularFigures),
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.statusColors.recording,
            maxLines = 1,
            softWrap = false
        )
    }
    val recordingMode: @Composable () -> Unit = {
        Text(
            text = activeModeName,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = if (atSide) TextAlign.Center else null,
            maxLines = if (atSide) 2 else 1,
            overflow = TextOverflow.Ellipsis
        )
    }

    val showsPhotoModes = currentMode == CaptureMode.PHOTO
    val modeChips: @Composable (ModeRowScroll) -> Unit = { modeRow ->
        CameraMode.group(photo = showsPhotoModes).forEach { mode ->
            ModeChip(
                mode = mode,
                isSelected = mode == shownMode,
                enabled = shutterEnabled && !modeLocked,
                onClick = { onCameraModeSelected(mode) },
                fillWidth = atSide,
                modifier = modeRow.chip(mode)
            )
        }
    }

    val shutter: @Composable () -> Unit = {
        TactileShutterButton(
            currentMode = currentMode,
            isRecording = isRecording,
            isStarting = isStarting || isTakingPhoto,
            isStopping = isStopping,
            enabled = shutterEnabled,
            contentDescription = CameraStatusText.recordingBarActionLabel(
                currentMode, shownMode, isRecording, isStarting, isStopping, isTakingPhoto
            ),
            size = 68.dp,
            countdownSeconds = countdownSeconds,
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onShutterClick()
            }
        )
    }

    if (sideWidth != null) {
        Surface(
            color = surfaceBg,
            modifier = modifier.fillMaxHeight()
        ) {
            Row {
                VerticalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
                Column(
                    modifier = Modifier
                        .windowInsetsPadding(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
                        )
                        .width(sideWidth)
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // As high as the modes under the shutter, which so stays in the middle
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        captureModes(Modifier.fillMaxWidth().align(Alignment.TopCenter), 40.dp)
                        shootingSettings(Modifier.padding(top = 48.dp))
                        Column(
                            modifier = whileRecording,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                recordingTime()
                            }
                            recordingMode()
                        }
                    }
                    shutter()
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showSubModeStrip,
                            enter = fadeIn(tween(if (reducedMotion) 140 else 160, easing = EaseOutCubic)),
                            exit = fadeOut(tween(110, easing = EaseOutCubic))
                        ) {
                            val modeColumn = rememberModeRowScroll(
                                photoModes = showsPhotoModes,
                                shownMode = shownMode,
                                vertical = true
                            )
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(modeColumn.state, enabled = !isRecording)
                                ) {
                                    modeChips(modeColumn)
                                }
                                ScrollFades(modeColumn.state, surfaceBg, vertical = true)
                            }
                        }
                    }
                }
            }
        }
        return
    }

    Surface(
        color = surfaceBg,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(if (showSubModeStrip) 2.dp else 0.dp)
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        captureModes(Modifier.fillMaxWidth().padding(end = 52.dp), 38.dp)
                        shootingSettings(Modifier.align(Alignment.CenterEnd))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = whileRecording
                        ) {
                            recordingTime()
                            recordingMode()
                        }
                    }

                    AnimatedVisibility(
                        visible = showSubModeStrip,
                        enter = if (reducedMotion) {
                            fadeIn(tween(140, easing = EaseOutCubic))
                        } else {
                            fadeIn(tween(160, easing = EaseOutCubic)) +
                                expandVertically(tween(180, easing = EaseOutCubic))
                        },
                        exit = if (reducedMotion) {
                            fadeOut(tween(110, easing = EaseOutCubic))
                        } else {
                            fadeOut(tween(110, easing = EaseOutCubic)) +
                                shrinkVertically(tween(150, easing = EaseOutCubic))
                        }
                    ) {
                        val modeRow = rememberModeRowScroll(photoModes = showsPhotoModes, shownMode = shownMode)
                        Box(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(modeRow.state, enabled = !isRecording),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                modeChips(modeRow)
                            }
                            ScrollFades(modeRow.state, surfaceBg, vertical = false)
                        }
                    }
                }

                shutter()
            }
        }
    }
}

/** One of the camera's modes, as wide as its name or, in a column of them, as the column. */
@Composable
private fun ModeChip(
    mode: CameraMode,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    fillWidth: Boolean,
    modifier: Modifier = Modifier
) {
    val chipInteraction = remember { MutableInteractionSource() }
    val chipScale by rememberPressScale(chipInteraction, targetScale = 0.97f)

    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .then(modifier)
            .selectable(
                selected = isSelected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = chipInteraction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = CircleShape,
            color = if (isSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            contentColor = if (isSelected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            border = if (isSelected) {
                null
            } else {
                BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
            },
            modifier = Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth().heightIn(min = 40.dp) else Modifier.heightIn(min = 34.dp))
                .graphicsLayer {
                    scaleX = chipScale
                    scaleY = chipScale
                    alpha = if (!enabled && !isSelected) 0.45f else 1f
                }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    painter = painterResource(Insta360Icons.modeDrawableRes(mode)),
                    contentDescription = null,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = if (fillWidth) 2 else 1,
                    softWrap = fillWidth
                )
            }
        }
    }
}

/** Fades the ends of the modes out where there are more to scroll to. */
@Composable
private fun BoxScope.ScrollFades(state: ScrollState, background: Color, vertical: Boolean) {
    if (state.canScrollBackward) {
        val colors = listOf(background, Color.Transparent)
        Box(
            modifier = if (vertical) {
                Modifier.align(Alignment.TopCenter).fillMaxWidth().height(20.dp).background(Brush.verticalGradient(colors))
            } else {
                Modifier.align(Alignment.CenterStart).width(20.dp).height(36.dp).background(Brush.horizontalGradient(colors))
            }
        )
    }
    if (state.canScrollForward) {
        val colors = listOf(Color.Transparent, background)
        Box(
            modifier = if (vertical) {
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(20.dp).background(Brush.verticalGradient(colors))
            } else {
                Modifier.align(Alignment.CenterEnd).width(20.dp).height(36.dp).background(Brush.horizontalGradient(colors))
            }
        )
    }
}
