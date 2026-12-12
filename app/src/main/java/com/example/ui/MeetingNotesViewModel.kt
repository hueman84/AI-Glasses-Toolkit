package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.meetings.MeetingNote
import com.example.meetings.MeetingNotesRepository
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingSessionUiState
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface MeetingNotesListUiState {
    data object Loading : MeetingNotesListUiState
    data class Success(val notes: List<MeetingNote>) : MeetingNotesListUiState
    data class Error(val message: String) : MeetingNotesListUiState
}

class MeetingNotesViewModel(
    private val repository: MeetingNotesRepository,
    private val currentUserId: String
) : ViewModel() {

    val sessionState: StateFlow<MeetingSessionUiState> = MeetingSessionController.state

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events.asSharedFlow()

    val notesState: StateFlow<MeetingNotesListUiState> = repository.observeNotes(currentUserId)
        .map<List<MeetingNote>, MeetingNotesListUiState> { notes ->
            MeetingNotesListUiState.Success(notes)
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing meeting notes", rootError)
            emit(
                MeetingNotesListUiState.Error(
                    rootError.localizedMessage ?: "Failed to load meeting notes."
                )
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = MeetingNotesListUiState.Loading
        )

    fun renameNote(noteId: String, newTitle: String) {
        viewModelScope.launch {
            val result = repository.renameNote(currentUserId, noteId, newTitle)
            result.fold(
                onSuccess = { _events.tryEmit("Meeting renamed") },
                onFailure = { err ->
                    _events.tryEmit(err.localizedMessage ?: "Could not rename meeting note")
                }
            )
        }
    }

    fun deleteNote(noteId: String) {
        viewModelScope.launch {
            val result = repository.deleteNote(currentUserId, noteId)
            result.fold(
                onSuccess = { _events.tryEmit("Meeting note deleted") },
                onFailure = { err ->
                    _events.tryEmit(err.localizedMessage ?: "Could not delete meeting note")
                }
            )
        }
    }

    private companion object {
        const val TAG = "MeetingNotesVM"
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
