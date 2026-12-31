package com.example.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.model.VideoDownload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class UploadedVideoInfo(
    val fileUri: String,
    val localPath: String,
    val displayName: String,
    val sizeBytes: Long,
    val durationMinutes: Int
) {
    val formattedSize: String
        get() = VideoDownload.formatBytes(sizeBytes)
}

data class UploadedThumbnailInfo(
    val fileUri: String,
    val localPath: String,
    val sizeBytes: Long
) {
    val formattedSize: String
        get() = VideoDownload.formatBytes(sizeBytes)
}

object LocalVideoUploadHelper {

    suspend fun importVideoFromUri(
        context: Context,
        sourceUri: Uri
    ): Result<UploadedVideoInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val appContext = context.applicationContext
            val resolver = appContext.contentResolver
            val uploadsDir = File(appContext.filesDir, "uploads").apply {
                if (!exists()) mkdirs()
            }

            val rawName = resolver.query(sourceUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
                ?.takeIf { it.isNotBlank() }
                ?: "uploaded_video.mp4"

            val mimeType = resolver.getType(sourceUri).orEmpty()
            val ext = rawName.substringAfterLast('.', "").lowercase().takeIf {
                it in setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")
            } ?: when {
                mimeType.contains("webm") -> "webm"
                mimeType.contains("quicktime") -> "mov"
                mimeType.contains("matroska") -> "mkv"
                else -> "mp4"
            }

            val targetFile = File(uploadsDir, "vid_${UUID.randomUUID().toString().take(12)}.$ext")
            val input = resolver.openInputStream(sourceUri)
                ?: throw IllegalStateException("Could not open selected video file.")

            var copiedBytes = 0L
            input.use { src ->
                FileOutputStream(targetFile).use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read == -1) break
                        dst.write(buffer, 0, read)
                        copiedBytes += read
                    }
                    dst.flush()
                }
            }

            if (copiedBytes <= 0L) {
                targetFile.delete()
                throw IllegalStateException("Selected video file is empty.")
            }

            val durationMinutes = extractDurationMinutes(targetFile.absolutePath)
            UploadedVideoInfo(
                fileUri = Uri.fromFile(targetFile).toString(),
                localPath = targetFile.absolutePath,
                displayName = rawName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim(),
                sizeBytes = copiedBytes,
                durationMinutes = durationMinutes
            )
        }
    }

    private fun extractDurationMinutes(filePath: String): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(filePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durationMs > 0L) {
                ((durationMs + 59_999L) / 60_000L).toInt().coerceIn(1, 300)
            } else {
                10
            }
        } catch (_: Exception) {
            10
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun isLocalStream(url: String): Boolean {
        val clean = url.trim().lowercase()
        return clean.startsWith("file://") || clean.startsWith("content://")
    }

    fun formatLocalFileLabel(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return "Local video"
        val path = uri.path ?: return "Local video"
        val file = File(path)
        return if (file.exists()) {
            "Local upload · ${VideoDownload.formatBytes(file.length())}"
        } else {
            "Local upload"
        }
    }

    suspend fun importThumbnailFromUri(
        context: Context,
        sourceUri: Uri
    ): Result<UploadedThumbnailInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val appContext = context.applicationContext
            val resolver = appContext.contentResolver
            val thumbsDir = File(appContext.filesDir, "thumbnails").apply {
                if (!exists()) mkdirs()
            }

            val targetFile = File(thumbsDir, "thumb_${UUID.randomUUID().toString().take(12)}.jpg")
            val decoded = resolver.openInputStream(sourceUri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }

            if (decoded != null) {
                val scaled = scaleBitmapIfNeeded(decoded, maxDimension = 1280)
                FileOutputStream(targetFile).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    out.flush()
                }
                if (scaled !== decoded) {
                    scaled.recycle()
                }
                decoded.recycle()
            } else {
                val input = resolver.openInputStream(sourceUri)
                    ?: throw IllegalStateException("Could not open selected image.")
                input.use { src ->
                    FileOutputStream(targetFile).use { dst ->
                        src.copyTo(dst)
                        dst.flush()
                    }
                }
            }

            if (!targetFile.exists() || targetFile.length() <= 0L) {
                targetFile.delete()
                throw IllegalStateException("Selected thumbnail image is empty.")
            }

            UploadedThumbnailInfo(
                fileUri = Uri.fromFile(targetFile).toString(),
                localPath = targetFile.absolutePath,
                sizeBytes = targetFile.length()
            )
        }
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxDimension || w <= 0 || h <= 0) return bitmap
        val ratio = maxDimension.toFloat() / longest.toFloat()
        val targetW = (w * ratio).toInt().coerceAtLeast(1)
        val targetH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    fun isCustomThumbnail(url: String): Boolean {
        val clean = url.trim().lowercase()
        return clean.startsWith("http://") ||
            clean.startsWith("https://") ||
            clean.startsWith("file://") ||
            clean.startsWith("content://")
    }

    fun formatLocalThumbnailLabel(url: String): String {
        if (!isLocalStream(url)) return "Custom URL thumbnail"
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return "Uploaded thumbnail"
        val path = uri.path ?: return "Uploaded thumbnail"
        val file = File(path)
        return if (file.exists()) {
            "Uploaded · ${VideoDownload.formatBytes(file.length())}"
        } else {
            "Uploaded thumbnail"
        }
    }

    suspend fun importProfilePhotoFromUri(
        context: Context,
        sourceUri: Uri,
        accountKey: String
    ): Result<UploadedThumbnailInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val appContext = context.applicationContext
            val resolver = appContext.contentResolver
            val safeKey = accountKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "guest" }
            val avatarsDir = File(appContext.filesDir, "avatars").apply {
                if (!exists()) mkdirs()
            }

            // Read EXIF orientation if available (API 24+ InputStream overload)
            val orientation = runCatching {
                resolver.openInputStream(sourceUri)?.use { stream ->
                    android.media.ExifInterface(stream).getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )
                }
            }.getOrNull() ?: android.media.ExifInterface.ORIENTATION_NORMAL

            // Bounds pass to avoid OOM on large camera photos
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(sourceUri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 512)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }

            val rawBitmap = resolver.openInputStream(sourceUri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: throw IllegalStateException("Could not decode selected photo.")

            val rotated = applyExifOrientation(rawBitmap, orientation)
            if (rotated !== rawBitmap) rawBitmap.recycle()

            val cropped = centerCropSquare(rotated)
            if (cropped !== rotated) rotated.recycle()

            val finalBitmap = scaleBitmapIfNeeded(cropped, maxDimension = 512)
            if (finalBitmap !== cropped) cropped.recycle()

            val targetFile = File(avatarsDir, "avatar_${safeKey}_${System.currentTimeMillis()}.jpg")
            FileOutputStream(targetFile).use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                out.flush()
            }
            finalBitmap.recycle()

            if (!targetFile.exists() || targetFile.length() <= 0L) {
                targetFile.delete()
                throw IllegalStateException("Could not save selected profile photo.")
            }

            // Remove previous avatar files for this same account key
            avatarsDir.listFiles()?.forEach { existing ->
                if (existing.isFile &&
                    existing.name.startsWith("avatar_${safeKey}_") &&
                    existing.absolutePath != targetFile.absolutePath
                ) {
                    existing.delete()
                }
            }

            UploadedThumbnailInfo(
                fileUri = Uri.fromFile(targetFile).toString(),
                localPath = targetFile.absolutePath,
                sizeBytes = targetFile.length()
            )
        }
    }

    fun deleteProfilePhotoFile(fileUri: String?) {
        if (fileUri.isNullOrBlank()) return
        val uri = runCatching { Uri.parse(fileUri) }.getOrNull() ?: return
        if (uri.scheme != "file") return
        val path = uri.path ?: return
        if (!path.contains("/avatars/")) return
        runCatching {
            val file = File(path)
            if (file.exists() && file.isFile) file.delete()
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqSize: Int): Int {
        var inSampleSize = 1
        if (height > reqSize || width > reqSize) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= reqSize && (halfW / inSampleSize) >= reqSize) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrElse { bitmap }
    }

    private fun centerCropSquare(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || w == h) return bitmap
        val size = minOf(w, h)
        val x = (w - size) / 2
        val y = (h - size) / 2
        return Bitmap.createBitmap(bitmap, x, y, size, size)
    }
}
