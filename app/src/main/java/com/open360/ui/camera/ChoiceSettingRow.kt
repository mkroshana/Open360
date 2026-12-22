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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import com.open360.ui.settings.settingsSegmentColors
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.TabularFigures
import com.open360.ui.theme.rememberPressScale
import com.open360.ui.theme.rememberReducedMotion

/**
 * One line of a segmented group: [title] with the current [value], opening in place to a
 * scrolling line of choice chips. [selected] is -1 when the value is not one of [choices].
 * [index] and [count] give its place in the group, for the shape of its corners.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ChoiceSettingRow(
    title: String,
    value: String,
    choices: List<String>,
    selected: Int,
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
            contentDescription = "$title, ${if (isBusy) "changing" else value}"
            stateDescription = if (expanded) "Expanded" else "Collapsed"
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
                        choices = choices,
                        selected = selected,
                        open = expanded,
                        enabled = choicesEnabled,
                        onChoose = onChoose
                    )
                }
            }
        }
    ) {
        // The value sits on the title's line, not in the trailing slot: a trailing slot keeps
        // its column for the whole height of the item, which cut the line of choices short of
        // the card's edge and moved the title and value up when the choices opened.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium.merge(TabularFigures),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChoiceRow(
    choices: List<String>,
    selected: Int,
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
        choices.forEachIndexed { choiceIndex, label ->
            val isSelected = choiceIndex == selected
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
                        // The pill is taller than its label, which is centred in it
                        modifier = Modifier
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .wrapContentHeight()
                    )
                }
            }
        }
    }
}
