package com.example.data.local

import android.content.Context
import android.os.StatFs
import com.example.data.model.DownloadQuality
import com.example.data.model.MembershipTier
import com.example.data.model.VideoDownload
import java.io.File

enum class StorageHealth(val label: String) {
    HEALTHY("Healthy"),
    LOW("Low Space"),
    CRITICAL("Critical")
}

data class DeviceStorageStatus(
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long,
    val appDownloadsBytes: Long,
    val usedPercent: Int,
    val health: StorageHealth
) {
    val hasValidReading: Boolean
        get() = totalBytes > 0L

    val freeFraction: Float
        get() = if (totalBytes > 0L) (availableBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f

    val appDownloadsFraction: Float
        get() = if (totalBytes > 0L) (appDownloadsBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f

    val otherUsedFraction: Float
        get() = if (totalBytes > 0L) {
            ((usedBytes - appDownloadsBytes).coerceAtLeast(0L).toFloat() / totalBytes).coerceIn(0f, 1f)
        } else {
            0f
        }

    val freeLabel: String
        get() = VideoDownload.formatBytes(availableBytes)

    val usedLabel: String
        get() = VideoDownload.formatBytes(usedBytes)

    val totalLabel: String
        get() = VideoDownload.formatBytes(totalBytes)

    val appDownloadsLabel: String
        get() = VideoDownload.formatBytes(appDownloadsBytes)

    fun canFitDownload(
        requiredBytes: Long,
        reserveBytes: Long = DeviceStorageMonitor.MIN_SAFE_FREE_BYTES
    ): Boolean {
        if (!hasValidReading) return true
        val needed = requiredBytes.coerceAtLeast(0L) + reserveBytes
        return availableBytes >= needed
    }

    fun recommendedQuality(activeTier: MembershipTier): DownloadQuality {
        val candidates = DownloadQuality.entries.filter { it.isUnlockedFor(activeTier) }
        if (candidates.isEmpty()) return DownloadQuality.LOW_360P
        val target = when {
            availableBytes < 800L * MB -> DownloadQuality.LOW_360P
            availableBytes < 2L * GB -> DownloadQuality.SD_480P
            availableBytes < 5L * GB -> DownloadQuality.HD_720P
            activeTier == MembershipTier.PREMIER && availableBytes >= 10L * GB -> DownloadQuality.FHD_1080P
            else -> DownloadQuality.HD_720P
        }
        return if (target.isUnlockedFor(activeTier)) {
            target
        } else {
            candidates.last()
        }
    }

    companion object {
        private const val MB = 1024L * 1024L
        private const val GB = 1024L * 1024L * 1024L
    }
}

object DeviceStorageMonitor {
    const val MIN_SAFE_FREE_BYTES: Long = 200L * 1024L * 1024L
    private const val CRITICAL_FREE_BYTES: Long = 512L * 1024L * 1024L
    private const val LOW_FREE_BYTES: Long = 2L * 1024L * 1024L * 1024L

    fun read(context: Context): DeviceStorageStatus {
        val appContext = context.applicationContext
        val filesDir = appContext.filesDir
        val downloadsDir = File(filesDir, "downloads")
        return try {
            val statFs = StatFs(filesDir.absolutePath)
            val total = statFs.totalBytes.coerceAtLeast(0L)
            val available = statFs.availableBytes.coerceIn(0L, total)
            val used = (total - available).coerceAtLeast(0L)
            val appBytes = directorySizeBytes(downloadsDir).coerceAtMost(used)
            val usedPct = if (total > 0L) ((used * 100L) / total).toInt().coerceIn(0, 100) else 0
            val health = when {
                available < CRITICAL_FREE_BYTES || usedPct >= 92 -> StorageHealth.CRITICAL
                available < LOW_FREE_BYTES || usedPct >= 80 -> StorageHealth.LOW
                else -> StorageHealth.HEALTHY
            }
            DeviceStorageStatus(
                totalBytes = total,
                availableBytes = available,
                usedBytes = used,
                appDownloadsBytes = appBytes,
                usedPercent = usedPct,
                health = health
            )
        } catch (_: Exception) {
            DeviceStorageStatus(
                totalBytes = 0L,
                availableBytes = 0L,
                usedBytes = 0L,
                appDownloadsBytes = directorySizeBytes(downloadsDir),
                usedPercent = 0,
                health = StorageHealth.HEALTHY
            )
        }
    }

    fun estimateDownloadBytes(durationSeconds: Int, quality: DownloadQuality): Long {
        val minutes = (durationSeconds / 60.0).coerceAtLeast(1.0)
        return (minutes * quality.mbPerMinute * 1024.0 * 1024.0).toLong().coerceAtLeast(1024L * 1024L)
    }

    private fun directorySizeBytes(dir: File): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        return try {
            dir.listFiles()?.sumOf { file ->
                if (file.isFile) file.length().coerceAtLeast(0L) else directorySizeBytes(file)
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}
