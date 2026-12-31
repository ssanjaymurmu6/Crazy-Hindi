package com.example.data.local

import android.content.Context
import com.example.data.model.DownloadHistoryStatus
import com.example.data.model.DownloadQuality
import com.example.data.model.DownloadStatus
import com.example.data.model.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class VideoDownloadManager(
    context: Context,
    private val dao: KinoDao
) {
    private val appContext = context.applicationContext
    private val downloadsDir = File(appContext.filesDir, "downloads").apply {
        if (!exists()) mkdirs()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeMeta = ConcurrentHashMap<String, Triple<String, String, String>>() // title, genre, qualityLabel

    fun getDeviceStorageStatus(): DeviceStorageStatus = DeviceStorageMonitor.read(appContext)

    fun startDownload(
        video: VideoItem,
        quality: DownloadQuality = DownloadQuality.HD_720P,
        forceReplace: Boolean = false,
        onStatusUpdate: ((videoId: String, title: String, quality: DownloadQuality, status: DownloadStatus, downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        if (activeJobs[video.id]?.isActive == true) {
            if (!forceReplace) return
            activeJobs.remove(video.id)?.cancel()
        }
        val resolvedUrl = resolveQualityUrl(video.streamUrl, quality)
        val extension = resolvedUrl
            .substringBefore('?')
            .substringAfterLast('.', "mp4")
            .lowercase()
            .takeIf { it in setOf("mp4", "mov", "webm", "mkv") }
            ?: "mp4"
        val safeId = video.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val targetFile = File(downloadsDir, "$safeId.$extension")
        val tempFile = File(downloadsDir, "$safeId.$extension.part")
        activeMeta[video.id] = Triple(video.title, video.genre, quality.shortLabel)

        val job = scope.launch {
            val startedAt = System.currentTimeMillis()
            var connection: HttpURLConnection? = null
            try {
                dao.upsertDownload(
                    VideoDownloadEntity(
                        videoId = video.id,
                        localFilePath = targetFile.absolutePath,
                        status = DownloadStatus.DOWNLOADING.name,
                        downloadedBytes = 0L,
                        totalBytes = 0L,
                        errorMessage = "",
                        qualityLabel = quality.shortLabel,
                        createdAt = startedAt
                    )
                )

                onStatusUpdate?.invoke(video.id, video.title, quality, DownloadStatus.DOWNLOADING, 0L, 0L)

                connection = openFollowingRedirects(resolvedUrl)
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Server returned HTTP $code")
                }

                val totalBytes = connection.contentLengthLong.coerceAtLeast(0L)
                val requiredBytes = if (totalBytes > 0L) {
                    totalBytes
                } else {
                    DeviceStorageMonitor.estimateDownloadBytes(video.durationSeconds, quality)
                }
                val preflightStorage = DeviceStorageMonitor.read(appContext)
                if (!preflightStorage.canFitDownload(requiredBytes)) {
                    throw IllegalStateException(
                        "Insufficient device storage (need ~${com.example.data.model.VideoDownload.formatBytes(requiredBytes)} + 200 MB free, ${preflightStorage.freeLabel} available)"
                    )
                }

                var downloadedBytes = 0L
                var lastEmitTime = 0L
                var lastCloudEmitTime = 0L
                var lastStorageCheckBytes = 0L

                if (tempFile.exists()) tempFile.delete()
                connection.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (isActive) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            if (downloadedBytes - lastStorageCheckBytes >= 2L * 1024 * 1024) {
                                lastStorageCheckBytes = downloadedBytes
                                val liveStorage = DeviceStorageMonitor.read(appContext)
                                if (liveStorage.hasValidReading && liveStorage.availableBytes < DeviceStorageMonitor.MIN_SAFE_FREE_BYTES) {
                                    throw IllegalStateException("Download stopped: device storage is critically low (${liveStorage.freeLabel} free)")
                                }
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastEmitTime >= 350L) {
                                lastEmitTime = now
                                dao.upsertDownload(
                                    VideoDownloadEntity(
                                        videoId = video.id,
                                        localFilePath = targetFile.absolutePath,
                                        status = DownloadStatus.DOWNLOADING.name,
                                        downloadedBytes = downloadedBytes,
                                        totalBytes = totalBytes,
                                        errorMessage = "",
                                        qualityLabel = quality.shortLabel,
                                        createdAt = startedAt
                                    )
                                )
                            }
                            if (now - lastCloudEmitTime >= 1_200L) {
                                lastCloudEmitTime = now
                                onStatusUpdate?.invoke(
                                    video.id,
                                    video.title,
                                    quality,
                                    DownloadStatus.DOWNLOADING,
                                    downloadedBytes,
                                    totalBytes
                                )
                            }
                        }
                        output.flush()
                    }
                }

                if (!isActive) {
                    tempFile.delete()
                    return@launch
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }

                val finalTotal = if (totalBytes > 0L) totalBytes else downloadedBytes
                dao.upsertDownload(
                    VideoDownloadEntity(
                        videoId = video.id,
                        localFilePath = targetFile.absolutePath,
                        status = DownloadStatus.COMPLETED.name,
                        downloadedBytes = downloadedBytes,
                        totalBytes = finalTotal,
                        errorMessage = "",
                        qualityLabel = quality.shortLabel,
                        createdAt = startedAt
                    )
                )
                onStatusUpdate?.invoke(
                    video.id,
                    video.title,
                    quality,
                    DownloadStatus.COMPLETED,
                    downloadedBytes,
                    finalTotal
                )
                dao.insertDownloadHistory(
                    DownloadHistoryEntity(
                        videoId = video.id,
                        videoTitle = video.title,
                        genre = video.genre,
                        qualityLabel = quality.shortLabel,
                        sizeBytes = downloadedBytes,
                        status = DownloadHistoryStatus.COMPLETED.name,
                        message = "Saved offline in ${quality.shortLabel}",
                        timestamp = System.currentTimeMillis()
                    )
                )
                onComplete(true, "Saved \"${video.title}\" (${quality.shortLabel}) for offline viewing")
            } catch (ce: CancellationException) {
                tempFile.delete()
                dao.deleteDownloadById(video.id)
                dao.insertDownloadHistory(
                    DownloadHistoryEntity(
                        videoId = video.id,
                        videoTitle = video.title,
                        genre = video.genre,
                        qualityLabel = quality.shortLabel,
                        sizeBytes = 0L,
                        status = DownloadHistoryStatus.CANCELLED.name,
                        message = "Cancelled by user",
                        timestamp = System.currentTimeMillis()
                    )
                )
                throw ce
            } catch (e: Exception) {
                tempFile.delete()
                val message = e.localizedMessage ?: "Download failed"
                dao.upsertDownload(
                    VideoDownloadEntity(
                        videoId = video.id,
                        localFilePath = targetFile.absolutePath,
                        status = DownloadStatus.FAILED.name,
                        downloadedBytes = 0L,
                        totalBytes = 0L,
                        errorMessage = message,
                        qualityLabel = quality.shortLabel,
                        createdAt = startedAt
                    )
                )
                onStatusUpdate?.invoke(
                    video.id,
                    video.title,
                    quality,
                    DownloadStatus.FAILED,
                    0L,
                    0L
                )
                dao.insertDownloadHistory(
                    DownloadHistoryEntity(
                        videoId = video.id,
                        videoTitle = video.title,
                        genre = video.genre,
                        qualityLabel = quality.shortLabel,
                        sizeBytes = 0L,
                        status = DownloadHistoryStatus.FAILED.name,
                        message = message,
                        timestamp = System.currentTimeMillis()
                    )
                )
                onComplete(false, "Download failed: $message")
            } finally {
                connection?.disconnect()
                activeJobs.remove(video.id)
                activeMeta.remove(video.id)
            }
        }
        activeJobs[video.id] = job
    }

    fun cancelAndDelete(
        videoId: String,
        videoTitle: String? = null,
        genre: String = ""
    ) {
        val wasRunning = activeJobs.remove(videoId)?.let { job ->
            job.cancel()
            true
        } ?: false
        val meta = activeMeta.remove(videoId)
        scope.launch {
            val existing = dao.getDownloadOnce(videoId)
            val savedBytes = existing?.downloadedBytes ?: 0L
            val savedQuality = existing?.qualityLabel ?: meta?.third ?: DownloadQuality.HD_720P.shortLabel
            if (existing != null) {
                File(existing.localFilePath).takeIf { it.exists() }?.delete()
                File("${existing.localFilePath}.part").takeIf { it.exists() }?.delete()
            }
            dao.deleteDownloadById(videoId)
            if (!wasRunning && existing != null && existing.status == DownloadStatus.COMPLETED.name) {
                dao.insertDownloadHistory(
                    DownloadHistoryEntity(
                        videoId = videoId,
                        videoTitle = videoTitle ?: meta?.first ?: videoId,
                        genre = genre.ifBlank { meta?.second.orEmpty() },
                        qualityLabel = savedQuality,
                        sizeBytes = savedBytes,
                        status = DownloadHistoryStatus.REMOVED.name,
                        message = "Removed from offline storage",
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private fun resolveQualityUrl(baseUrl: String, quality: DownloadQuality): String {
        val lower = baseUrl.lowercase()
        return when {
            lower.contains("sintel_trailer-") -> {
                val target = when (quality) {
                    DownloadQuality.UHD_4K -> "2160p"
                    DownloadQuality.FHD_1080P -> "1080p"
                    DownloadQuality.HD_720P -> "720p"
                    else -> "480p"
                }
                baseUrl.replace(Regex("(2160p|4k|1080p|720p|480p)", RegexOption.IGNORE_CASE), target)
            }
            else -> baseUrl
        }
    }

    private fun openFollowingRedirects(urlString: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = urlString
        repeat(maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "AllCrazyHindi/1.0 (Linux; Android)")
            }
            val code = conn.responseCode
            if (code in listOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, HttpURLConnection.HTTP_SEE_OTHER, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IllegalStateException("Redirect missing Location")
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }
}
