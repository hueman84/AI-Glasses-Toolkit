package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DoubleArrow
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.GestureAction
import com.example.data.MuseBridgeSettings
import com.example.ui.theme.ColorTokens
import kotlin.math.roundToInt

@Composable
fun GestureRoutingCard(
    settings: MuseBridgeSettings,
    isMuseInstalled: Boolean,
    isGeminiInstalled: Boolean,
    hasMicrophonePermission: Boolean,
    isNotificationAccessEnabled: Boolean,
    isDefaultAssistantEnabled: Boolean,
    onSelectDoubleTap: (GestureAction) -> Unit,
    onSelectTripleTap: (GestureAction) -> Unit,
    onSelectDoubleDoubleTap: (GestureAction) -> Unit,
    onChangeComboDebounceMs: (Int) -> Unit,
    onSelectKeywordRelayAction: (GestureAction) -> Unit,
    onSaveKeywordRelayPhrase: (String) -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onTestActionSound: (GestureAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    var expanded by rememberSaveable { mutableStateOf(true) }

    var sliderDebounceMs by remember(settings.doubleDoubleTapDebounceMs) {
        mutableFloatStateOf(settings.doubleDoubleTapDebounceMs.toFloat())
    }
    var phraseDraft by rememberSaveable { mutableStateOf(settings.keywordRelayPhrase) }
    LaunchedEffect(settings.keywordRelayPhrase) {
        phraseDraft = settings.keywordRelayPhrase
    }

    CollapsibleSectionCard(
        title = stringResource(R.string.section_gesture_routing),
        badge = settings.gestureSummaryBadge,
        icon = Icons.Rounded.TouchApp,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerTestTag = "section_gesture_routing_header",
        accentBorder = true,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Compact 3-target readiness badges matching the selectable trigger actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TargetStatusChip(
                    label = stringResource(R.string.target_muse_name),
                    ready = isMuseInstalled,
                    icon = Icons.Rounded.Call,
                    modifier = Modifier.weight(1f)
                )
                TargetStatusChip(
                    label = stringResource(R.string.target_gemini_name),
                    ready = isGeminiInstalled,
                    icon = Icons.Rounded.AutoAwesome,
                    modifier = Modifier.weight(1f)
                )
                TargetStatusChip(
                    label = stringResource(R.string.target_meeting_notes_name),
                    ready = hasMicrophonePermission,
                    icon = Icons.Rounded.Description,
                    modifier = Modifier.weight(1f)
                )
            }

            Text(
                text = stringResource(R.string.gesture_routing_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )

            // Single-Tap unconsumed notice (compact single line)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = colorScheme.tertiary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.gesture_single_tap_preserved_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Slot 1: Double-Tap (KEYCODE_MEDIA_NEXT · single press, debounced)
            GestureDropdownRow(
                gestureTitle = stringResource(R.string.gesture_double_tap_title),
                keycodeLabel = stringResource(R.string.gesture_double_tap_keycode),
                icon = Icons.Rounded.FastForward,
                selectedAction = settings.doubleTapAction,
                onSelectAction = onSelectDoubleTap,
                onTestSound = { onTestActionSound(settings.doubleTapAction) },
                testTag = "gesture_dropdown_double",
                testSoundTag = "test_sound_double_tap"
            )

            // Slot 2: Triple-Tap (KEYCODE_MEDIA_PREVIOUS · instant, zero delay)
            GestureDropdownRow(
                gestureTitle = stringResource(R.string.gesture_triple_tap_title),
                keycodeLabel = stringResource(R.string.gesture_triple_tap_keycode),
                icon = Icons.Rounded.FastRewind,
                selectedAction = settings.tripleTapAction,
                onSelectAction = onSelectTripleTap,
                onTestSound = { onTestActionSound(settings.tripleTapAction) },
                testTag = "gesture_dropdown_triple",
                testSoundTag = "test_sound_triple_tap"
            )

            // Slot 3: Double-Double-Tap Combo (KEYCODE_MEDIA_NEXT x 2) + Debounce Slider (600-1000ms)
            GestureDropdownRow(
                gestureTitle = stringResource(R.string.gesture_double_double_tap_title),
                keycodeLabel = stringResource(R.string.gesture_double_double_tap_keycode),
                icon = Icons.Rounded.DoubleArrow,
                selectedAction = settings.doubleDoubleTapAction,
                onSelectAction = onSelectDoubleDoubleTap,
                onTestSound = { onTestActionSound(settings.doubleDoubleTapAction) },
                testTag = "gesture_dropdown_double_double",
                testSoundTag = "test_sound_double_double_tap",
                extraContent = {
                    val snappedMs = ((sliderDebounceMs / 50f).roundToInt() * 50)
                        .coerceIn(
                            MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS,
                            MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS
                        )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.gesture_combo_debounce_label, snappedMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = colorScheme.primary
                        )
                        Slider(
                            value = sliderDebounceMs,
                            onValueChange = { sliderDebounceMs = it },
                            onValueChangeFinished = {
                                val rounded = ((sliderDebounceMs / 50f).roundToInt() * 50)
                                    .coerceIn(
                                        MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS,
                                        MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS
                                    )
                                sliderDebounceMs = rounded.toFloat()
                                onChangeComboDebounceMs(rounded)
                            },
                            valueRange = MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS.toFloat()..
                                MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS.toFloat(),
                            steps = 27,
                            colors = SliderDefaults.colors(
                                thumbColor = colorScheme.primary,
                                activeTrackColor = colorScheme.primary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("combo_debounce_slider")
                        )
                        Text(
                            text = stringResource(R.string.gesture_combo_debounce_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            )

            // Slot 4: Press & Hold Keyword Relay (NotificationListenerService)
            GestureDropdownRow(
                gestureTitle = stringResource(R.string.gesture_keyword_relay_title),
                keycodeLabel = stringResource(R.string.gesture_keyword_relay_keycode),
                icon = Icons.Rounded.NotificationsActive,
                selectedAction = settings.keywordRelayAction,
                onSelectAction = onSelectKeywordRelayAction,
                onTestSound = { onTestActionSound(settings.keywordRelayAction) },
                testTag = "gesture_dropdown_keyword_relay",
                testSoundTag = "test_sound_keyword_relay",
                extraContent = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Notification Access Permission Status & Quick-Grant Button
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isNotificationAccessEnabled) {
                                colorScheme.primaryContainer.copy(alpha = 0.35f)
                            } else {
                                ColorTokens.WarningSurface
                            },
                            border = BorderStroke(
                                1.dp,
                                if (isNotificationAccessEnabled) {
                                    colorScheme.primary.copy(alpha = 0.4f)
                                } else {
                                    ColorTokens.WarningAccent.copy(alpha = 0.6f)
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (isNotificationAccessEnabled) {
                                        Icons.Rounded.CheckCircle
                                    } else {
                                        Icons.Rounded.ErrorOutline
                                    },
                                    contentDescription = null,
                                    tint = if (isNotificationAccessEnabled) {
                                        colorScheme.tertiary
                                    } else {
                                        ColorTokens.WarningAccent
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.gesture_notif_access_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(
                                            if (isNotificationAccessEnabled) {
                                                R.string.gesture_notif_access_granted
                                            } else {
                                                R.string.gesture_notif_access_missing
                                            }
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                }
                                FilledTonalButton(
                                    onClick = onOpenNotificationListenerSettings,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("keyword_relay_notif_access_button"),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isNotificationAccessEnabled) {
                                                R.string.gesture_notif_access_open
                                            } else {
                                                R.string.gesture_notif_access_enable
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }

                        // Configurable Trigger Keyword Phrase (default: TRIGGER_GEMINI)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = phraseDraft,
                                onValueChange = { phraseDraft = it },
                                label = {
                                    Text(
                                        text = stringResource(R.string.gesture_keyword_phrase_label),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        focusManager.clearFocus()
                                        onSaveKeywordRelayPhrase(phraseDraft)
                                    }
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("keyword_relay_phrase_input")
                            )
                            val hasUnsavedChanges = phraseDraft.trim() != settings.keywordRelayPhrase
                            OutlinedButton(
                                onClick = {
                                    focusManager.clearFocus()
                                    onSaveKeywordRelayPhrase(phraseDraft)
                                },
                                enabled = phraseDraft.isNotBlank() && hasUnsavedChanges,
                                modifier = Modifier
                                    .height(54.dp)
                                    .testTag("keyword_relay_phrase_save"),
                                shape = MaterialTheme.shapes.medium,
                                border = BorderStroke(
                                    1.dp,
                                    if (hasUnsavedChanges) colorScheme.primary else colorScheme.outlineVariant
                                )
                            ) {
                                Text(
                                    text = stringResource(R.string.gesture_keyword_phrase_save),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }

                        // Direct Tap & Hold Default Assistant Status & Quick-Setup Row
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isDefaultAssistantEnabled) {
                                colorScheme.primaryContainer.copy(alpha = 0.35f)
                            } else {
                                ColorTokens.WarningSurface
                            },
                            border = BorderStroke(
                                1.dp,
                                if (isDefaultAssistantEnabled) {
                                    colorScheme.primary.copy(alpha = 0.4f)
                                } else {
                                    ColorTokens.WarningAccent.copy(alpha = 0.6f)
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (isDefaultAssistantEnabled) {
                                        Icons.Rounded.CheckCircle
                                    } else {
                                        Icons.Rounded.ErrorOutline
                                    },
                                    contentDescription = null,
                                    tint = if (isDefaultAssistantEnabled) {
                                        colorScheme.tertiary
                                    } else {
                                        ColorTokens.WarningAccent
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.gesture_hold_assistant_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(
                                            if (isDefaultAssistantEnabled) {
                                                R.string.gesture_hold_assistant_active
                                            } else {
                                                R.string.gesture_hold_assistant_missing
                                            }
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                }
                                FilledTonalButton(
                                    onClick = onOpenAssistantSettings,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("tap_hold_assistant_settings_button"),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isDefaultAssistantEnabled) {
                                                R.string.gesture_notif_access_open
                                            } else {
                                                R.string.gesture_notif_access_enable
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.gesture_keyword_phrase_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun TargetStatusChip(
    label: String,
    ready: Boolean,
    icon: ImageVector,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = if (ready) colorScheme.primaryContainer.copy(alpha = 0.45f) else colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (ready) colorScheme.primary.copy(alpha = 0.45f) else colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (ready) colorScheme.primary else colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = if (ready) {
                    stringResource(R.string.target_status_installed)
                } else {
                    stringResource(R.string.target_status_missing)
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (ready) colorScheme.tertiary else colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GestureDropdownRow(
    gestureTitle: String,
    keycodeLabel: String,
    icon: ImageVector,
    selectedAction: GestureAction,
    onSelectAction: (GestureAction) -> Unit,
    onTestSound: () -> Unit,
    testTag: String,
    testSoundTag: String,
    extraContent: (@Composable ColumnScope.() -> Unit)? = null
) {
    val colorScheme = MaterialTheme.colorScheme
    var menuExpanded by remember { mutableStateOf(false) }
    val isMapped = selectedAction != GestureAction.NONE

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isMapped) colorScheme.primary.copy(alpha = 0.45f) else colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (isMapped) colorScheme.primaryContainer else colorScheme.surfaceContainer
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isMapped) colorScheme.primary else colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = gestureTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = colorScheme.onSurface
                    )
                    Text(
                        text = keycodeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.DropdownList) { menuExpanded = true }
                            .testTag(testTag),
                        shape = RoundedCornerShape(10.dp),
                        color = if (isMapped) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainer,
                        border = BorderStroke(
                            1.dp,
                            if (isMapped) colorScheme.primary.copy(alpha = 0.55f) else colorScheme.outline
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = actionIcon(selectedAction),
                                contentDescription = null,
                                tint = if (isMapped) colorScheme.primary else colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = selectedAction.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isMapped) colorScheme.primary else colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        modifier = Modifier.background(colorScheme.surfaceContainerHigh)
                    ) {
                        GestureAction.selectableActions.forEach { option ->
                            val isOptionSelected = option == selectedAction
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = option.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isOptionSelected) colorScheme.primary else colorScheme.onSurface
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = actionIcon(option),
                                        contentDescription = null,
                                        tint = if (isOptionSelected) colorScheme.primary else colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                trailingIcon = if (isOptionSelected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    menuExpanded = false
                                    onSelectAction(option)
                                },
                                modifier = Modifier.testTag("${testTag}_${option.id.lowercase()}")
                            )
                        }
                    }
                }

                OutlinedButton(
                    onClick = onTestSound,
                    enabled = isMapped,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag(testSoundTag),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    border = BorderStroke(
                        1.dp,
                        if (isMapped) colorScheme.primary.copy(alpha = 0.55f) else colorScheme.outlineVariant
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = colorScheme.primary
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VolumeUp,
                        contentDescription = stringResource(R.string.cd_test_slot_sound, gestureTitle),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.action_test_sound),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
            }

            if (extraContent != null) {
                extraContent()
            }
        }
    }
}

private fun actionIcon(action: GestureAction): ImageVector = when (action) {
    GestureAction.NONE -> Icons.Rounded.MusicNote
    GestureAction.MUSE_CALL -> Icons.Rounded.Call
    GestureAction.GEMINI_LIVE -> Icons.Rounded.AutoAwesome
    GestureAction.LAUNCH_GEMINI_LIVE_CAMERA -> Icons.Rounded.Videocam
    GestureAction.GOOGLE_MEET -> Icons.Rounded.Videocam
    GestureAction.MEETING_NOTES -> Icons.Rounded.Description
}

@Composable
fun CollapsibleSectionCard(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    headerTestTag: String,
    modifier: Modifier = Modifier,
    badge: String? = null,
    badgeColor: Color? = null,
    badgeContainerColor: Color? = null,
    icon: ImageVector? = null,
    accentBorder: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "section_chevron_$headerTestTag"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            expanded -> colorScheme.primary.copy(alpha = 0.6f)
            accentBorder -> colorScheme.primary.copy(alpha = 0.45f)
            else -> colorScheme.outline
        },
        label = "section_border_$headerTestTag"
    )
    val headerBgColor by animateColorAsState(
        targetValue = if (expanded) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainer,
        label = "section_header_bg_$headerTestTag"
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surfaceContainer,
        border = BorderStroke(if (expanded || accentBorder) 1.25.dp else 1.dp, borderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(headerBgColor)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .heightIn(min = 54.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag(headerTestTag),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (expanded) colorScheme.primary else colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )

                if (badge != null) {
                    Surface(
                        color = badgeContainerColor ?: colorScheme.primaryContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor ?: colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.cd_collapse_section else R.string.cd_expand_section
                    ),
                    tint = colorScheme.primary,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(chevronRotation)
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = colorScheme.outline)
                    content()
                }
            }
        }
    }
}
