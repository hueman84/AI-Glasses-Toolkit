package com.example.ui.meetings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.bridge.GlassesConnectionState
import com.example.meetings.MeetingRecordingMode
import com.example.ui.VoipPreflightState
import com.example.ui.theme.ColorTokens
import kotlinx.coroutines.delay

@Composable
fun VoipPreflightReadinessCard(
    mode: MeetingRecordingMode,
    preflight: VoipPreflightState,
    glasses: GlassesConnectionState,
    hasMicrophonePermission: Boolean,
    isRecording: Boolean,
    onRefreshPreflight: () -> Unit,
    onOpenVoipApp: (MeetingRecordingMode) -> Unit,
    onOpenNotificationAccessSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onRequestMicrophonePermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!mode.requiresPlaybackCapture) return

    // Poll live VoIP audio mode / notification call connection every 2s while visible
    LaunchedEffect(mode) {
        while (true) {
            onRefreshPreflight()
            delay(2_000L)
        }
    }

    val colorScheme = MaterialTheme.colorScheme
    val isTeams = mode == MeetingRecordingMode.TEAMS_CALL
    val appDisplayName = if (isTeams) "Microsoft Teams" else "Google Meet"
    val appInstalled = preflight.isAppInstalled(mode)
    val callConnected = preflight.isLiveCallConnected(mode)
    val exactNotifActive = preflight.isExactAppCallNotificationActive(mode)
    val callDetail = preflight.callDetailLabel(mode)
    val glassesReady = glasses.isAnyAudioDeviceConnected
    val captureReady = hasMicrophonePermission && preflight.supportsPlaybackCapture

    val passedCount = listOf(appInstalled, callConnected, glassesReady, captureReady).count { it }
    val allReady = passedCount == 4

    val badgeText = when {
        isRecording -> stringResource(R.string.preflight_badge_capturing)
        callConnected && captureReady -> stringResource(R.string.preflight_badge_connected)
        else -> stringResource(R.string.preflight_badge_progress, passedCount, 4)
    }
    val badgeColor = when {
        isRecording -> colorScheme.error
        callConnected && captureReady -> colorScheme.primary
        else -> ColorTokens.WarningAccent
    }
    val badgeContainer = when {
        isRecording -> colorScheme.errorContainer
        callConnected && captureReady -> colorScheme.primaryContainer
        else -> ColorTokens.WarningSurface
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("voip_preflight_readiness_card"),
        shape = MaterialTheme.shapes.medium,
        color = colorScheme.surface,
        border = BorderStroke(
            width = if (callConnected) 1.5.dp else 1.dp,
            color = if (callConnected) colorScheme.primary.copy(alpha = 0.65f) else colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VerifiedUser,
                        contentDescription = null,
                        tint = if (allReady || callConnected) colorScheme.primary else ColorTokens.WarningAccent,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(
                            if (isTeams) R.string.preflight_teams_title else R.string.preflight_meet_title
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = colorScheme.onSurface
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = badgeContainer,
                        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
                        modifier = Modifier.testTag("voip_preflight_status_badge")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(badgeColor)
                            )
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeColor
                            )
                        }
                    }

                    IconButton(
                        onClick = onRefreshPreflight,
                        modifier = Modifier.testTag("voip_preflight_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_preflight),
                            tint = colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            HorizontalDivider(color = colorScheme.outlineVariant)

            // 1. Live Call Connection Status (Teams or Google Meet)
            val callStatusSubtitle = when {
                exactNotifActive -> {
                    val detailSuffix = callDetail?.let { " ($it)" }.orEmpty()
                    "Connected · Active $appDisplayName call detected$detailSuffix"
                }
                callConnected -> {
                    "Connected · Live VoIP call audio stream active"
                }
                !preflight.isNotificationAccessEnabled -> {
                    "Enable Notification Access to detect $appDisplayName calls automatically"
                }
                else -> {
                    "Waiting · Join a $appDisplayName call first so incoming audio is live"
                }
            }
            val callActionLabel = when {
                callConnected -> null
                !preflight.isNotificationAccessEnabled -> stringResource(R.string.preflight_action_enable)
                appInstalled -> stringResource(
                    if (isTeams) R.string.meetings_open_teams else R.string.meetings_open_meet
                )
                else -> null
            }
            PreflightCheckRow(
                icon = Icons.Outlined.PhoneInTalk,
                title = stringResource(
                    if (isTeams) R.string.preflight_check_teams_call else R.string.preflight_check_meet_call
                ),
                subtitle = callStatusSubtitle,
                state = if (callConnected) PreflightItemState.READY else PreflightItemState.WAITING,
                actionLabel = callActionLabel,
                onAction = {
                    if (!preflight.isNotificationAccessEnabled) {
                        onOpenNotificationAccessSettings()
                    } else {
                        onOpenVoipApp(mode)
                    }
                },
                testTag = "preflight_call_connection_action"
            )

            HorizontalDivider(color = colorScheme.outlineVariant)

            // 2. VoIP App Installed Check
            PreflightCheckRow(
                icon = if (isTeams) Icons.Rounded.Groups else Icons.Rounded.Videocam,
                title = stringResource(
                    if (isTeams) R.string.preflight_check_teams_app else R.string.preflight_check_meet_app
                ),
                subtitle = if (appInstalled) {
                    "$appDisplayName installed and ready"
                } else {
                    "$appDisplayName is not installed on this device"
                },
                state = if (appInstalled) PreflightItemState.READY else PreflightItemState.MISSING,
                actionLabel = if (appInstalled) stringResource(R.string.action_configure) else null,
                onAction = { onOpenVoipApp(mode) },
                testTag = "preflight_voip_app_action"
            )

            HorizontalDivider(color = colorScheme.outlineVariant)

            // 3. Ray-Ban Meta Glasses Bluetooth SCO Check
            val glassesSubtitle = when {
                !glasses.hasBluetoothPermission ->
                    "Grant Bluetooth permission to verify Ray-Ban Meta glasses link"
                glasses.primaryDevice != null && preflight.isScoAudioActive ->
                    "${glasses.primaryDevice.name} · Bluetooth SCO voice mic active"
                glasses.primaryDevice != null ->
                    "${glasses.primaryDevice.name} connected · HFP/SCO ready"
                else ->
                    "No glasses connected · Phone mic fallback will be used"
            }
            PreflightCheckRow(
                icon = Icons.Outlined.Bluetooth,
                title = stringResource(R.string.preflight_check_glasses_mic),
                subtitle = glassesSubtitle,
                state = if (glassesReady) PreflightItemState.READY else PreflightItemState.WAITING,
                actionLabel = when {
                    !glasses.hasBluetoothPermission -> stringResource(R.string.action_grant)
                    !glassesReady -> stringResource(R.string.action_bt_settings)
                    else -> null
                },
                onAction = {
                    if (!glasses.hasBluetoothPermission) {
                        onRequestBluetoothPermission()
                    } else {
                        onOpenBluetoothSettings()
                    }
                },
                testTag = "preflight_glasses_action"
            )

            HorizontalDivider(color = colorScheme.outlineVariant)

            // 4. Dual-Stream Audio Capture Permission Check (Mic + AudioPlaybackCapture)
            val captureSubtitle = when {
                !preflight.supportsPlaybackCapture ->
                    "Android 10+ required for dual-stream capture (uses glasses mic only)"
                !hasMicrophonePermission ->
                    "Grant Microphone access to mix glasses mic with $appDisplayName audio"
                else ->
                    "Mic ready · Audio-only dual-stream capture (no video recorded)"
            }
            PreflightCheckRow(
                icon = Icons.Outlined.GraphicEq,
                title = stringResource(R.string.preflight_check_dual_stream),
                subtitle = captureSubtitle,
                state = if (captureReady) PreflightItemState.READY else PreflightItemState.MISSING,
                actionLabel = if (!hasMicrophonePermission) stringResource(R.string.action_grant) else null,
                onAction = onRequestMicrophonePermission,
                testTag = "preflight_capture_action"
            )

            // Concise step-by-step guide when waiting to connect
            if (!isRecording && !callConnected) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.preflight_how_it_works_title, appDisplayName),
                            style = MaterialTheme.typography.labelMedium,
                            color = colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.preflight_how_it_works_steps, appDisplayName),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Reassuring note explaining why Android shows its "Share screen" prompt for audio capture
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 1.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(14.dp)
                )
                Text(
                    text = stringResource(R.string.preflight_audio_only_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private enum class PreflightItemState {
    READY,
    WAITING,
    MISSING
}

@Composable
private fun PreflightCheckRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    state: PreflightItemState,
    actionLabel: String?,
    onAction: () -> Unit,
    testTag: String
) {
    val colorScheme = MaterialTheme.colorScheme
    val statusIcon = when (state) {
        PreflightItemState.READY -> Icons.Rounded.CheckCircle
        PreflightItemState.WAITING -> Icons.Rounded.HourglassTop
        PreflightItemState.MISSING -> Icons.Rounded.ErrorOutline
    }
    val statusTint = when (state) {
        PreflightItemState.READY -> colorScheme.primary
        PreflightItemState.WAITING -> ColorTokens.WarningAccent
        PreflightItemState.MISSING -> colorScheme.error
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = statusIcon,
            contentDescription = null,
            tint = statusTint,
            modifier = Modifier.size(18.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = colorScheme.onSurface
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
        }
        if (actionLabel != null) {
            TextButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.testTag(testTag)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = colorScheme.primary
                )
            }
        } else {
            Spacer(modifier = Modifier.width(2.dp))
        }
    }
}
