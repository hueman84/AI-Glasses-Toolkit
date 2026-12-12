package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.meetings.MeetingRecordingMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.museBridgeDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "muse_bridge_preferences"
)

enum class TargetAssistant(
    val id: String,
    val displayName: String,
    val shortLabel: String
) {
    MUSE(
        id = "MUSE",
        displayName = "Muse Call",
        shortLabel = "Muse"
    ),
    GEMINI_LIVE(
        id = "GEMINI_LIVE",
        displayName = "Gemini Live",
        shortLabel = "Gemini Live"
    ),
    GEMINI_LIVE_CAMERA(
        id = "GEMINI_LIVE_CAMERA",
        displayName = "Gemini Live (Camera)",
        shortLabel = "Gemini Cam"
    ),
    GOOGLE_MEET(
        id = "GOOGLE_MEET",
        displayName = "Google Meet",
        shortLabel = "Meet"
    ),
    MEETING_NOTES(
        id = "MEETING_NOTES",
        displayName = "Meeting Notes",
        shortLabel = "Meeting Notes"
    );

    val isGeminiLiveFamily: Boolean
        get() = this == GEMINI_LIVE || this == GEMINI_LIVE_CAMERA

    fun toGestureAction(): GestureAction = when (this) {
        MUSE -> GestureAction.MUSE_CALL
        GEMINI_LIVE -> GestureAction.GEMINI_LIVE
        GEMINI_LIVE_CAMERA -> GestureAction.LAUNCH_GEMINI_LIVE_CAMERA
        GOOGLE_MEET -> GestureAction.GOOGLE_MEET
        MEETING_NOTES -> GestureAction.MEETING_NOTES
    }

    companion object {
        fun fromId(id: String?): TargetAssistant {
            return entries.firstOrNull { it.id == id } ?: MUSE
        }
    }
}

enum class GestureAction(
    val id: String,
    val displayName: String,
    val shortLabel: String
) {
    NONE(
        id = "NONE",
        displayName = "None",
        shortLabel = "Media"
    ),
    MUSE_CALL(
        id = "MUSE_CALL",
        displayName = "Launch Muse",
        shortLabel = "Muse"
    ),
    GEMINI_LIVE(
        id = "GEMINI_LIVE",
        displayName = "Launch Gemini Live",
        shortLabel = "Gemini"
    ),
    LAUNCH_GEMINI_LIVE_CAMERA(
        id = "LAUNCH_GEMINI_LIVE_CAMERA",
        displayName = "Launch Gemini Live (Camera)",
        shortLabel = "Gemini Cam"
    ),
    GOOGLE_MEET(
        id = "GOOGLE_MEET",
        displayName = "Google Meet",
        shortLabel = "Meet"
    ),
    MEETING_NOTES(
        id = "MEETING_NOTES",
        displayName = "Start / Stop Meeting Recording",
        shortLabel = "Notes"
    );

    fun toTargetAssistant(): TargetAssistant? = when (this) {
        NONE -> null
        MUSE_CALL -> TargetAssistant.MUSE
        GEMINI_LIVE -> TargetAssistant.GEMINI_LIVE
        LAUNCH_GEMINI_LIVE_CAMERA -> TargetAssistant.GEMINI_LIVE_CAMERA
        GOOGLE_MEET -> TargetAssistant.GOOGLE_MEET
        MEETING_NOTES -> TargetAssistant.MEETING_NOTES
    }

    companion object {
        val selectableActions: List<GestureAction> = listOf(
            MUSE_CALL,
            GEMINI_LIVE,
            LAUNCH_GEMINI_LIVE_CAMERA,
            MEETING_NOTES,
            NONE
        )

        fun fromId(id: String?, fallback: GestureAction): GestureAction {
            val resolved = entries.firstOrNull { it.id == id } ?: when (id) {
                TargetAssistant.MUSE.id -> MUSE_CALL
                TargetAssistant.GEMINI_LIVE.id -> GEMINI_LIVE
                TargetAssistant.GEMINI_LIVE_CAMERA.id -> LAUNCH_GEMINI_LIVE_CAMERA
                TargetAssistant.GOOGLE_MEET.id -> GOOGLE_MEET
                TargetAssistant.MEETING_NOTES.id -> MEETING_NOTES
                else -> fallback
            }
            return if (resolved == GOOGLE_MEET) fallback else resolved
        }
    }
}

data class MuseBridgeSettings(
    val defaultTargetAction: GestureAction = GestureAction.MUSE_CALL,
    // Single-Tap (KEYCODE_MEDIA_PLAY_PAUSE) is always kept unconsumed for normal phone media playback
    val singleTapAction: GestureAction = GestureAction.NONE,
    val doubleTapAction: GestureAction = GestureAction.MUSE_CALL,
    val tripleTapAction: GestureAction = GestureAction.MEETING_NOTES,
    val doubleDoubleTapAction: GestureAction = GestureAction.GEMINI_LIVE,
    val doubleDoubleTapDebounceMs: Int = DEFAULT_COMBO_DEBOUNCE_MS,
    val keywordRelayAction: GestureAction = GestureAction.GEMINI_LIVE,
    val keywordRelayPhrase: String = DEFAULT_KEYWORD_RELAY_PHRASE,
    val routeBluetoothSco: Boolean = false,
    val wakeScreenOnTrigger: Boolean = true,
    val triggerAgainToEndSession: Boolean = true,
    val volumeSwipeToEndCall: Boolean = true,
    val primeSilentAudio: Boolean = true,
    val autoReclaimMediaFocus: Boolean = true,
    val cooldownSeconds: Int = 5,
    val autoUnlockAndRelock: Boolean = false,
    val autoConfirmPin: Boolean = true,
    val keepMusicFocusedAfterHangUp: Boolean = false,
    val meetingRecordingMode: MeetingRecordingMode = MeetingRecordingMode.IN_PERSON
) {
    val defaultTargetAssistant: TargetAssistant
        get() = defaultTargetAction.toTargetAssistant() ?: TargetAssistant.MUSE

    val requiresMediaSession: Boolean
        get() = doubleTapAction != GestureAction.NONE ||
            tripleTapAction != GestureAction.NONE ||
            doubleDoubleTapAction != GestureAction.NONE

    val gestureSummaryBadge: String
        get() {
            val parts = buildList {
                if (doubleTapAction != GestureAction.NONE) add("2× ${doubleTapAction.shortLabel}")
                if (doubleDoubleTapAction != GestureAction.NONE) add("2×2 ${doubleDoubleTapAction.shortLabel}")
                if (tripleTapAction != GestureAction.NONE) add("3× ${tripleTapAction.shortLabel}")
                if (keywordRelayAction != GestureAction.NONE) add("Relay ${keywordRelayAction.shortLabel}")
            }
            return if (parts.isEmpty()) "UNMAPPED" else "${parts.size}/4 SLOTS"
        }

    companion object {
        const val MIN_COMBO_DEBOUNCE_MS = 600
        const val MAX_COMBO_DEBOUNCE_MS = 2_000
        const val DEFAULT_COMBO_DEBOUNCE_MS = 1_350
        const val DEFAULT_KEYWORD_RELAY_PHRASE = "TRIGGER_GEMINI"
    }
}

class MuseBridgePreferences(private val context: Context) {

    private object Keys {
        val DEFAULT_TARGET_ASSISTANT = stringPreferencesKey("default_target_assistant")
        val DOUBLE_TAP_ACTION = stringPreferencesKey("double_tap_action")
        val TRIPLE_TAP_ACTION = stringPreferencesKey("triple_tap_action")
        val DOUBLE_DOUBLE_TAP_ACTION = stringPreferencesKey("double_double_tap_action")
        val DOUBLE_DOUBLE_TAP_DEBOUNCE_MS = intPreferencesKey("double_double_tap_debounce_ms")
        val KEYWORD_RELAY_ACTION = stringPreferencesKey("keyword_relay_action")
        val KEYWORD_RELAY_PHRASE = stringPreferencesKey("keyword_relay_phrase")
        val FORCE_LEGACY_SCO = booleanPreferencesKey("force_legacy_sco_routing")
        val WAKE_SCREEN_ON_TRIGGER = booleanPreferencesKey("wake_screen_on_trigger")
        val VOLUME_SWIPE_TO_END = booleanPreferencesKey("volume_swipe_to_end_call")
        val AUTO_UNLOCK_AND_RELOCK = booleanPreferencesKey("auto_unlock_and_relock")
        val AUTO_CONFIRM_PIN = booleanPreferencesKey("auto_confirm_pin")
        val KEEP_MUSIC_FOCUSED_AFTER_HANGUP = booleanPreferencesKey("keep_music_focused_after_hangup")
        val MEETING_RECORDING_MODE = stringPreferencesKey("meeting_recording_mode")
    }

    val settingsFlow: Flow<MuseBridgeSettings> = context.museBridgeDataStore.data.map { prefs ->
        val savedDebounce = (prefs[Keys.DOUBLE_DOUBLE_TAP_DEBOUNCE_MS]
            ?: MuseBridgeSettings.DEFAULT_COMBO_DEBOUNCE_MS)
            .coerceIn(
                MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS,
                MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS
            )
        val savedPhrase = prefs[Keys.KEYWORD_RELAY_PHRASE]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: MuseBridgeSettings.DEFAULT_KEYWORD_RELAY_PHRASE

        val unifiedTapAndHoldAction = GestureAction.fromId(
            prefs[Keys.KEYWORD_RELAY_ACTION] ?: prefs[Keys.DEFAULT_TARGET_ASSISTANT],
            GestureAction.GEMINI_LIVE
        )

        MuseBridgeSettings(
            defaultTargetAction = unifiedTapAndHoldAction,
            singleTapAction = GestureAction.NONE,
            doubleTapAction = GestureAction.fromId(prefs[Keys.DOUBLE_TAP_ACTION], GestureAction.MUSE_CALL),
            tripleTapAction = GestureAction.fromId(prefs[Keys.TRIPLE_TAP_ACTION], GestureAction.MEETING_NOTES),
            doubleDoubleTapAction = GestureAction.fromId(
                prefs[Keys.DOUBLE_DOUBLE_TAP_ACTION],
                GestureAction.GEMINI_LIVE
            ),
            doubleDoubleTapDebounceMs = savedDebounce,
            keywordRelayAction = unifiedTapAndHoldAction,
            keywordRelayPhrase = savedPhrase,
            routeBluetoothSco = prefs[Keys.FORCE_LEGACY_SCO] ?: false,
            wakeScreenOnTrigger = prefs[Keys.WAKE_SCREEN_ON_TRIGGER] ?: true,
            triggerAgainToEndSession = true,
            volumeSwipeToEndCall = prefs[Keys.VOLUME_SWIPE_TO_END] ?: true,
            primeSilentAudio = true,
            autoReclaimMediaFocus = true,
            cooldownSeconds = 5,
            autoUnlockAndRelock = prefs[Keys.AUTO_UNLOCK_AND_RELOCK] ?: false,
            autoConfirmPin = prefs[Keys.AUTO_CONFIRM_PIN] ?: true,
            keepMusicFocusedAfterHangUp = prefs[Keys.KEEP_MUSIC_FOCUSED_AFTER_HANGUP] ?: false,
            meetingRecordingMode = MeetingRecordingMode.fromWire(prefs[Keys.MEETING_RECORDING_MODE])
        )
    }

    suspend fun setDefaultTargetAction(action: GestureAction) {
        context.museBridgeDataStore.edit {
            it[Keys.DEFAULT_TARGET_ASSISTANT] = action.id
            it[Keys.KEYWORD_RELAY_ACTION] = action.id
        }
    }

    suspend fun setDoubleTapAction(action: GestureAction) {
        context.museBridgeDataStore.edit { it[Keys.DOUBLE_TAP_ACTION] = action.id }
    }

    suspend fun setTripleTapAction(action: GestureAction) {
        context.museBridgeDataStore.edit { it[Keys.TRIPLE_TAP_ACTION] = action.id }
    }

    suspend fun setDoubleDoubleTapAction(action: GestureAction) {
        context.museBridgeDataStore.edit { it[Keys.DOUBLE_DOUBLE_TAP_ACTION] = action.id }
    }

    suspend fun setDoubleDoubleTapDebounceMs(debounceMs: Int) {
        val clamped = debounceMs.coerceIn(
            MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS,
            MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS
        )
        context.museBridgeDataStore.edit { it[Keys.DOUBLE_DOUBLE_TAP_DEBOUNCE_MS] = clamped }
    }

    suspend fun setKeywordRelayAction(action: GestureAction) {
        context.museBridgeDataStore.edit {
            it[Keys.KEYWORD_RELAY_ACTION] = action.id
            it[Keys.DEFAULT_TARGET_ASSISTANT] = action.id
        }
    }

    suspend fun setKeywordRelayPhrase(phrase: String) {
        val sanitized = phrase.trim().ifEmpty { MuseBridgeSettings.DEFAULT_KEYWORD_RELAY_PHRASE }
        context.museBridgeDataStore.edit { it[Keys.KEYWORD_RELAY_PHRASE] = sanitized }
    }

    suspend fun setRouteBluetoothSco(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.FORCE_LEGACY_SCO] = enabled }
    }

    suspend fun setWakeScreenOnTrigger(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.WAKE_SCREEN_ON_TRIGGER] = enabled }
    }

    suspend fun setVolumeSwipeToEndCall(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.VOLUME_SWIPE_TO_END] = enabled }
    }

    suspend fun setAutoUnlockAndRelock(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.AUTO_UNLOCK_AND_RELOCK] = enabled }
    }

    suspend fun setAutoConfirmPin(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.AUTO_CONFIRM_PIN] = enabled }
    }

    suspend fun setKeepMusicFocusedAfterHangUp(enabled: Boolean) {
        context.museBridgeDataStore.edit { it[Keys.KEEP_MUSIC_FOCUSED_AFTER_HANGUP] = enabled }
    }

    suspend fun setMeetingRecordingMode(mode: MeetingRecordingMode) {
        context.museBridgeDataStore.edit { it[Keys.MEETING_RECORDING_MODE] = mode.wireValue }
    }
}
