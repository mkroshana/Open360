package com.open360.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.open360.core.control.SelfTimer
import com.open360.core.control.ShootingSetting
import com.open360.core.control.ShootingSettingsState
import com.open360.ui.LowWindow
import com.open360.ui.besideCutout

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
    onDismiss: () -> Unit,
    selfTimerSeconds: Int? = null,
    onSelfTimer: (Int) -> Unit = {},
    lowWindow: LowWindow? = null
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    var expanded by remember { mutableStateOf<ShootingSetting?>(null) }
    var timerExpanded by remember { mutableStateOf(false) }

    // The rows are replaced after every change, so the open row is kept by its setting and
    // closed only when the camera no longer reports that setting.
    LaunchedEffect(state.rows, state.loading) {
        val open = expanded
        if (!state.loading && open != null && state.rows.none { it.setting == open }) expanded = null
    }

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
                        val groupCount = state.rows.size + if (selfTimerSeconds != null) 1 else 0
                        state.rows.forEachIndexed { index, row ->
                            ChoiceSettingRow(
                                title = row.setting.title,
                                value = row.value,
                                choices = row.choices,
                                selected = row.selected,
                                index = index,
                                count = groupCount,
                                expanded = expanded == row.setting,
                                isBusy = state.busy == row.setting,
                                choicesEnabled = state.busy == null,
                                onToggle = {
                                    timerExpanded = false
                                    expanded = if (expanded == row.setting) null else row.setting
                                },
                                onChoose = { choice -> onChoose(row.setting, choice) }
                            )
                        }
                        if (selfTimerSeconds != null) {
                            // Not a camera setting: counted down by this phone, so never busy
                            ChoiceSettingRow(
                                title = "Self-Timer",
                                value = SelfTimer.label(selfTimerSeconds),
                                choices = SelfTimer.choices.map(SelfTimer::label),
                                selected = SelfTimer.choices.indexOf(selfTimerSeconds),
                                index = state.rows.size,
                                count = groupCount,
                                expanded = timerExpanded,
                                isBusy = false,
                                choicesEnabled = true,
                                onToggle = {
                                    expanded = null
                                    timerExpanded = !timerExpanded
                                },
                                onChoose = { choice -> onSelfTimer(SelfTimer.choices[choice]) }
                            )
                            Text(
                                text = "The self-timer is counted down on this phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
