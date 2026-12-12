package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.MuseBridgeSettings
import com.example.data.SecurePinStorage
import com.example.ui.theme.ColorTokens

@Composable
fun LockScreenUnlockCard(
    settings: MuseBridgeSettings,
    savedPinLength: Int,
    onToggleAutoUnlock: (Boolean) -> Unit,
    onToggleAutoConfirm: (Boolean) -> Unit,
    onSavePin: (CharArray) -> Unit,
    onClearPin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val hasSavedPin = savedPinLength >= SecurePinStorage.MIN_PIN_LENGTH
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var showPin by remember { mutableStateOf(false) }

    val badgeText = when {
        !settings.autoUnlockAndRelock -> "OFF"
        hasSavedPin -> "PIN ARMED"
        else -> "NEEDS PIN"
    }

    val badgeColor = when {
        !settings.autoUnlockAndRelock -> colorScheme.onSurfaceVariant
        hasSavedPin -> colorScheme.primary
        else -> ColorTokens.WarningAccent
    }

    val badgeContainerColor = when {
        !settings.autoUnlockAndRelock -> colorScheme.surface
        hasSavedPin -> colorScheme.primaryContainer
        else -> ColorTokens.WarningSurface
    }

    CollapsibleSectionCard(
        title = stringResource(R.string.section_lock_screen),
        badge = badgeText,
        badgeColor = badgeColor,
        badgeContainerColor = badgeContainerColor,
        icon = if (settings.autoUnlockAndRelock) Icons.Outlined.LockOpen else Icons.Outlined.Lock,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerTestTag = "section_lock_screen_header",
        accentBorder = settings.autoUnlockAndRelock && hasSavedPin,
        modifier = modifier.testTag("lock_screen_unlock_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = if (settings.autoUnlockAndRelock) {
                        Icons.Outlined.LockOpen
                    } else {
                        Icons.Outlined.Lock
                    },
                    contentDescription = null,
                    tint = if (settings.autoUnlockAndRelock) {
                        colorScheme.primary
                    } else {
                        colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(22.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = stringResource(R.string.toggle_auto_unlock_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.toggle_auto_unlock_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.autoUnlockAndRelock,
                    onCheckedChange = onToggleAutoUnlock,
                    modifier = Modifier.testTag("toggle_auto_unlock_relock"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = colorScheme.onPrimary,
                        checkedTrackColor = colorScheme.primary
                    )
                )
            }

            AnimatedVisibility(visible = settings.autoUnlockAndRelock) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = colorScheme.outlineVariant)

                    // Encrypted PIN status banner
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (hasSavedPin) {
                                    colorScheme.tertiaryContainer
                                } else {
                                    ColorTokens.WarningSurface
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (hasSavedPin) {
                                    Icons.Outlined.CheckCircle
                                } else {
                                    Icons.Outlined.Key
                                },
                                contentDescription = null,
                                tint = if (hasSavedPin) {
                                    colorScheme.tertiary
                                } else {
                                    ColorTokens.WarningAccent
                                },
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = if (hasSavedPin) {
                                    stringResource(R.string.pin_saved_status, savedPinLength)
                                } else {
                                    stringResource(R.string.pin_missing_status)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasSavedPin) {
                                    colorScheme.onTertiaryContainer
                                } else {
                                    ColorTokens.WarningAccent
                                }
                            )
                        }

                        if (hasSavedPin) {
                            TextButton(
                                onClick = onClearPin,
                                modifier = Modifier.testTag("clear_pin_button")
                            ) {
                                Text(
                                    text = stringResource(R.string.pin_clear_action),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colorScheme.error
                                )
                            }
                        }
                    }

                    // Numeric password input + Save button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { updated ->
                                val digits = updated.filter { it.isDigit() }
                                    .take(SecurePinStorage.MAX_PIN_LENGTH)
                                pinInput = digits
                            },
                            label = { Text(text = stringResource(R.string.pin_field_label)) },
                            placeholder = { Text(text = stringResource(R.string.pin_field_placeholder)) },
                            singleLine = true,
                            visualTransformation = if (showPin) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.NumberPassword
                            ),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showPin = !showPin },
                                    modifier = Modifier.testTag("toggle_pin_visibility_button")
                                ) {
                                    Icon(
                                        imageVector = if (showPin) {
                                            Icons.Outlined.VisibilityOff
                                        } else {
                                            Icons.Outlined.Visibility
                                        },
                                        contentDescription = stringResource(R.string.cd_toggle_pin_visibility)
                                    )
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("pin_password_input")
                        )

                        FilledTonalButton(
                            onClick = {
                                val chars = pinInput.toCharArray()
                                pinInput = ""
                                showPin = false
                                onSavePin(chars)
                            },
                            enabled = pinInput.length >= SecurePinStorage.MIN_PIN_LENGTH,
                            modifier = Modifier
                                .height(54.dp)
                                .testTag("save_pin_button"),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(text = stringResource(R.string.pin_save_action))
                        }
                    }

                    HorizontalDivider(color = colorScheme.outlineVariant)

                    // Auto-confirm PIN toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.toggle_auto_confirm_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.toggle_auto_confirm_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.autoConfirmPin,
                            onCheckedChange = onToggleAutoConfirm,
                            modifier = Modifier.testTag("toggle_auto_confirm_pin"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = colorScheme.onPrimary,
                                checkedTrackColor = colorScheme.primary
                            )
                        )
                    }

                    // Security disclosure note
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Shield,
                            contentDescription = null,
                            tint = colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.pin_security_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
