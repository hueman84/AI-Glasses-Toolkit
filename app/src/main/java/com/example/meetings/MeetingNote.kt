package com.example.meetings

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class MeetingRecordingMode(
    val wireValue: String,
    val shortLabel: String,
    val title: String,
    val subtitle: String,
    val requiresPlaybackCapture: Boolean,
    val targetPackageName: String? = null
) {
    TEAMS_CALL(
        wireValue = "TEAMS_CALL",
        shortLabel = "Teams",
        title = "Microsoft Teams (Both Sides)",
        subtitle = "Captures incoming Teams call audio mixed with your Ray-Ban Meta glasses mic",
        requiresPlaybackCapture = true,
        targetPackageName = "com.microsoft.teams"
    ),
    GOOGLE_MEET(
        wireValue = "GOOGLE_MEET",
        shortLabel = "Google Meet",
        title = "Google Meet (Both Sides)",
        subtitle = "Captures incoming Google Meet call audio mixed with your Ray-Ban Meta glasses mic",
        requiresPlaybackCapture = true,
        targetPackageName = "com.google.android.apps.tachyon"
    ),
    IN_PERSON(
        wireValue = "IN_PERSON",
        shortLabel = "In-Person",
        title = "In-Person (Glasses Mic Only)",
        subtitle = "Captures live in-room conversations via your Ray-Ban Meta glasses mic",
        requiresPlaybackCapture = false,
        targetPackageName = null
    );

    companion object {
        fun fromWire(raw: String?): MeetingRecordingMode {
            return entries.firstOrNull { it.wireValue == raw } ?: IN_PERSON
        }
    }
}

enum class MeetingAudioSource(val wireValue: String, val label: String) {
    GLASSES_MIC("GLASSES_MIC", "In-Person · Glasses Mic"),
    PHONE_MIC("PHONE_MIC", "In-Person · Phone Mic"),
    TEAMS_DUAL_STREAM("TEAMS_DUAL_STREAM", "Teams · Both Sides"),
    GOOGLE_MEET_DUAL_STREAM("GOOGLE_MEET_DUAL_STREAM", "Google Meet · Both Sides");

    val isDualStreamVoip: Boolean
        get() = this == TEAMS_DUAL_STREAM || this == GOOGLE_MEET_DUAL_STREAM

    val usesGlassesMic: Boolean
        get() = this == GLASSES_MIC || this == TEAMS_DUAL_STREAM || this == GOOGLE_MEET_DUAL_STREAM

    companion object {
        fun fromWire(raw: String?): MeetingAudioSource {
            return entries.firstOrNull { it.wireValue == raw } ?: PHONE_MIC
        }
    }
}

enum class MeetingTriggerOrigin(val wireValue: String, val label: String) {
    GLASSES_GESTURE("GLASSES_GESTURE", "Glasses Gesture"),
    IN_APP("IN_APP", "In-App");

    companion object {
        fun fromWire(raw: String?): MeetingTriggerOrigin {
            return entries.firstOrNull { it.wireValue == raw } ?: IN_APP
        }
    }
}

@Keep
@IgnoreExtraProperties
data class MeetingNote(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val summary: String = "",
    val keyPoints: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val transcript: String = "",
    val durationSec: Long = 0L,
    val audioSource: String = MeetingAudioSource.PHONE_MIC.wireValue,
    val triggerOrigin: String = MeetingTriggerOrigin.IN_APP.wireValue,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val resolvedAudioSource: MeetingAudioSource
        get() = MeetingAudioSource.fromWire(audioSource)

    val resolvedTriggerOrigin: MeetingTriggerOrigin
        get() = MeetingTriggerOrigin.fromWire(triggerOrigin)
}

data class GeneratedMeetingAnalysis(
    val title: String,
    val summary: String,
    val keyPoints: List<String>,
    val actionItems: List<String>,
    val transcript: String
)
