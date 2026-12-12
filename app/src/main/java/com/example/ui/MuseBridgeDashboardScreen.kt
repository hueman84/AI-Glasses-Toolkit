package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.auth.signOutGoogleAccount
import com.example.bridge.BridgeRuntimeState
import com.example.bridge.MuseTriggerService
import com.example.meetings.MeetingCapturePhase
import com.example.meetings.MeetingRecordingMode
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingTriggerOrigin
import com.example.ui.components.AccountSyncCard
import com.example.ui.components.AudioAndSessionCard
import com.example.ui.components.ConnectionStatusCard
import com.example.ui.components.GestureRoutingCard
import com.example.ui.components.LockScreenUnlockCard
import com.example.ui.components.SetupChecklistCard
import com.example.ui.components.TelemetryAndActionsCard
import com.example.ui.meetings.MeetingNotesTabContent
import com.example.ui.theme.ColorTokens
import kotlinx.coroutines.flow.merge

enum class ToolkitTab(
    val labelRes: Int,
    val fullTitleRes: Int,
    val icon: ImageVector,
    val testTag: String
) {
    BRIDGE(
        labelRes = R.string.tab_bridge_label,
        fullTitleRes = R.string.tab_bridge_full,
        icon = Icons.Rounded.HeadsetMic,
        testTag = "nav_tab_bridge"
    ),
    MEETING_NOTES(
        labelRes = R.string.tab_meetings_label,
        fullTitleRes = R.string.tab_meetings_label,
        icon = Icons.Rounded.Description,
        testTag = "nav_tab_meeting_notes"
    ),
    SETTINGS(
        labelRes = R.string.tab_settings_label,
        fullTitleRes = R.string.tab_settings_label,
        icon = Icons.Rounded.Tune,
        testTag = "nav_tab_settings"
    )
}

@Composable
fun MuseBridgeDashboardScreen(
    viewModel: MuseBridgeViewModel,
    meetingNotesViewModel: MeetingNotesViewModel,
    userDisplayName: String?,
    userEmail: String?
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val notesState by meetingNotesViewModel.notesState.collectAsStateWithLifecycle()
    val meetingSessionState by meetingNotesViewModel.sessionState.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    var selectedTab by rememberSaveable { mutableStateOf(ToolkitTab.BRIDGE) }
    var pendingRecordAfterMicGrant by remember { mutableStateOf(false) }
    var pendingProjectionMode by remember { mutableStateOf(MeetingRecordingMode.IN_PERSON) }

    if (selectedTab != ToolkitTab.BRIDGE) {
        BackHandler {
            selectedTab = ToolkitTab.BRIDGE
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            MuseTriggerService.startWithMediaProjection(
                context = context,
                mode = pendingProjectionMode,
                resultCode = result.resultCode,
                projectionData = data,
                origin = MeetingTriggerOrigin.IN_APP
            )
        } else {
            BridgeRuntimeState.emitNotice(
                "${pendingProjectionMode.shortLabel} dual-stream audio capture permission was canceled."
            )
        }
    }

    val startRecordingForMode: (MeetingRecordingMode) -> Unit = { mode ->
        if (mode.requiresPlaybackCapture) {
            val captureIntent = MeetingSessionController.createMediaProjectionIntent(context)
            if (captureIntent != null) {
                pendingProjectionMode = mode
                mediaProjectionLauncher.launch(captureIntent)
            } else {
                BridgeRuntimeState.emitNotice(
                    "Dual-stream call capture requires Android 10+. Recording with glasses mic instead."
                )
                MeetingSessionController.startRecording(context, MeetingTriggerOrigin.IN_APP)
            }
        } else {
            MeetingSessionController.startRecording(context, MeetingTriggerOrigin.IN_APP)
        }
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshSystemStatus()
    }

    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshSystemStatus()
        if (granted && pendingRecordAfterMicGrant) {
            pendingRecordAfterMicGrant = false
            startRecordingForMode(uiState.settings.meetingRecordingMode)
        } else {
            pendingRecordAfterMicGrant = false
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshSystemStatus()
        viewModel.ensureBridgeServiceRunning()
    }

    val startupPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshSystemStatus()
        viewModel.ensureBridgeServiceRunning()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshSystemStatus()
                viewModel.ensureBridgeServiceRunning()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        val missingPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !uiState.readiness.hasBluetoothPermission
            ) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !uiState.readiness.hasNotificationPermission
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            startupPermissionsLauncher.launch(missingPermissions.toTypedArray())
        }
        merge(viewModel.notices, meetingNotesViewModel.events).collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val requestBluetoothPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            viewModel.refreshSystemStatus()
        }
    }

    val requestMicrophonePermission: () -> Unit = {
        pendingRecordAfterMicGrant = false
        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    val requestMicrophoneAndRecord: () -> Unit = {
        pendingRecordAfterMicGrant = true
        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    val requestNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.refreshSystemStatus()
        }
    }

    val isRecordingMeeting = meetingSessionState.phase == MeetingCapturePhase.RECORDING
    val colorScheme = MaterialTheme.colorScheme

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWideScreen = maxWidth >= 840.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!isWideScreen) {
                    NavigationBar(
                        containerColor = colorScheme.surfaceContainer,
                        tonalElevation = 0.dp,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        ToolkitTab.entries.forEach { tab ->
                            val selected = selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = stringResource(tab.fullTitleRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = colorScheme.onPrimary,
                                    selectedTextColor = colorScheme.primary,
                                    indicatorColor = colorScheme.primary,
                                    unselectedIconColor = colorScheme.onSurfaceVariant,
                                    unselectedTextColor = colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isWideScreen) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight(),
                        containerColor = colorScheme.surfaceContainer
                    ) {
                        Spacer(modifier = Modifier.height(12.dp))
                        ToolkitTab.entries.forEach { tab ->
                            val selected = selectedTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = stringResource(tab.fullTitleRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = colorScheme.onPrimary,
                                    selectedTextColor = colorScheme.primary,
                                    indicatorColor = colorScheme.primary,
                                    unselectedIconColor = colorScheme.onSurfaceVariant,
                                    unselectedTextColor = colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    when (selectedTab) {
                        ToolkitTab.BRIDGE -> BridgeTabContent(
                            uiState = uiState,
                            isRecordingMeeting = isRecordingMeeting,
                            isWideScreen = isWideScreen,
                            onRefresh = viewModel::refreshSystemStatus,
                            onOpenBluetoothSettings = { openBluetoothSettings(context) },
                            onRequestBluetoothPermission = requestBluetoothPermission,
                            onTestMuseCall = viewModel::fireTestMuseTrigger,
                            onTestGeminiLive = viewModel::fireTestGeminiTrigger,
                            onEndAudioSession = viewModel::endAudioSession,
                            onClearLogs = viewModel::clearLogs
                        )

                        ToolkitTab.MEETING_NOTES -> MeetingNotesTabContent(
                            notesState = notesState,
                            sessionState = meetingSessionState,
                            selectedRecordingMode = uiState.settings.meetingRecordingMode,
                            glasses = uiState.glasses,
                            voipPreflight = uiState.voipPreflight,
                            hasMicrophonePermission = uiState.readiness.hasMicrophonePermission,
                            onSelectRecordingMode = { mode ->
                                viewModel.setMeetingRecordingMode(mode)
                                viewModel.refreshVoipPreflight()
                            },
                            onToggleRecording = {
                                if (MeetingSessionController.isRecording) {
                                    MeetingSessionController.stopAndAnalyze(
                                        context = context,
                                        reason = "Meeting Notes Tab"
                                    )
                                } else if (!uiState.readiness.hasMicrophonePermission) {
                                    requestMicrophoneAndRecord()
                                } else {
                                    startRecordingForMode(uiState.settings.meetingRecordingMode)
                                }
                            },
                            onOpenVoipApp = viewModel::openVoipAppForMode,
                            onRefreshPreflight = viewModel::refreshSystemStatus,
                            onOpenNotificationAccessSettings = { openNotificationListenerSettings(context) },
                            onOpenBluetoothSettings = { openBluetoothSettings(context) },
                            onRequestBluetoothPermission = requestBluetoothPermission,
                            onRequestMicrophonePermission = requestMicrophonePermission,
                            onRenameNote = meetingNotesViewModel::renameNote,
                            onDeleteNote = meetingNotesViewModel::deleteNote
                        )

                        ToolkitTab.SETTINGS -> SettingsTabContent(
                            uiState = uiState,
                            userDisplayName = userDisplayName,
                            userEmail = userEmail,
                            onSelectDoubleTap = viewModel::setDoubleTapAction,
                            onSelectTripleTap = viewModel::setTripleTapAction,
                            onSelectDoubleDoubleTap = viewModel::setDoubleDoubleTapAction,
                            onChangeComboDebounceMs = viewModel::setDoubleDoubleTapDebounceMs,
                            onSelectKeywordRelayAction = viewModel::setKeywordRelayAction,
                            onSaveKeywordRelayPhrase = viewModel::setKeywordRelayPhrase,
                            onTestActionSound = viewModel::testActionSound,
                            onToggleSco = viewModel::setRouteBluetoothSco,
                            onToggleWake = viewModel::setWakeScreenOnTrigger,
                            onToggleVolumeSwipeEnd = viewModel::setVolumeSwipeToEndCall,
                            onToggleKeepMusicFocus = viewModel::setKeepMusicFocusedAfterHangUp,
                            onTestMuseChorus = viewModel::testMuseChorusChime,
                            onTestGeminiChorus = viewModel::testGeminiChorusChime,
                            onTestDirectorAction = viewModel::testDirectorActionChime,
                            onTestEndChime = viewModel::testSessionEndedUhOhChime,
                            onToggleAutoUnlock = viewModel::setAutoUnlockAndRelock,
                            onToggleAutoConfirm = viewModel::setAutoConfirmPin,
                            onSavePin = viewModel::saveUnlockPin,
                            onClearPin = viewModel::clearUnlockPin,
                            onRequestBluetooth = requestBluetoothPermission,
                            onRequestMicrophone = requestMicrophonePermission,
                            onRequestNotifications = requestNotificationPermission,
                            onOpenBatterySettings = { openBatteryOptimizationSettings(context) },
                            onOpenAccessibilitySettings = { openAccessibilitySettings(context) },
                            onOpenNotificationListenerSettings = { openNotificationListenerSettings(context) },
                            onOpenAssistantSettings = { openVoiceAssistantSettings(context) },
                            onLaunchMuseTest = viewModel::fireTestMuseTrigger,
                            onLaunchGeminiTest = viewModel::fireTestGeminiTrigger,
                            onLaunchGoogleMeetTest = viewModel::fireTestGoogleMeetTrigger,
                            onLaunchTeamsApp = {
                                viewModel.refreshSystemStatus()
                                viewModel.openVoipAppForMode(MeetingRecordingMode.TEAMS_CALL)
                            },
                            onSignOut = {
                                signOutGoogleAccount(
                                    credentialManager = credentialManager,
                                    scope = scope,
                                    onBeforeSignOut = {
                                        if (MeetingSessionController.isRecording) {
                                            MeetingSessionController.cancelRecording(context)
                                        }
                                    }
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BridgeTabContent(
    uiState: MuseBridgeUiState,
    isRecordingMeeting: Boolean,
    isWideScreen: Boolean,
    onRefresh: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onTestMuseCall: () -> Unit,
    onTestGeminiLive: () -> Unit,
    onEndAudioSession: () -> Unit,
    onClearLogs: () -> Unit
) {
    if (isWideScreen) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 28.dp)
            ) {
                item {
                    BridgeHeroHeader(
                        isServiceRunning = uiState.isServiceRunning,
                        cooldownRemainingSec = uiState.cooldownRemainingSec,
                        isCallSessionActive = uiState.isCallSessionActive,
                        isRecordingMeeting = isRecordingMeeting
                    )
                }
                item {
                    ConnectionStatusCard(
                        glasses = uiState.glasses,
                        scoAudioState = uiState.scoAudioState,
                        isServiceRunning = uiState.isServiceRunning,
                        onRefresh = onRefresh,
                        onOpenBluetoothSettings = onOpenBluetoothSettings,
                        onRequestBluetoothPermission = onRequestBluetoothPermission
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 28.dp)
            ) {
                item {
                    TelemetryAndActionsCard(
                        cooldownRemainingSec = uiState.cooldownRemainingSec,
                        isCallSessionActive = uiState.isCallSessionActive,
                        isRecordingMeeting = isRecordingMeeting,
                        triggerCount = uiState.triggerCount,
                        logs = uiState.eventLogs,
                        onTestMuseCall = onTestMuseCall,
                        onTestGeminiLive = onTestGeminiLive,
                        onEndAudioSession = onEndAudioSession,
                        onClearLogs = onClearLogs
                    )
                }
            }
        }
    } else {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    BridgeHeroHeader(
                        isServiceRunning = uiState.isServiceRunning,
                        cooldownRemainingSec = uiState.cooldownRemainingSec,
                        isCallSessionActive = uiState.isCallSessionActive,
                        isRecordingMeeting = isRecordingMeeting
                    )
                }
                item {
                    ConnectionStatusCard(
                        glasses = uiState.glasses,
                        scoAudioState = uiState.scoAudioState,
                        isServiceRunning = uiState.isServiceRunning,
                        onRefresh = onRefresh,
                        onOpenBluetoothSettings = onOpenBluetoothSettings,
                        onRequestBluetoothPermission = onRequestBluetoothPermission
                    )
                }
                item {
                    TelemetryAndActionsCard(
                        cooldownRemainingSec = uiState.cooldownRemainingSec,
                        isCallSessionActive = uiState.isCallSessionActive,
                        isRecordingMeeting = isRecordingMeeting,
                        triggerCount = uiState.triggerCount,
                        logs = uiState.eventLogs,
                        onTestMuseCall = onTestMuseCall,
                        onTestGeminiLive = onTestGeminiLive,
                        onEndAudioSession = onEndAudioSession,
                        onClearLogs = onClearLogs
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTabContent(
    uiState: MuseBridgeUiState,
    userDisplayName: String?,
    userEmail: String?,
    onSelectDoubleTap: (com.example.data.GestureAction) -> Unit,
    onSelectTripleTap: (com.example.data.GestureAction) -> Unit,
    onSelectDoubleDoubleTap: (com.example.data.GestureAction) -> Unit,
    onChangeComboDebounceMs: (Int) -> Unit,
    onSelectKeywordRelayAction: (com.example.data.GestureAction) -> Unit,
    onSaveKeywordRelayPhrase: (String) -> Unit,
    onTestActionSound: (com.example.data.GestureAction) -> Unit,
    onToggleSco: (Boolean) -> Unit,
    onToggleWake: (Boolean) -> Unit,
    onToggleVolumeSwipeEnd: (Boolean) -> Unit,
    onToggleKeepMusicFocus: (Boolean) -> Unit,
    onTestMuseChorus: () -> Unit,
    onTestGeminiChorus: () -> Unit,
    onTestDirectorAction: () -> Unit,
    onTestEndChime: () -> Unit,
    onToggleAutoUnlock: (Boolean) -> Unit,
    onToggleAutoConfirm: (Boolean) -> Unit,
    onSavePin: (CharArray) -> Unit,
    onClearPin: () -> Unit,
    onRequestBluetooth: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onLaunchMuseTest: () -> Unit,
    onLaunchGeminiTest: () -> Unit,
    onLaunchGoogleMeetTest: () -> Unit,
    onLaunchTeamsApp: () -> Unit,
    onSignOut: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 640.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.tab_settings_label),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp)
                )
            }
            item {
                GestureRoutingCard(
                    settings = uiState.settings,
                    isMuseInstalled = uiState.readiness.isMuseInstalled,
                    isGeminiInstalled = uiState.readiness.isGeminiInstalled,
                    hasMicrophonePermission = uiState.readiness.hasMicrophonePermission,
                    isNotificationAccessEnabled = uiState.readiness.isMediaListenerEnabled,
                    isDefaultAssistantEnabled = uiState.readiness.isDefaultAssistantEnabled,
                    onSelectDoubleTap = onSelectDoubleTap,
                    onSelectTripleTap = onSelectTripleTap,
                    onSelectDoubleDoubleTap = onSelectDoubleDoubleTap,
                    onChangeComboDebounceMs = onChangeComboDebounceMs,
                    onSelectKeywordRelayAction = onSelectKeywordRelayAction,
                    onSaveKeywordRelayPhrase = onSaveKeywordRelayPhrase,
                    onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
                    onOpenAssistantSettings = onOpenAssistantSettings,
                    onTestActionSound = onTestActionSound
                )
            }
            item {
                AudioAndSessionCard(
                    settings = uiState.settings,
                    onToggleSco = onToggleSco,
                    onToggleWake = onToggleWake,
                    onToggleVolumeSwipeEnd = onToggleVolumeSwipeEnd,
                    onToggleKeepMusicFocus = onToggleKeepMusicFocus,
                    onTestMuseChorus = onTestMuseChorus,
                    onTestGeminiChorus = onTestGeminiChorus,
                    onTestDirectorAction = onTestDirectorAction,
                    onTestEndChime = onTestEndChime
                )
            }
            item {
                LockScreenUnlockCard(
                    settings = uiState.settings,
                    savedPinLength = uiState.savedPinLength,
                    onToggleAutoUnlock = onToggleAutoUnlock,
                    onToggleAutoConfirm = onToggleAutoConfirm,
                    onSavePin = onSavePin,
                    onClearPin = onClearPin
                )
            }
            item {
                SetupChecklistCard(
                    readiness = uiState.readiness,
                    onRequestBluetooth = onRequestBluetooth,
                    onRequestMicrophone = onRequestMicrophone,
                    onRequestNotifications = onRequestNotifications,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
                    onOpenAssistantSettings = onOpenAssistantSettings,
                    onLaunchMuseTest = onLaunchMuseTest,
                    onLaunchGeminiTest = onLaunchGeminiTest,
                    onLaunchGoogleMeetTest = onLaunchGoogleMeetTest,
                    onLaunchTeamsApp = onLaunchTeamsApp
                )
            }
            item {
                AccountSyncCard(
                    userDisplayName = userDisplayName,
                    userEmail = userEmail,
                    onSignOut = onSignOut
                )
            }
        }
    }
}

@Composable
private fun BridgeHeroHeader(
    isServiceRunning: Boolean,
    cooldownRemainingSec: Int,
    isCallSessionActive: Boolean,
    isRecordingMeeting: Boolean
) {
    val colorScheme = MaterialTheme.colorScheme
    val statusText = when {
        isRecordingMeeting -> stringResource(R.string.status_recording_meeting)
        cooldownRemainingSec > 0 -> stringResource(R.string.status_cooldown, cooldownRemainingSec)
        isCallSessionActive -> stringResource(R.string.status_session_active)
        isServiceRunning -> stringResource(R.string.status_listening)
        else -> stringResource(R.string.status_standby)
    }

    val statusColor = when {
        isRecordingMeeting -> colorScheme.error
        cooldownRemainingSec > 0 -> ColorTokens.WarningAccent
        isCallSessionActive -> colorScheme.tertiary
        isServiceRunning -> colorScheme.primary
        else -> colorScheme.onSurfaceVariant
    }

    val statusBg = when {
        isRecordingMeeting -> colorScheme.errorContainer
        cooldownRemainingSec > 0 -> ColorTokens.WarningSurface
        isCallSessionActive -> colorScheme.tertiaryContainer
        isServiceRunning -> colorScheme.primaryContainer
        else -> colorScheme.surfaceContainer
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("bridge_header_card"),
        shape = MaterialTheme.shapes.large,
        color = colorScheme.surface,
        border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.muse_bridge_green_1796919168203),
                    contentDescription = stringResource(R.string.cd_app_logo),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        color = colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.app_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                color = statusBg,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("bridge_status_badge")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                }
            }
        }
    }
}

private fun openBluetoothSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun openBatteryOptimizationSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun openNotificationListenerSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun openVoiceAssistantSettings(context: Context) {
    val launched = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!launched) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
