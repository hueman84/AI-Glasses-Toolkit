package com.example.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.BluetoothAudio
import androidx.compose.material.icons.outlined.BluetoothDisabled
import androidx.compose.material.icons.outlined.HeadsetMic
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.bridge.GlassesConnectionState
import com.example.bridge.ScoAudioState
import com.example.ui.theme.ColorTokens

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionStatusCard(
    glasses: GlassesConnectionState,
    scoAudioState: ScoAudioState,
    isServiceRunning: Boolean,
    onRefresh: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val accentColor = when {
        glasses.isRayBanMetaConnected -> colorScheme.primary
        glasses.isAnyAudioDeviceConnected -> colorScheme.tertiary
        !glasses.hasBluetoothPermission || !glasses.bluetoothEnabled -> ColorTokens.WarningAccent
        else -> colorScheme.onSurfaceVariant
    }

    val statusTitle = when {
        !glasses.hasBluetoothPermission -> stringResource(R.string.glasses_permission_needed)
        !glasses.bluetoothEnabled -> stringResource(R.string.glasses_bt_off)
        glasses.isRayBanMetaConnected -> stringResource(R.string.glasses_rayban_detected)
        glasses.isAnyAudioDeviceConnected -> stringResource(R.string.glasses_generic_connected)
        else -> stringResource(R.string.glasses_not_connected)
    }

    val deviceSubtitle = when {
        !glasses.hasBluetoothPermission -> "Grant Bluetooth permission to identify Ray-Ban Meta (Burbank) glasses."
        !glasses.bluetoothEnabled -> "Turn on Bluetooth to monitor connected smart glasses audio."
        glasses.primaryDevice != null -> glasses.primaryDevice.name
        else -> "Connect Ray-Ban Meta Audio over Bluetooth to arm hardware triggers."
    }

    val pulseTransition = rememberInfiniteTransition(label = "glasses_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("connection_status_card"),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (glasses.isRayBanMetaConnected) 1.5.dp else 1.dp,
            color = if (glasses.isRayBanMetaConnected) {
                accentColor.copy(alpha = 0.65f)
            } else {
                colorScheme.outline
            }
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = if (glasses.isRayBanMetaConnected) 0.16f else 0.08f),
                            Color.Transparent
                        ),
                        center = Offset(120f, 80f),
                        radius = 520f
                    )
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (glasses.isAnyAudioDeviceConnected || isServiceRunning) {
                                Canvas(modifier = Modifier.size(48.dp)) {
                                    drawCircle(
                                        color = accentColor.copy(alpha = 0.18f),
                                        radius = (size.minDimension / 2f) * (0.75f + (pulseScale - 0.85f) * 0.45f)
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(accentColor.copy(alpha = 0.16f))
                                    .border(1.dp, accentColor.copy(alpha = 0.4f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = when {
                                        !glasses.bluetoothEnabled -> Icons.Outlined.BluetoothDisabled
                                        glasses.isRayBanMetaConnected -> Icons.Rounded.Visibility
                                        glasses.isAnyAudioDeviceConnected -> Icons.Outlined.BluetoothAudio
                                        else -> Icons.Outlined.Bluetooth
                                    },
                                    contentDescription = stringResource(R.string.cd_glasses_icon),
                                    tint = accentColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = statusTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (glasses.isRayBanMetaConnected) {
                                    Surface(
                                        color = colorScheme.primaryContainer,
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            text = "BURBANK",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            Text(
                                text = deviceSubtitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("refresh_bluetooth_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_bt),
                            tint = colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Hardware audio profile telemetry badges
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ProfileStatusPill(
                        label = "HFP VOICE",
                        active = glasses.hfpConnected,
                        activeColor = colorScheme.primary,
                        icon = Icons.Outlined.HeadsetMic
                    )
                    ProfileStatusPill(
                        label = "A2DP MEDIA",
                        active = glasses.a2dpConnected,
                        activeColor = colorScheme.secondary,
                        icon = Icons.Outlined.BluetoothAudio
                    )
                    ProfileStatusPill(
                        label = when (scoAudioState) {
                            ScoAudioState.ACTIVE -> "SCO LIVE"
                            ScoAudioState.ROUTING -> "SCO ROUTING"
                            ScoAudioState.IDLE -> "SCO STANDBY"
                        },
                        active = scoAudioState != ScoAudioState.IDLE || glasses.scoConnected,
                        activeColor = colorScheme.tertiary,
                        icon = Icons.Rounded.GraphicEq
                    )
                }

                // Action footer when permission is missing or user wants Bluetooth settings
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!glasses.hasBluetoothPermission) {
                        FilledTonalButton(
                            onClick = onRequestBluetoothPermission,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("grant_bluetooth_inline_button"),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(text = stringResource(R.string.action_grant) + " Bluetooth")
                        }
                    }
                    FilledTonalButton(
                        onClick = onOpenBluetoothSettings,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("open_bluetooth_settings_button"),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Bluetooth,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = stringResource(R.string.action_bt_settings) + " Settings")
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileStatusPill(
    label: String,
    active: Boolean,
    activeColor: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    val colorScheme = MaterialTheme.colorScheme
    val bg = if (active) activeColor.copy(alpha = 0.14f) else colorScheme.surfaceContainerHigh
    val border = if (active) activeColor.copy(alpha = 0.45f) else colorScheme.outline
    val tint = if (active) activeColor else colorScheme.onSurfaceVariant

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tint
        )
    }
}
