package com.example.meetings

import android.content.Context
import com.example.R
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class MeetingNotesRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in with Google before accessing Meeting Notes.")
    }

    private fun notesCollection(userId: String) =
        db.collection("users").document(userId).collection("meeting_notes")

    fun observeNotes(userId: String): Flow<List<MeetingNote>> {
        val path = "users/$userId/meeting_notes"
        return notesCollection(userId)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(
                    MeetingNote::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
            }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val exceptionToLog = firestoreError ?: (error as? Exception)
                if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                    handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                }
                throw error
            }
    }

    suspend fun createNote(
        analysis: GeneratedMeetingAnalysis,
        durationSec: Long,
        audioSource: MeetingAudioSource,
        triggerOrigin: MeetingTriggerOrigin
    ): Result<String> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/meeting_notes"
        return try {
            val uid = requireUserId()
            val sanitizedTitle = analysis.title.trim().take(MAX_TITLE_LEN).ifBlank { "Meeting Note" }
            val sanitizedSummary = analysis.summary.trim().take(MAX_SUMMARY_LEN)
            val sanitizedKeyPoints = analysis.keyPoints
                .map { it.trim().take(300) }
                .filter { it.isNotEmpty() }
                .take(MAX_KEY_POINTS)
            val sanitizedActionItems = analysis.actionItems
                .map { it.trim().take(300) }
                .filter { it.isNotEmpty() }
                .take(MAX_ACTION_ITEMS)
            val sanitizedTranscript = analysis.transcript.trim().take(MAX_TRANSCRIPT_LEN)
            val clampedDuration = durationSec.coerceIn(0L, MAX_DURATION_SEC)

            val docRef = notesCollection(uid).document()
            docPath = docRef.path

            val payload = mapOf(
                "userId" to uid,
                "title" to sanitizedTitle,
                "summary" to sanitizedSummary,
                "keyPoints" to sanitizedKeyPoints,
                "actionItems" to sanitizedActionItems,
                "transcript" to sanitizedTranscript,
                "durationSec" to clampedDuration,
                "audioSource" to audioSource.wireValue,
                "triggerOrigin" to triggerOrigin.wireValue,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun renameNote(userId: String, noteId: String, newTitle: String): Result<Unit> {
        val docPath = "users/$userId/meeting_notes/$noteId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch; refusing cross-user write." }
            require(noteId.isNotBlank()) { "Note ID must not be blank." }
            val trimmedTitle = newTitle.trim().take(MAX_TITLE_LEN)
            require(trimmedTitle.isNotEmpty()) { "Title cannot be empty." }

            notesCollection(userId).document(noteId).update(
                mapOf(
                    "title" to trimmedTitle,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteNote(userId: String, noteId: String): Result<Unit> {
        val docPath = "users/$userId/meeting_notes/$noteId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch; refusing cross-user delete." }
            require(noteId.isNotBlank()) { "Note ID must not be blank." }

            notesCollection(userId).document(noteId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    companion object {
        const val MAX_TITLE_LEN = 160
        const val MAX_SUMMARY_LEN = 4000
        const val MAX_TRANSCRIPT_LEN = 40000
        const val MAX_KEY_POINTS = 25
        const val MAX_ACTION_ITEMS = 30
        const val MAX_DURATION_SEC = 28800L
    }
}
