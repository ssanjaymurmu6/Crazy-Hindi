package com.example.data.cloud

import android.content.Context
import androidx.annotation.Keep
import com.example.R
import com.example.data.local.CategoryEntity
import com.example.data.local.EpisodeEntity
import com.example.data.local.VideoEntity
import com.example.data.model.CatalogSeed
import com.example.data.model.CategoryItem
import com.example.data.model.ContentType
import com.example.data.model.EpisodeItem
import com.example.data.model.MembershipTier
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentChange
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
data class CloudVideoDoc(
    @DocumentId val id: String = "",
    val title: String = "",
    val synopsis: String = "",
    val genre: String = "Action",
    val releaseYear: Long = 2026L,
    val durationSeconds: Long = 600L,
    val requiredTier: String = MembershipTier.FREE.name,
    val contentType: String = ContentType.MOVIE.name,
    val streamUrl: String = "",
    val accentHex: Long = 0xFFE5A93CL,
    val rating: String = "8.5",
    val director: String = "All Crazy Studio",
    val castList: List<String> = emptyList(),
    val featured: Boolean = false,
    val original: Boolean = false,
    val awardWinner: Boolean = false,
    val qualityTag: String = "1080p HD",
    val tags: List<String> = emptyList(),
    val thumbnailUrl: String = "",
    val published: Boolean = true,
    val updatedByUid: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toEntity(): VideoEntity {
        val safeTier = MembershipTier.fromName(requiredTier).name
        val safeType = ContentType.fromName(contentType).name
        val resolvedArt = CatalogSeed.resolveArtworkRes(id, 0)
        return VideoEntity(
            id = id,
            title = title.trim(),
            synopsis = synopsis.trim(),
            genre = genre.trim().ifEmpty { "Action" },
            releaseYear = releaseYear.toInt().coerceIn(1900, 2050),
            durationSeconds = durationSeconds.toInt().coerceIn(1, 86400),
            requiredTier = safeTier,
            type = safeType,
            streamUrl = streamUrl.trim(),
            posterRes = resolvedArt,
            backdropRes = resolvedArt,
            accentHex = accentHex,
            rating = rating.ifBlank { "8.5" },
            director = director.ifBlank { "All Crazy Studio" },
            castCsv = castList.joinToString("|"),
            isFeatured = featured,
            isOriginal = original,
            isAwardWinner = awardWinner,
            qualityTag = qualityTag.ifBlank { "1080p HD" },
            tagsCsv = tags.joinToString("|"),
            thumbnailUrl = thumbnailUrl.trim()
        )
    }
}

@Keep
@IgnoreExtraProperties
data class CloudEpisodeDoc(
    @DocumentId val id: String = "",
    val seriesId: String = "",
    val episodeNumber: Long = 1L,
    val title: String = "",
    val durationSeconds: Long = 600L,
    val synopsis: String = "",
    val streamUrl: String = "",
    val published: Boolean = true,
    val updatedByUid: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toEntity(): EpisodeEntity = EpisodeEntity(
        id = id,
        seriesId = seriesId.trim(),
        episodeNumber = episodeNumber.toInt().coerceIn(1, 5000),
        title = title.trim(),
        durationSeconds = durationSeconds.toInt().coerceIn(1, 86400),
        synopsis = synopsis.trim(),
        streamUrl = streamUrl.trim()
    )
}

@Keep
@IgnoreExtraProperties
data class CloudCategoryDoc(
    @DocumentId val id: String = "",
    val name: String = "",
    val description: String = "",
    val sortOrder: Long = 0L,
    val visible: Boolean = true,
    val published: Boolean = true,
    val updatedByUid: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toEntity(): CategoryEntity = CategoryEntity(
        id = id,
        name = name.trim(),
        description = description.trim(),
        sortOrder = sortOrder.toInt().coerceIn(0, 1000),
        isVisible = visible
    )
}

data class CatalogSnapshotUpdate<T>(
    val items: List<T>,
    val removedIds: List<String> = emptyList(),
    val addedTitles: List<String> = emptyList(),
    val syncedAtMillis: Long = System.currentTimeMillis()
)

sealed interface CloudSyncStatus {
    data object NeedsGoogleSignIn : CloudSyncStatus
    data object Connecting : CloudSyncStatus
    data class Live(
        val onlineVideos: Int,
        val onlineEpisodes: Int,
        val userEmail: String,
        val onlineCategories: Int = 0,
        val lastSyncedAtMillis: Long = System.currentTimeMillis()
    ) : CloudSyncStatus
    data class Error(val message: String) : CloudSyncStatus
}

data class BatchPublishResult(
    val videosPublished: Int,
    val episodesPublished: Int,
    val categoriesPublished: Int,
    val skippedLocalOnly: Int
)

class CloudCatalogRepository(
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

    val currentUserEmail: String?
        get() = auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }

    private fun requireUserId(): String =
        auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Please connect your Google account first to sync online.")

    private fun sanitizeDocId(raw: String, fallbackPrefix: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        return cleaned.ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}" }
    }

    private fun isHttpStreamUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase()
        return trimmed.startsWith("https://") || trimmed.startsWith("http://")
    }

    private fun safeOptionalThumbnailUrl(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            trimmed.take(2000)
        } else {
            ""
        }
    }

    fun observeVideos(): Flow<CatalogSnapshotUpdate<VideoEntity>> = flow {
        val uid = requireUserId()
        var isInitialSnapshot = true
        emitAll(
            db.collection(COLLECTION_VIDEOS)
                .whereEqualTo("published", true)
                .snapshots()
                .map { snapshot ->
                    val removedIds = snapshot.documentChanges
                        .filter { it.type == DocumentChange.Type.REMOVED }
                        .map { it.document.id }
                    val addedTitles = if (isInitialSnapshot) {
                        emptyList()
                    } else {
                        snapshot.documentChanges
                            .filter { it.type == DocumentChange.Type.ADDED }
                            .mapNotNull { it.document.getString("title")?.trim()?.takeIf(String::isNotEmpty) }
                    }
                    isInitialSnapshot = false
                    val items = snapshot.toObjects(
                        CloudVideoDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).map { it.toEntity() }
                    CatalogSnapshotUpdate(
                        items = items,
                        removedIds = removedIds,
                        addedTitles = addedTitles,
                        syncedAtMillis = System.currentTimeMillis()
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, COLLECTION_VIDEOS)
                    }
                    throw error
                }
        )
    }

    fun observeEpisodes(): Flow<CatalogSnapshotUpdate<EpisodeEntity>> = flow {
        val uid = requireUserId()
        var isInitialSnapshot = true
        emitAll(
            db.collection(COLLECTION_EPISODES)
                .whereEqualTo("published", true)
                .snapshots()
                .map { snapshot ->
                    val removedIds = snapshot.documentChanges
                        .filter { it.type == DocumentChange.Type.REMOVED }
                        .map { it.document.id }
                    val addedTitles = if (isInitialSnapshot) {
                        emptyList()
                    } else {
                        snapshot.documentChanges
                            .filter { it.type == DocumentChange.Type.ADDED }
                            .mapNotNull { it.document.getString("title")?.trim()?.takeIf(String::isNotEmpty) }
                    }
                    isInitialSnapshot = false
                    val items = snapshot.toObjects(
                        CloudEpisodeDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).map { it.toEntity() }
                    CatalogSnapshotUpdate(
                        items = items,
                        removedIds = removedIds,
                        addedTitles = addedTitles,
                        syncedAtMillis = System.currentTimeMillis()
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, COLLECTION_EPISODES)
                    }
                    throw error
                }
        )
    }

    fun observeCategories(): Flow<CatalogSnapshotUpdate<CategoryEntity>> = flow {
        val uid = requireUserId()
        emitAll(
            db.collection(COLLECTION_CATEGORIES)
                .whereEqualTo("published", true)
                .snapshots()
                .map { snapshot ->
                    val removedIds = snapshot.documentChanges
                        .filter { it.type == DocumentChange.Type.REMOVED }
                        .map { it.document.id }
                    val items = snapshot.toObjects(
                        CloudCategoryDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).map { it.toEntity() }
                    CatalogSnapshotUpdate(
                        items = items,
                        removedIds = removedIds,
                        syncedAtMillis = System.currentTimeMillis()
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, COLLECTION_CATEGORIES)
                    }
                    throw error
                }
        )
    }

    suspend fun upsertVideo(video: VideoEntity): Result<Unit> {
        val docId = sanitizeDocId(video.id, "vid")
        val docPath = "$COLLECTION_VIDEOS/$docId"
        return try {
            val uid = requireUserId()
            val cleanUrl = video.streamUrl.trim()
            require(isHttpStreamUrl(cleanUrl) && cleanUrl.length in 10..2000) {
                "Online streaming requires an https:// or http:// video URL (device files cannot stream to other users)."
            }
            val safeTier = MembershipTier.fromName(video.requiredTier).name
            val safeType = ContentType.fromName(video.type).name
            val castList = video.castCsv.split("|").map { it.trim() }.filter { it.isNotEmpty() }.take(20)
            val tagsList = video.tagsCsv.split("|").map { it.trim() }.filter { it.isNotEmpty() }.take(20)

            val docRef = db.collection(COLLECTION_VIDEOS).document(docId)
            val exists = docRef.get().await().exists()
            val mutableFields = mapOf(
                "title" to video.title.trim().ifEmpty { "Untitled" }.take(120),
                "synopsis" to video.synopsis.trim().take(2000),
                "genre" to video.genre.trim().ifEmpty { "Action" }.take(60),
                "releaseYear" to video.releaseYear.coerceIn(1900, 2050).toLong(),
                "durationSeconds" to video.durationSeconds.coerceIn(1, 86400).toLong(),
                "requiredTier" to safeTier,
                "contentType" to safeType,
                "streamUrl" to cleanUrl,
                "accentHex" to video.accentHex,
                "rating" to video.rating.trim().ifEmpty { "8.5" }.take(16),
                "director" to video.director.trim().ifEmpty { "All Crazy Studio" }.take(100),
                "castList" to castList,
                "featured" to video.isFeatured,
                "original" to video.isOriginal,
                "awardWinner" to video.isAwardWinner,
                "qualityTag" to video.qualityTag.trim().ifEmpty { "1080p HD" }.take(32),
                "tags" to tagsList,
                "thumbnailUrl" to safeOptionalThumbnailUrl(video.thumbnailUrl),
                "published" to true,
                "updatedByUid" to uid,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(mutableFields).await()
            } else {
                docRef.set(mutableFields + ("createdAt" to FieldValue.serverTimestamp())).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteVideo(videoId: String): Result<Unit> {
        val docId = sanitizeDocId(videoId, "vid")
        val docPath = "$COLLECTION_VIDEOS/$docId"
        return try {
            requireUserId()
            db.collection(COLLECTION_VIDEOS).document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun upsertEpisode(episode: EpisodeEntity): Result<Unit> {
        val docId = sanitizeDocId(episode.id, "ep")
        val seriesId = sanitizeDocId(episode.seriesId, "vid")
        val docPath = "$COLLECTION_EPISODES/$docId"
        return try {
            val uid = requireUserId()
            val cleanUrl = episode.streamUrl.trim()
            require(isHttpStreamUrl(cleanUrl) && cleanUrl.length in 10..2000) {
                "Online episode streaming requires an https:// or http:// video URL."
            }
            val docRef = db.collection(COLLECTION_EPISODES).document(docId)
            val exists = docRef.get().await().exists()
            val updateFields = mapOf(
                "episodeNumber" to episode.episodeNumber.coerceIn(1, 5000).toLong(),
                "title" to episode.title.trim().ifEmpty { "Episode ${episode.episodeNumber}" }.take(140),
                "durationSeconds" to episode.durationSeconds.coerceIn(1, 86400).toLong(),
                "synopsis" to episode.synopsis.trim().take(1500),
                "streamUrl" to cleanUrl,
                "published" to true,
                "updatedByUid" to uid,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(updateFields).await()
            } else {
                docRef.set(
                    updateFields + mapOf(
                        "seriesId" to seriesId,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteEpisode(episodeId: String): Result<Unit> {
        val docId = sanitizeDocId(episodeId, "ep")
        val docPath = "$COLLECTION_EPISODES/$docId"
        return try {
            requireUserId()
            db.collection(COLLECTION_EPISODES).document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun upsertCategory(category: CategoryItem): Result<Unit> {
        val docId = sanitizeDocId(category.id, "cat")
        val docPath = "$COLLECTION_CATEGORIES/$docId"
        return try {
            val uid = requireUserId()
            val docRef = db.collection(COLLECTION_CATEGORIES).document(docId)
            val exists = docRef.get().await().exists()
            val updateFields = mapOf(
                "name" to category.name.trim().ifEmpty { "Category" }.take(60),
                "description" to category.description.trim().take(400),
                "sortOrder" to category.sortOrder.coerceIn(0, 1000).toLong(),
                "visible" to category.isVisible,
                "published" to true,
                "updatedByUid" to uid,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(updateFields).await()
            } else {
                docRef.set(updateFields + ("createdAt" to FieldValue.serverTimestamp())).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteCategory(categoryId: String): Result<Unit> {
        val docId = sanitizeDocId(categoryId, "cat")
        val docPath = "$COLLECTION_CATEGORIES/$docId"
        return try {
            requireUserId()
            db.collection(COLLECTION_CATEGORIES).document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun publishCatalogBatch(
        videos: List<VideoEntity>,
        episodes: List<EpisodeEntity>,
        categories: List<CategoryItem>
    ): Result<BatchPublishResult> {
        return try {
            requireUserId()
            var videosOk = 0
            var episodesOk = 0
            var categoriesOk = 0
            var skipped = 0
            val syncedVideoIds = mutableSetOf<String>()

            categories.forEach { cat ->
                if (upsertCategory(cat).isSuccess) {
                    categoriesOk += 1
                }
            }
            videos.forEach { video ->
                if (!isHttpStreamUrl(video.streamUrl)) {
                    skipped += 1
                } else {
                    val res = upsertVideo(video)
                    if (res.isSuccess) {
                        videosOk += 1
                        syncedVideoIds += video.id
                    } else {
                        throw res.exceptionOrNull() ?: IllegalStateException("Failed to publish ${video.title}")
                    }
                }
            }
            episodes.forEach { ep ->
                if (!isHttpStreamUrl(ep.streamUrl) || ep.seriesId !in syncedVideoIds) {
                    if (!isHttpStreamUrl(ep.streamUrl)) skipped += 1
                } else {
                    val res = upsertEpisode(ep)
                    if (res.isSuccess) {
                        episodesOk += 1
                    } else {
                        throw res.exceptionOrNull() ?: IllegalStateException("Failed to publish ${ep.title}")
                    }
                }
            }
            Result.success(
                BatchPublishResult(
                    videosPublished = videosOk,
                    episodesPublished = episodesOk,
                    categoriesPublished = categoriesOk,
                    skippedLocalOnly = skipped
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val COLLECTION_VIDEOS = "catalog_videos"
        const val COLLECTION_EPISODES = "catalog_episodes"
        const val COLLECTION_CATEGORIES = "catalog_categories"
    }
}
