package com.example.ui.meetings

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notes
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.bridge.GlassesConnectionState
import com.example.meetings.MeetingAudioSource
import com.example.meetings.MeetingCapturePhase
import com.example.meetings.MeetingNote
import com.example.meetings.MeetingRecordingMode
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingSessionUiState
import com.example.ui.MeetingNotesListUiState
import com.example.ui.VoipPreflightState
import com.google.firebase.Timestamp
import java.text.SimpleDateFormat
import java.util.Locale

@Composable
fun MeetingNotesTabContent(
    notesState: MeetingNotesListUiState,
    sessionState: MeetingSessionUiState,
    selectedRecordingMode: MeetingRecordingMode,
    glasses: GlassesConnectionState,
    voipPreflight: VoipPreflightState,
    hasMicrophonePermission: Boolean,
    onSelectRecordingMode: (MeetingRecordingMode) -> Unit,
    onToggleRecording: () -> Unit,
    onOpenVoipApp: (MeetingRecordingMode) -> Unit,
    onRefreshPreflight: () -> Unit,
    onOpenNotificationAccessSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onRequestMicrophonePermission: () -> Unit,
    onRenameNote: (noteId: String, newTitle: String) -> Unit,
    onDeleteNote: (noteId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showQuickNoteDialog by remember { mutableStateOf(false) }

    val notesList = (notesState as? MeetingNotesListUiState.Success)?.notes.orEmpty()
    val selectedNote = remember(notesList, selectedNoteId) {
        notesList.firstOrNull { it.id == selectedNoteId }
    }

    if (selectedNote != null) {
        BackHandler { selectedNoteId = null }
        MeetingNoteDetailView(
            note = selectedNote,
            onBack = { selectedNoteId = null },
            onRename = { newTitle -> onRenameNote(selectedNote.id, newTitle) },
            onDelete = {
                val idToDelete = selectedNote.id
                selectedNoteId = null
                onDeleteNote(idToDelete)
            },
            onShare = { shareMeetingNote(context, selectedNote) },
            modifier = modifier
        )
        return
    }

    val filteredNotes = remember(notesList, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            notesList
        } else {
            notesList.filter { note ->
                note.title.lowercase().contains(q) ||
                    note.summary.lowercase().contains(q) ||
                    note.transcript.lowercase().contains(q) ||
                    note.actionItems.any { it.lowercase().contains(q) }
            }
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MeetingRecorderStudioCard(
                    sessionState = sessionState,
                    selectedRecordingMode = selectedRecordingMode,
                    glasses = glasses,
                    voipPreflight = voipPreflight,
                    hasMicrophonePermission = hasMicrophonePermission,
                    onSelectRecordingMode = onSelectRecordingMode,
                    onToggleRecording = onToggleRecording,
                    onOpenVoipApp = onOpenVoipApp,
                    onRefreshPreflight = onRefreshPreflight,
                    onOpenNotificationAccessSettings = onOpenNotificationAccessSettings,
                    onOpenBluetoothSettings = onOpenBluetoothSettings,
                    onRequestBluetoothPermission = onRequestBluetoothPermission,
                    onRequestMicrophonePermission = onRequestMicrophonePermission,
                    onCancelRecording = { MeetingSessionController.cancelRecording(context) },
                    onRetryAnalysis = { MeetingSessionController.retryLastAnalysis(context) },
                    onDismissError = { MeetingSessionController.dismissError() },
                    onOpenQuickNote = { showQuickNoteDialog = true }
                )
            }

            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("meeting_search_input"),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.meetings_search_placeholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null
                        )
                    },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Clear search"
                                )
                            }
                        }
                    } else {
                        null
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium
                )
            }

            when (notesState) {
                is MeetingNotesListUiState.Loading -> {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.5.dp
                                )
                                Text(
                                    text = "Syncing your Meeting Notes…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                is MeetingNotesListUiState.Error -> {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.errorContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = notesState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                }

                is MeetingNotesListUiState.Success -> {
                    if (filteredNotes.isEmpty()) {
                        item {
                            EmptyMeetingNotesCard(isSearching = searchQuery.isNotBlank())
                        }
                    } else {
                        items(filteredNotes, key = { it.id }) { note ->
                            MeetingNoteSummaryCard(
                                note = note,
                                onClick = { selectedNoteId = note.id }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showQuickNoteDialog) {
        QuickTextNoteDialog(
            onDismiss = { showQuickNoteDialog = false },
            onSubmit = { rawText ->
                showQuickNoteDialog = false
                MeetingSessionController.summarizeQuickNote(context, rawText)
            }
        )
    }
}

@Composable
private fun MeetingRecorderStudioCard(
    sessionState: MeetingSessionUiState,
    selectedRecordingMode: MeetingRecordingMode,
    glasses: GlassesConnectionState,
    voipPreflight: VoipPreflightState,
    hasMicrophonePermission: Boolean,
    onSelectRecordingMode: (MeetingRecordingMode) -> Unit,
    onToggleRecording: () -> Unit,
    onOpenVoipApp: (MeetingRecordingMode) -> Unit,
    onRefreshPreflight: () -> Unit,
    onOpenNotificationAccessSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onRequestMicrophonePermission: () -> Unit,
    onCancelRecording: () -> Unit,
    onRetryAnalysis: () -> Unit,
    onDismissError: () -> Unit,
    onOpenQuickNote: () -> Unit
) {
    val isGlassesConnected = glasses.isAnyAudioDeviceConnected
    val colorScheme = MaterialTheme.colorScheme
    val isRecording = sessionState.phase == MeetingCapturePhase.RECORDING
    val isBusy = sessionState.phase == MeetingCapturePhase.PROCESSING ||
        sessionState.phase == MeetingCapturePhase.SAVING
    val displayedMode = if (isRecording) sessionState.recordingMode else selectedRecordingMode

    val animatedAmplitude by animateFloatAsState(
        targetValue = if (isRecording) sessionState.amplitude.coerceIn(0.06f, 1f) else 0f,
        label = "meeting_mic_amplitude"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("meeting_recorder_studio_card"),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (isRecording) 1.5.dp else 1.dp,
            color = if (isRecording) colorScheme.error else colorScheme.primary.copy(alpha = 0.45f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = stringResource(R.string.meetings_studio_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = colorScheme.onSurface
                    )
                    Text(
                        text = if (isRecording) {
                            sessionState.statusDetail
                        } else {
                            stringResource(R.string.meetings_studio_hint)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Active mic source badge
                val activeGlassesMic = if (isRecording) {
                    sessionState.audioSource.usesGlassesMic
                } else {
                    isGlassesConnected
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (activeGlassesMic) colorScheme.primaryContainer else colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (activeGlassesMic) colorScheme.primary.copy(alpha = 0.5f) else colorScheme.outlineVariant
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (activeGlassesMic) {
                                Icons.Rounded.BluetoothAudio
                            } else {
                                Icons.Rounded.PhoneAndroid
                            },
                            contentDescription = null,
                            tint = if (activeGlassesMic) colorScheme.primary else colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (activeGlassesMic) "Glasses Mic" else "Phone Mic",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (activeGlassesMic) colorScheme.primary else colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Three-Option Recording Mode Selector (Microsoft Teams, Google Meet, In-Person)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.meetings_mode_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                    MetadataPill(
                        text = if (displayedMode.requiresPlaybackCapture) {
                            "Dual-Stream · Both Sides"
                        } else {
                            "Glasses Mic Only"
                        },
                        highlight = displayedMode.requiresPlaybackCapture
                    )
                }

                val modes = remember {
                    listOf(
                        MeetingRecordingMode.TEAMS_CALL,
                        MeetingRecordingMode.GOOGLE_MEET,
                        MeetingRecordingMode.IN_PERSON
                    )
                }
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("meeting_recording_mode_selector")
                ) {
                    modes.forEachIndexed { index, mode ->
                        val isSelected = displayedMode == mode
                        val shortLabel = when (mode) {
                            MeetingRecordingMode.TEAMS_CALL -> stringResource(R.string.meetings_mode_teams_short)
                            MeetingRecordingMode.GOOGLE_MEET -> stringResource(R.string.meetings_mode_meet_short)
                            MeetingRecordingMode.IN_PERSON -> stringResource(R.string.meetings_mode_in_person_short)
                        }
                        val icon = when (mode) {
                            MeetingRecordingMode.TEAMS_CALL -> Icons.Rounded.Groups
                            MeetingRecordingMode.GOOGLE_MEET -> Icons.Rounded.Videocam
                            MeetingRecordingMode.IN_PERSON -> Icons.Rounded.RecordVoiceOver
                        }
                        val segmentTag = when (mode) {
                            MeetingRecordingMode.TEAMS_CALL -> "recording_mode_teams"
                            MeetingRecordingMode.GOOGLE_MEET -> "recording_mode_meet"
                            MeetingRecordingMode.IN_PERSON -> "recording_mode_in_person"
                        }
                        SegmentedButton(
                            selected = isSelected,
                            onClick = { onSelectRecordingMode(mode) },
                            enabled = !isRecording && !isBusy,
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = modes.size
                            ),
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = colorScheme.primaryContainer,
                                activeContentColor = colorScheme.primary,
                                activeBorderColor = colorScheme.primary.copy(alpha = 0.7f),
                                inactiveContainerColor = colorScheme.surface,
                                inactiveContentColor = colorScheme.onSurfaceVariant,
                                inactiveBorderColor = colorScheme.outlineVariant
                            ),
                            icon = {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.testTag(segmentTag)
                        ) {
                            Text(
                                text = shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Preflight Readiness immediately under Teams / Google Meet selector,
                // or compact mode info card for In-Person glasses-only recording
                if (displayedMode.requiresPlaybackCapture) {
                    VoipPreflightReadinessCard(
                        mode = displayedMode,
                        preflight = voipPreflight,
                        glasses = glasses,
                        hasMicrophonePermission = hasMicrophonePermission,
                        isRecording = isRecording,
                        onRefreshPreflight = onRefreshPreflight,
                        onOpenVoipApp = onOpenVoipApp,
                        onOpenNotificationAccessSettings = onOpenNotificationAccessSettings,
                        onOpenBluetoothSettings = onOpenBluetoothSettings,
                        onRequestBluetoothPermission = onRequestBluetoothPermission,
                        onRequestMicrophonePermission = onRequestMicrophonePermission
                    )
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = colorScheme.surface,
                        border = BorderStroke(1.dp, colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.meetings_mode_in_person_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.meetings_mode_in_person_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (isRecording) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = colorScheme.surface,
                    border = BorderStroke(1.dp, colorScheme.error.copy(alpha = 0.4f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(colorScheme.error)
                                )
                                Text(
                                    text = "LIVE RECORDING",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colorScheme.error
                                )
                            }
                            Text(
                                text = formatDuration(sessionState.elapsedSec),
                                style = MaterialTheme.typography.titleLarge,
                                color = colorScheme.onSurface
                            )
                        }

                        LinearProgressIndicator(
                            progress = { animatedAmplitude },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = colorScheme.primary,
                            trackColor = colorScheme.surfaceContainerHigh
                        )
                    }
                }
            }

            if (isBusy) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = colorScheme.primaryContainer.copy(alpha = 0.4f),
                    border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = colorScheme.primary,
                            strokeWidth = 2.5.dp
                        )
                        Text(
                            text = sessionState.statusDetail.ifBlank { "Analyzing with Gemini…" },
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurface
                        )
                    }
                }
            }

            if (sessionState.errorMessage != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = colorScheme.errorContainer,
                    border = BorderStroke(1.dp, colorScheme.error.copy(alpha = 0.5f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = sessionState.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onErrorContainer
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (sessionState.canRetryLastAudio) {
                                TextButton(
                                    onClick = onRetryAnalysis,
                                    modifier = Modifier.testTag("retry_meeting_ai_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.meetings_retry_button))
                                }
                            }
                            TextButton(onClick = onDismissError) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onToggleRecording,
                    enabled = !isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .testTag("meeting_record_toggle_button"),
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRecording) colorScheme.error else colorScheme.primary,
                        contentColor = if (isRecording) colorScheme.onError else colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when {
                            isRecording -> stringResource(R.string.action_stop_meeting)
                            !hasMicrophonePermission -> "Enable Mic & Record"
                            selectedRecordingMode == MeetingRecordingMode.TEAMS_CALL ->
                                stringResource(R.string.meetings_record_teams)
                            selectedRecordingMode == MeetingRecordingMode.GOOGLE_MEET ->
                                stringResource(R.string.meetings_record_meet)
                            else -> stringResource(R.string.meetings_record_in_person)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (isRecording) {
                    OutlinedButton(
                        onClick = onCancelRecording,
                        modifier = Modifier
                            .height(52.dp)
                            .testTag("discard_meeting_button"),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, colorScheme.outline)
                    ) {
                        Text(
                            text = stringResource(R.string.meetings_discard_button),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onOpenQuickNote,
                        enabled = !isBusy,
                        modifier = Modifier
                            .height(52.dp)
                            .testTag("quick_note_button"),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.5f))
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Text",
                            style = MaterialTheme.typography.labelLarge,
                            color = colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MeetingNoteSummaryCard(
    note: MeetingNote,
    onClick: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .testTag("meeting_note_card_${note.id}"),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surface,
        border = BorderStroke(1.dp, colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = note.title.ifBlank { "Untitled Meeting" },
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = formatNoteDate(note.updatedAt ?: note.createdAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = colorScheme.onSurfaceVariant
                )
            }

            if (note.summary.isNotBlank()) {
                Text(
                    text = note.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (note.durationSec > 0L) {
                    MetadataPill(text = formatDuration(note.durationSec))
                }
                MetadataPill(text = note.resolvedAudioSource.label)
                if (note.actionItems.isNotEmpty()) {
                    MetadataPill(
                        text = "${note.actionItems.size} action${if (note.actionItems.size == 1) "" else "s"}",
                        highlight = true
                    )
                }
            }
        }
    }
}

@Composable
private fun MeetingNoteDetailView(
    note: MeetingNote,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    var transcriptExpanded by rememberSaveable(note.id) { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("meeting_detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                            tint = colorScheme.onSurface
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            onClick = { showRenameDialog = true },
                            modifier = Modifier.testTag("meeting_detail_rename_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = stringResource(R.string.meetings_action_rename),
                                tint = colorScheme.primary
                            )
                        }
                        IconButton(
                            onClick = onShare,
                            modifier = Modifier.testTag("meeting_detail_share_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = stringResource(R.string.meetings_action_share),
                                tint = colorScheme.primary
                            )
                        }
                        IconButton(
                            onClick = { showDeleteDialog = true },
                            modifier = Modifier.testTag("meeting_detail_delete_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = stringResource(R.string.meetings_action_delete),
                                tint = colorScheme.error
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = note.title.ifBlank { "Untitled Meeting" },
                        style = MaterialTheme.typography.headlineSmall,
                        color = colorScheme.onSurface
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetadataPill(text = formatNoteDate(note.createdAt))
                        if (note.durationSec > 0L) {
                            MetadataPill(text = formatDuration(note.durationSec))
                        }
                        MetadataPill(text = note.resolvedAudioSource.label)
                    }
                }
            }

            if (note.summary.isNotBlank()) {
                item {
                    DetailSectionCard(title = stringResource(R.string.meetings_section_summary)) {
                        Text(
                            text = note.summary,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colorScheme.onSurface
                        )
                    }
                }
            }

            if (note.keyPoints.isNotEmpty()) {
                item {
                    DetailSectionCard(title = stringResource(R.string.meetings_section_key_points)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            note.keyPoints.forEach { point ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 7.dp)
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(colorScheme.primary)
                                    )
                                    Text(
                                        text = point,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (note.actionItems.isNotEmpty()) {
                item {
                    DetailSectionCard(title = stringResource(R.string.meetings_section_action_items)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            note.actionItems.forEach { item ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircleOutline,
                                        contentDescription = null,
                                        tint = colorScheme.tertiary,
                                        modifier = Modifier
                                            .padding(top = 2.dp)
                                            .size(18.dp)
                                    )
                                    Text(
                                        text = item,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (note.transcript.isNotBlank()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, colorScheme.outline)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { transcriptExpanded = !transcriptExpanded }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Notes,
                                        contentDescription = null,
                                        tint = colorScheme.secondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.meetings_section_transcript),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colorScheme.onSurface
                                    )
                                }
                                Icon(
                                    imageVector = if (transcriptExpanded) {
                                        Icons.Rounded.ExpandLess
                                    } else {
                                        Icons.Rounded.ExpandMore
                                    },
                                    contentDescription = null,
                                    tint = colorScheme.primary
                                )
                            }
                            AnimatedVisibility(visible = transcriptExpanded) {
                                Column {
                                    HorizontalDivider(color = colorScheme.outlineVariant)
                                    Text(
                                        text = note.transcript,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        var draftTitle by remember(note.title) { mutableStateOf(note.title) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Rename Meeting Note") },
            text = {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it.take(160) },
                    singleLine = true,
                    label = { Text("Title") }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (draftTitle.isNotBlank()) {
                            onRename(draftTitle.trim())
                            showRenameDialog = false
                        }
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Delete Meeting Note?") },
            text = { Text("This removes \"${note.title}\" from your synced Meeting Notes.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        onDelete()
                    }
                ) {
                    Text("Delete", color = colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun DetailSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun EmptyMeetingNotesCard(isSearching: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surface,
        border = BorderStroke(1.dp, colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                tint = colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(34.dp)
            )
            Text(
                text = if (isSearching) "No Matching Notes" else stringResource(R.string.meetings_empty_title),
                style = MaterialTheme.typography.titleSmall,
                color = colorScheme.onSurface
            )
            Text(
                text = if (isSearching) {
                    "Try a different keyword across titles, summaries, or transcripts."
                } else {
                    stringResource(R.string.meetings_empty_body)
                },
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun QuickTextNoteDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var draftNotes by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.meetings_quick_note_button)) },
        text = {
            OutlinedTextField(
                value = draftNotes,
                onValueChange = { draftNotes = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 4,
                maxLines = 8,
                placeholder = { Text("Paste or type rough meeting notes for Gemini to structure…") }
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (draftNotes.isNotBlank()) {
                        onSubmit(draftNotes)
                    }
                },
                enabled = draftNotes.isNotBlank()
            ) {
                Text("Summarize")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun MetadataPill(
    text: String,
    highlight: Boolean = false
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlight) colorScheme.primaryContainer else colorScheme.surfaceContainerHigh
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlight) colorScheme.primary else colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

private fun formatDuration(totalSec: Long): String {
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

private fun formatNoteDate(timestamp: Timestamp?): String {
    val date = (timestamp ?: Timestamp.now()).toDate()
    return SimpleDateFormat("MMM d · h:mm a", Locale.US).format(date)
}

private fun shareMeetingNote(context: Context, note: MeetingNote) {
    val body = buildString {
        appendLine(note.title)
        appendLine()
        if (note.summary.isNotBlank()) {
            appendLine("Summary:")
            appendLine(note.summary)
            appendLine()
        }
        if (note.keyPoints.isNotEmpty()) {
            appendLine("Key Points:")
            note.keyPoints.forEach { appendLine("• $it") }
            appendLine()
        }
        if (note.actionItems.isNotEmpty()) {
            appendLine("Action Items:")
            note.actionItems.forEach { appendLine("[ ] $it") }
        }
    }.trim()

    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, note.title)
        putExtra(Intent.EXTRA_TEXT, body)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching {
        context.startActivity(Intent.createChooser(sendIntent, "Share Meeting Note"))
    }
}
