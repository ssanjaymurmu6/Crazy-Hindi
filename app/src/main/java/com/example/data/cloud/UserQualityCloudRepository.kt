package com.example.data.cloud

import android.content.Context
import androidx.annotation.Keep
import com.example.R
import com.example.data.model.DownloadQuality
import com.example.data.model.DownloadStatus
import com.example.data.model.VideoQuality
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

@Keep
@IgnoreExtraProperties
data class CloudUserQualityPrefsDoc(
    @DocumentId val id: String = "",
    val videoQuality: String = VideoQuality.AUTO.name,
    val downloadQuality: String = DownloadQuality.HD_720P.name,
    val lastVideoId: String = "",
    val ownerUid: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toVideoQuality(): VideoQuality = VideoQuality.fromName(videoQuality)
    fun toDownloadQuality(): DownloadQuality = DownloadQuality.fromName(downloadQuality)
}

@Keep
@IgnoreExtraProperties
data class CloudUserDownloadDoc(
    @DocumentId val id: String = "",
    val videoId: String = "",
    val videoTitle: String = "",
    val quality: String = DownloadQuality.HD_720P.name,
    val qualityLabel: String = DownloadQuality.HD_720P.shortLabel,
    val status: String = DownloadStatus.DOWNLOADING.name,
    val progressPercent: Long = 0L,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val ownerUid: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toDownloadQuality(): DownloadQuality = DownloadQuality.fromName(quality)
    fun toDownloadStatus(): DownloadStatus = DownloadStatus.fromName(status)
}

sealed interface QualityCloudSyncState {
    data object NeedsGoogleSignIn : QualityCloudSyncState
    data object Connecting : QualityCloudSyncState
    data class Live(
        val syncedDownloadsCount: Int = 0
    ) : QualityCloudSyncState
    data class Error(val message: String) : QualityCloudSyncState
}

class UserQualityCloudRepository(
    private val db: FirebaseFirestore
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private val auth = Firebase.auth

    val currentUserUid: String?
        get() = auth.currentUser?.uid?.takeIf { it.isNotBlank() }

    private fun requireUserId(): String =
        auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Please connect Google to sync quality & downloads in real time.")

    private fun sanitizeDocId(raw: String, fallbackPrefix: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        return cleaned.ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}" }
    }

    fun observePlaybackQualityPrefs(): Flow<CloudUserQualityPrefsDoc?> = flow {
        val uid = requireUserId()
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_PREFS/$DOC_PLAYBACK"
        emitAll(
            db.collection(COLLECTION_USERS)
                .document(uid)
                .collection(SUBCOLLECTION_PREFS)
                .document(DOC_PLAYBACK)
                .snapshots()
                .map { snapshot ->
                    if (!snapshot.exists()) {
                        null
                    } else {
                        snapshot.toObject(
                            CloudUserQualityPrefsDoc::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    fun observeUserDownloads(): Flow<List<CloudUserDownloadDoc>> = flow {
        val uid = requireUserId()
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_DOWNLOADS"
        emitAll(
            db.collection(COLLECTION_USERS)
                .document(uid)
                .collection(SUBCOLLECTION_DOWNLOADS)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudUserDownloadDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun savePlaybackQuality(
        videoQuality: VideoQuality,
        downloadQuality: DownloadQuality,
        lastVideoId: String = ""
    ): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google account not connected"))
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_PREFS/$DOC_PLAYBACK"
        return try {
            val safeVideoId = lastVideoId.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128)
            val docRef = db.collection(COLLECTION_USERS)
                .document(uid)
                .collection(SUBCOLLECTION_PREFS)
                .document(DOC_PLAYBACK)
            val exists = docRef.get().await().exists()
            val updateFields = mapOf(
                "videoQuality" to videoQuality.name,
                "downloadQuality" to downloadQuality.name,
                "lastVideoId" to safeVideoId,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(updateFields).await()
            } else {
                docRef.set(
                    updateFields + mapOf(
                        "ownerUid" to uid,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun syncDownloadRecord(
        videoId: String,
        videoTitle: String,
        quality: DownloadQuality,
        status: DownloadStatus,
        downloadedBytes: Long,
        totalBytes: Long
    ): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google account not connected"))
        val docId = sanitizeDocId(videoId, "vid")
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_DOWNLOADS/$docId"
        return try {
            val safeDownloaded = downloadedBytes.coerceAtLeast(0L)
            val safeTotal = totalBytes.coerceAtLeast(0L)
            val pct = when {
                status == DownloadStatus.COMPLETED -> 100L
                safeTotal > 0L -> ((safeDownloaded * 100L) / safeTotal).coerceIn(0L, 100L)
                else -> 0L
            }
            val docRef = db.collection(COLLECTION_USERS)
                .document(uid)
                .collection(SUBCOLLECTION_DOWNLOADS)
                .document(docId)
            val exists = docRef.get().await().exists()
            val updateFields = mapOf(
                "videoTitle" to videoTitle.trim().ifEmpty { docId }.take(140),
                "quality" to quality.name,
                "qualityLabel" to quality.shortLabel.take(24),
                "status" to status.name,
                "progressPercent" to pct,
                "downloadedBytes" to safeDownloaded,
                "totalBytes" to safeTotal,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(updateFields).await()
            } else {
                docRef.set(
                    updateFields + mapOf(
                        "videoId" to docId,
                        "ownerUid" to uid,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteDownloadRecord(videoId: String): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google account not connected"))
        val docId = sanitizeDocId(videoId, "vid")
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_DOWNLOADS/$docId"
        return try {
            db.collection(COLLECTION_USERS)
                .document(uid)
                .collection(SUBCOLLECTION_DOWNLOADS)
                .document(docId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    companion object {
        const val COLLECTION_USERS = "users"
        const val SUBCOLLECTION_PREFS = "preferences"
        const val SUBCOLLECTION_DOWNLOADS = "downloads"
        const val DOC_PLAYBACK = "playback"
    }
}
