package com.example.data.cloud

import android.net.Uri
import android.webkit.MimeTypeMap
import com.example.data.local.KinoRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.storage.StorageException
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.UUID

object CloudMediaUploader {

    private const val VIDEOS_FOLDER = "catalog_media/videos"
    private const val THUMBNAILS_FOLDER = "catalog_media/thumbnails"

    fun isOnlineAdminSignedIn(): Boolean {
        val user = Firebase.auth.currentUser ?: return false
        val email = user.email?.trim().orEmpty()
        return user.isEmailVerified && email.equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true)
    }

    suspend fun uploadVideoFile(
        localFile: File,
        onProgress: (percent: Int, transferredBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> }
    ): Result<String> {
        if (!localFile.exists() || localFile.length() <= 0L) {
            return Result.failure(IllegalArgumentException("Local video file not found or empty."))
        }
        val user = Firebase.auth.currentUser
            ?: return Result.failure(IllegalStateException("Connect your Admin Google account first to upload videos online."))
        if (!user.email.equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true) || !user.isEmailVerified) {
            return Result.failure(SecurityException("Only the verified Admin (${KinoRepository.SOLE_ADMIN_EMAIL}) can upload videos online."))
        }

        val ext = localFile.extension.lowercase().ifBlank { "mp4" }
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "mkv" -> "video/x-matroska"
                "3gp" -> "video/3gpp"
                else -> "video/mp4"
            }
        val safeName = "vid_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.$ext"
        val ref = Firebase.storage.reference.child("$VIDEOS_FOLDER/$safeName")
        val metadata = StorageMetadata.Builder()
            .setContentType(mimeType)
            .setCustomMetadata("uploadedByUid", user.uid)
            .build()

        return try {
            val uploadTask = ref.putFile(Uri.fromFile(localFile), metadata)
            uploadTask.addOnProgressListener { snapshot ->
                val total = snapshot.totalByteCount.coerceAtLeast(localFile.length())
                val transferred = snapshot.bytesTransferred.coerceIn(0L, total)
                val pct = if (total > 0L) ((transferred * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(pct, transferred, total)
            }
            uploadTask.await()
            val downloadUrl = ref.downloadUrl.await().toString()
            onProgress(100, localFile.length(), localFile.length())
            Result.success(downloadUrl)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: StorageException) {
            Result.failure(IllegalStateException(describeStorageError(se)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Cloud video upload failed."))
        }
    }

    suspend fun uploadThumbnailFile(
        localFile: File,
        onProgress: (percent: Int) -> Unit = {}
    ): Result<String> {
        if (!localFile.exists() || localFile.length() <= 0L) {
            return Result.failure(IllegalArgumentException("Thumbnail file not found or empty."))
        }
        val user = Firebase.auth.currentUser
            ?: return Result.failure(IllegalStateException("Connect your Admin Google account first to upload thumbnails online."))
        if (!user.email.equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true) || !user.isEmailVerified) {
            return Result.failure(SecurityException("Only the verified Admin (${KinoRepository.SOLE_ADMIN_EMAIL}) can upload thumbnails online."))
        }

        val safeName = "thumb_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg"
        val ref = Firebase.storage.reference.child("$THUMBNAILS_FOLDER/$safeName")
        val metadata = StorageMetadata.Builder()
            .setContentType("image/jpeg")
            .setCustomMetadata("uploadedByUid", user.uid)
            .build()

        return try {
            val uploadTask = ref.putFile(Uri.fromFile(localFile), metadata)
            uploadTask.addOnProgressListener { snapshot ->
                val total = snapshot.totalByteCount.coerceAtLeast(localFile.length())
                val transferred = snapshot.bytesTransferred.coerceIn(0L, total)
                val pct = if (total > 0L) ((transferred * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(pct)
            }
            uploadTask.await()
            val downloadUrl = ref.downloadUrl.await().toString()
            onProgress(100)
            Result.success(downloadUrl)
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: StorageException) {
            Result.failure(IllegalStateException(describeStorageError(se)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Cloud thumbnail upload failed."))
        }
    }

    private fun describeStorageError(error: StorageException): String = when (error.errorCode) {
        StorageException.ERROR_BUCKET_NOT_FOUND,
        StorageException.ERROR_PROJECT_NOT_FOUND ->
            "Firebase Cloud Storage isn't enabled yet in Firebase Console. Enable Storage or paste an https:// stream URL."
        StorageException.ERROR_NOT_AUTHENTICATED ->
            "Connect your Admin Google account to upload videos online."
        StorageException.ERROR_NOT_AUTHORIZED ->
            "Firebase Storage rules blocked upload. Allow verified admin writes to catalog_media/ in Storage Rules."
        StorageException.ERROR_QUOTA_EXCEEDED ->
            "Firebase Storage quota exceeded. Upgrade bucket or paste an https:// stream URL."
        else ->
            error.localizedMessage ?: "Cloud upload failed (code ${error.errorCode})."
    }
}
