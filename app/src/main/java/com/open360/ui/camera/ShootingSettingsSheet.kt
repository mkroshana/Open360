package com.open360.ui.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.open360.core.control.ShootingRow
import com.open360.core.control.ShootingSetting
import com.open360.core.control.ShootingSettingsState
import com.open360.ui.settings.settingsSegmentColors
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.rememberPressScale
import com.open360.ui.theme.rememberReducedMotion

/**
 * The camera's shooting settings for one capture mode (resolution, frame rate, field of view and
 * so on), read from the camera by `ShootingSettingsController`. Stateless: the rows are what the
 * camera last reported. Tapping a row opens its choices in place, one row at a time.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ShootingSettingsSheet(
    modeName: String,
    state: ShootingSettingsState,
    onChoose: (ShootingSetting, Int) -> Unit,
    onRetry: () -> Unit,
    onDismissNotice: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    var expanded by remember { mutableStateOf<ShootingSetting?>(null) }

    // The rows are replaced after every change, so the open row is kept by its setting and
    // closed only when the camera no longer reports that setting.
    LaunchedEffect(state.rows, state.loading) {
        val open = expanded
        if (!state.loading && open != null && state.rows.none { it.setting == open }) expanded = null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
                text = modeName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "Shooting Settings",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (state.notice != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.notice!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismissNotice) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss Message",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 280.dp)
                    .padding(top = 12.dp),
                contentAlignment = if (state.rows.isEmpty()) Alignment.Center else Alignment.TopStart
            ) {
                when {
                    state.loading -> LoadingIndicator(modifier = Modifier.size(48.dp))
                    state.failed -> Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "The camera did not answer.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Button(onClick = onRetry) { Text("Retry") }
                    }
                    state.rows.isEmpty() -> Text(
                        text = "Nothing to set in this mode.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                    ) {
                        state.rows.forEachIndexed { index, row ->
                            ShootingSettingRow(
                                row = row,
                                index = index,
                                count = state.rows.size,
                                expanded = expanded == row.setting,
                                isBusy = state.busy == row.setting,
                                choicesEnabled = state.busy == null,
                                onToggle = {
                                    expanded = if (expanded == row.setting) null else row.setting
                                },
                                onChoose = { choice -> onChoose(row.setting, choice) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ShootingSettingRow(
    row: ShootingRow,
    index: Int,
    count: Int,
    expanded: Boolean,
    isBusy: Boolean,
    choicesEnabled: Boolean,
    onToggle: () -> Unit,
    onChoose: (Int) -> Unit
) {
    val reducedMotion = rememberReducedMotion()
    // The item is laid out as a one-line item unless its choices are showing or on their way
    // in or out; an empty second line would make every row taller.
    val choicesVisible = remember { MutableTransitionState(false) }
    choicesVisible.targetState = expanded
    val hasChoicesLine = choicesVisible.currentState || choicesVisible.targetState
    SegmentedListItem(
        onClick = onToggle,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = settingsSegmentColors(),
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = "${row.setting.title}, ${if (isBusy) "changing" else row.value}"
            stateDescription = if (expanded) "Expanded" else "Collapsed"
        },
        trailingContent = {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Text(
                    text = row.value,
                    style = MaterialTheme.typography.bodyMedium.merge(TabularFigures),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        supportingContent = if (!hasChoicesLine) null else {
            {
                AnimatedVisibility(
                    visibleState = choicesVisible,
                    enter = if (reducedMotion) {
                        fadeIn(tween(140, easing = EaseOutCubic))
                    } else {
                        fadeIn(tween(160, easing = EaseOutCubic)) +
                            expandVertically(tween(200, easing = EaseOutCubic))
                    },
                    exit = if (reducedMotion) {
                        fadeOut(tween(110, easing = EaseOutCubic))
                    } else {
                        fadeOut(tween(110, easing = EaseOutCubic)) +
                            shrinkVertically(tween(160, easing = EaseOutCubic))
                    }
                ) {
                    ChoiceRow(
                        row = row,
                        open = expanded,
                        enabled = choicesEnabled,
                        onChoose = onChoose
                    )
                }
            }
        }
    ) {
        Text(text = row.setting.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChoiceRow(
    row: ShootingRow,
    open: Boolean,
    enabled: Boolean,
    onChoose: (Int) -> Unit
) {
    val scrollState = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .horizontalScroll(scrollState),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        row.choices.forEachIndexed { choiceIndex, label ->
            val isSelected = choiceIndex == row.selected
            val inView = remember { BringIntoViewRequester() }
            LaunchedEffect(open, isSelected) { if (open && isSelected) inView.bringIntoView() }
            val interaction = remember { MutableInteractionSource() }
            val pressScale by rememberPressScale(interaction, targetScale = 0.97f)

            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .bringIntoViewRequester(inView)
                    .selectable(
                        selected = isSelected,
                        enabled = enabled && !isSelected,
                        role = Role.RadioButton,
                        interactionSource = interaction,
                        indication = null,
                        onClick = { onChoose(choiceIndex) }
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
                        .heightIn(min = 34.dp)
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                            alpha = if (!enabled && !isSelected) 0.45f else 1f
                        }
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium.merge(TabularFigures),
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}
