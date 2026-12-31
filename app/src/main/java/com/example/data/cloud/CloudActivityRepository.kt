package com.example.data.cloud

import android.content.Context
import androidx.annotation.Keep
import com.example.R
import com.example.data.local.DeviceStorageStatus
import com.example.data.local.StorageHealth
import com.example.data.model.AdminHistoryEntry
import com.example.data.model.BillingCycle
import com.example.data.model.MembershipTier
import com.example.data.model.PaymentRequest
import com.example.data.model.PaymentRequestStatus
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
import java.util.UUID

@Keep
@IgnoreExtraProperties
data class CloudUserProfileDoc(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val displayName: String = "",
    val email: String = "",
    val gmailVerified: Boolean = false,
    val activeTier: String = MembershipTier.FREE.name,
    val billingCycle: String = BillingCycle.MONTHLY.name,
    val membershipStartedAtMillis: Long = 0L,
    val membershipExpiresAtMillis: Long = 0L,
    val lastLoginAtMillis: Long = 0L,
    val storageTotalBytes: Long = 0L,
    val storageAvailableBytes: Long = 0L,
    val storageUsedPercent: Long = 0L,
    val storageAppDownloadsBytes: Long = 0L,
    val storageHealth: String = "",
    val storageUpdatedAtMillis: Long = 0L,
    val signUpAtMillis: Long = 0L,
    val loginCount: Long = 0L,
    val lastAuthMethod: String = "",
    val accountStatus: String = "ACTIVE",
    val photoUrl: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val tier: MembershipTier get() = MembershipTier.fromName(activeTier)
    val cycle: BillingCycle get() = BillingCycle.fromName(billingCycle)
    val isExpired: Boolean
        get() = tier != MembershipTier.FREE && membershipExpiresAtMillis > 0L &&
            membershipExpiresAtMillis <= System.currentTimeMillis()
    val hasDeviceStorage: Boolean
        get() = storageTotalBytes > 0L
    val storageHealthEnum: StorageHealth
        get() = when (storageHealth.uppercase()) {
            StorageHealth.CRITICAL.name -> StorageHealth.CRITICAL
            StorageHealth.LOW.name -> StorageHealth.LOW
            else -> StorageHealth.HEALTHY
        }
    val safeLoginCount: Long
        get() = loginCount.coerceAtLeast(if (lastLoginAtMillis > 0L) 1L else 0L)
    val effectiveSignUpAtMillis: Long
        get() = when {
            signUpAtMillis > 0L -> signUpAtMillis
            createdAt != null -> createdAt.toDate().time
            else -> lastLoginAtMillis
        }
    val isDisabled: Boolean
        get() = accountStatus.equals("DISABLED", ignoreCase = true)
}

@Keep
@IgnoreExtraProperties
data class CloudAuthEventDoc(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val email: String = "",
    val displayName: String = "",
    val eventType: String = "LOGIN",
    val authMethod: String = "GOOGLE",
    val deviceLabel: String = "",
    val eventAtMillis: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null
)

data class CloudProfileSyncResult(
    val isNewCloudAccount: Boolean,
    val displayName: String,
    val activeTier: MembershipTier,
    val billingCycle: BillingCycle,
    val membershipExpiresAtMillis: Long,
    val loginCount: Long,
    val accountStatus: String
)

@Keep
@IgnoreExtraProperties
data class CloudPaymentRequestDoc(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val userName: String = "",
    val userEmail: String = "",
    val requestedTier: String = MembershipTier.PLUS.name,
    val billingCycle: String = BillingCycle.MONTHLY.name,
    val amountDisplay: String = "",
    val currencyCode: String = "INR",
    val upiRefId: String = "",
    val status: String = PaymentRequestStatus.PENDING.name,
    val membershipExpiresAtMillis: Long = 0L,
    val reviewedByEmail: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toDomain(localId: Int = id.hashCode()): PaymentRequest = PaymentRequest(
        id = localId,
        accountId = null,
        userName = userName,
        userEmail = userEmail,
        requestedTier = MembershipTier.fromName(requestedTier),
        billingCycle = BillingCycle.fromName(billingCycle),
        amountDisplay = amountDisplay,
        currencyCode = currencyCode,
        upiRefId = upiRefId,
        status = PaymentRequestStatus.fromName(status),
        createdAt = createdAt?.toDate()?.time ?: System.currentTimeMillis(),
        membershipExpiresAt = membershipExpiresAtMillis,
        cloudId = id,
        ownerUid = ownerUid
    )
}

@Keep
@IgnoreExtraProperties
data class CloudWatchHistoryDoc(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val videoId: String = "",
    val videoTitle: String = "",
    val genre: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val completed: Boolean = false,
    val lastWatchedAtMillis: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudAdminHistoryDoc(
    @DocumentId val id: String = "",
    val actorUid: String = "",
    val actorEmail: String = "",
    val actionType: String = "",
    val title: String = "",
    val details: String = "",
    val targetUserEmail: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
) {
    fun toDomain(): AdminHistoryEntry = AdminHistoryEntry(
        id = id,
        actionType = actionType,
        title = title,
        details = details,
        actorEmail = actorEmail,
        targetUserEmail = targetUserEmail,
        createdAt = createdAt?.toDate()?.time ?: System.currentTimeMillis(),
        syncedToCloud = true
    )
}

class CloudActivityRepository(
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
        get() = auth.currentUser?.email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

    val isCurrentEmailVerified: Boolean
        get() = auth.currentUser?.isEmailVerified == true

    private fun requireUserId(): String =
        currentUserUid ?: throw IllegalStateException("Please sign in with Google first.")

    private fun sanitizeDocId(raw: String, fallbackPrefix: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        return cleaned.ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}" }
    }

    // --- User Profiles (Gmail Verified + Live Membership & Expiry) ---

    fun observeOwnProfile(): Flow<CloudUserProfileDoc?> = flow {
        val uid = requireUserId()
        val path = "$COLLECTION_USERS/$uid"
        emitAll(
            db.collection(COLLECTION_USERS).document(uid)
                .snapshots()
                .map { snapshot ->
                    if (!snapshot.exists()) null else snapshot.toObject(
                        CloudUserProfileDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error -> handleFlowError(error, OperationType.GET, path, uid) }
        )
    }

    fun observeAllMemberProfiles(): Flow<List<CloudUserProfileDoc>> = flow {
        val uid = requireUserId()
        emitAll(
            db.collection(COLLECTION_USERS)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudUserProfileDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.lastLoginAtMillis }
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, COLLECTION_USERS, uid) }
        )
    }

    private fun currentDeviceLabel(): String {
        val manufacturer = android.os.Build.MANUFACTURER.orEmpty().trim()
        val model = android.os.Build.MODEL.orEmpty().trim()
        val combined = when {
            model.isBlank() -> "Android"
            manufacturer.isBlank() -> "Android · $model"
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return combined.take(80)
    }

    suspend fun syncOwnUserProfile(
        displayName: String,
        recordAuthEventIfNeeded: Boolean = false,
        preferLocalDisplayName: Boolean = false
    ): Result<CloudProfileSyncResult> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Not signed in to Google."))
        val email = currentUserEmail ?: return Result.failure(IllegalStateException("No verified Gmail available."))
        val path = "$COLLECTION_USERS/$uid"
        return try {
            val fallbackName = displayName.trim().ifEmpty { email.substringBefore("@") }.take(80)
            val verified = isCurrentEmailVerified
            val nowMs = System.currentTimeMillis()
            val photoUrl = auth.currentUser?.photoUrl?.toString()
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?.take(2000)
                .orEmpty()
            val docRef = db.collection(COLLECTION_USERS).document(uid)
            val snapshot = docRef.get().await()
            if (snapshot.exists()) {
                val existingDoc = snapshot.toObject(
                    CloudUserProfileDoc::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
                val resolvedName = when {
                    preferLocalDisplayName && displayName.isNotBlank() -> fallbackName
                    !existingDoc?.displayName.isNullOrBlank() -> existingDoc!!.displayName.take(80)
                    else -> fallbackName
                }
                val prevSignUp = existingDoc?.signUpAtMillis ?: 0L
                val prevLoginCount = (existingDoc?.loginCount ?: 0L).coerceAtLeast(0L)
                val nextLoginCount = if (recordAuthEventIfNeeded) prevLoginCount + 1L else maxOf(prevLoginCount, 1L)
                val updates = mutableMapOf<String, Any>(
                    "displayName" to resolvedName,
                    "email" to email.take(120),
                    "gmailVerified" to verified,
                    "lastLoginAtMillis" to nowMs,
                    "lastAuthMethod" to "GOOGLE",
                    "loginCount" to nextLoginCount,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (prevSignUp <= 0L) {
                    updates["signUpAtMillis"] = existingDoc?.createdAt?.toDate()?.time ?: nowMs
                }
                if (photoUrl.isNotBlank()) {
                    updates["photoUrl"] = photoUrl
                }
                docRef.update(updates).await()
                if (recordAuthEventIfNeeded) {
                    writeAuthEventInternal(
                        uid = uid,
                        email = email,
                        displayName = resolvedName,
                        eventType = "LOGIN",
                        nowMs = nowMs
                    )
                }
                Result.success(
                    CloudProfileSyncResult(
                        isNewCloudAccount = false,
                        displayName = resolvedName,
                        activeTier = existingDoc?.tier ?: MembershipTier.FREE,
                        billingCycle = existingDoc?.cycle ?: BillingCycle.MONTHLY,
                        membershipExpiresAtMillis = existingDoc?.membershipExpiresAtMillis ?: 0L,
                        loginCount = nextLoginCount,
                        accountStatus = existingDoc?.accountStatus ?: "ACTIVE"
                    )
                )
            } else {
                val createPayload = mutableMapOf<String, Any>(
                    "ownerUid" to uid,
                    "displayName" to fallbackName,
                    "email" to email.take(120),
                    "gmailVerified" to verified,
                    "activeTier" to MembershipTier.FREE.name,
                    "billingCycle" to BillingCycle.MONTHLY.name,
                    "membershipStartedAtMillis" to 0L,
                    "membershipExpiresAtMillis" to 0L,
                    "lastLoginAtMillis" to nowMs,
                    "signUpAtMillis" to nowMs,
                    "loginCount" to 1L,
                    "lastAuthMethod" to "GOOGLE",
                    "accountStatus" to "ACTIVE",
                    "photoUrl" to photoUrl,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
                writeAuthEventInternal(
                    uid = uid,
                    email = email,
                    displayName = fallbackName,
                    eventType = "SIGNUP",
                    nowMs = nowMs
                )
                Result.success(
                    CloudProfileSyncResult(
                        isNewCloudAccount = true,
                        displayName = fallbackName,
                        activeTier = MembershipTier.FREE,
                        billingCycle = BillingCycle.MONTHLY,
                        membershipExpiresAtMillis = 0L,
                        loginCount = 1L,
                        accountStatus = "ACTIVE"
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun updateCloudDisplayName(newName: String): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Not signed in to Google."))
        val email = currentUserEmail ?: return Result.failure(IllegalStateException("No verified Gmail available."))
        val safeName = newName.trim().ifEmpty { email.substringBefore("@") }.take(80)
        val path = "$COLLECTION_USERS/$uid"
        return try {
            val docRef = db.collection(COLLECTION_USERS).document(uid)
            if (docRef.get().await().exists()) {
                docRef.update(
                    mapOf(
                        "displayName" to safeName,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                writeAuthEventInternal(
                    uid = uid,
                    email = email,
                    displayName = safeName,
                    eventType = "PROFILE_UPDATED",
                    nowMs = System.currentTimeMillis()
                )
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun recordAuthEvent(eventType: String, displayName: String): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Not signed in to Google."))
        val email = currentUserEmail ?: return Result.failure(IllegalStateException("No verified Gmail available."))
        val safeType = eventType.uppercase().takeIf {
            it in setOf("SIGNUP", "LOGIN", "SIGNOUT", "PROFILE_UPDATED")
        } ?: "LOGIN"
        val safeName = displayName.trim().ifEmpty { email.substringBefore("@") }.take(80)
        return try {
            writeAuthEventInternal(uid, email, safeName, safeType, System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, "$COLLECTION_USERS/$uid/$SUBCOLLECTION_AUTH_EVENTS")
            Result.failure(e)
        }
    }

    private suspend fun writeAuthEventInternal(
        uid: String,
        email: String,
        displayName: String,
        eventType: String,
        nowMs: Long
    ) {
        val eventId = "auth_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        db.collection(COLLECTION_USERS).document(uid)
            .collection(SUBCOLLECTION_AUTH_EVENTS).document(eventId)
            .set(
                mapOf(
                    "ownerUid" to uid,
                    "email" to email.take(120),
                    "displayName" to displayName.take(80),
                    "eventType" to eventType,
                    "authMethod" to "GOOGLE",
                    "deviceLabel" to currentDeviceLabel(),
                    "eventAtMillis" to nowMs,
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).await()
    }

    fun observeAuthEvents(targetUid: String): Flow<List<CloudAuthEventDoc>> = flow {
        val authUid = requireUserId()
        val safeUid = sanitizeDocId(targetUid, "usr")
        val path = "$COLLECTION_USERS/$safeUid/$SUBCOLLECTION_AUTH_EVENTS"
        emitAll(
            db.collection(COLLECTION_USERS).document(safeUid)
                .collection(SUBCOLLECTION_AUTH_EVENTS)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudAuthEventDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.eventAtMillis }
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, path, authUid) }
        )
    }

    suspend fun syncDeviceStorageStatus(status: DeviceStorageStatus): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Not signed in to Google."))
        if (!status.hasValidReading) return Result.success(Unit)
        val path = "$COLLECTION_USERS/$uid"
        return try {
            val docRef = db.collection(COLLECTION_USERS).document(uid)
            if (!docRef.get().await().exists()) {
                return Result.failure(IllegalStateException("User profile not initialized yet."))
            }
            docRef.update(
                mapOf(
                    "storageTotalBytes" to status.totalBytes.coerceAtLeast(0L),
                    "storageAvailableBytes" to status.availableBytes.coerceIn(0L, status.totalBytes.coerceAtLeast(0L)),
                    "storageUsedPercent" to status.usedPercent.coerceIn(0, 100).toLong(),
                    "storageAppDownloadsBytes" to status.appDownloadsBytes.coerceAtLeast(0L),
                    "storageHealth" to status.health.name,
                    "storageUpdatedAtMillis" to System.currentTimeMillis(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun adminUpdateMemberMembership(
        targetUid: String,
        displayName: String,
        tier: MembershipTier,
        cycle: BillingCycle,
        expiresAtMillis: Long
    ): Result<Unit> {
        val docId = sanitizeDocId(targetUid, "usr")
        val path = "$COLLECTION_USERS/$docId"
        return try {
            requireUserId()
            val nowMs = System.currentTimeMillis()
            val startedMs = if (tier == MembershipTier.FREE) 0L else nowMs
            val expiryMs = if (tier == MembershipTier.FREE) 0L else expiresAtMillis.coerceAtLeast(0L)
            db.collection(COLLECTION_USERS).document(docId).update(
                mapOf(
                    "displayName" to displayName.trim().ifEmpty { "Member" }.take(80),
                    "activeTier" to tier.name,
                    "billingCycle" to cycle.name,
                    "membershipStartedAtMillis" to startedMs,
                    "membershipExpiresAtMillis" to expiryMs,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    // --- Real-Time Watch History ---

    fun observeWatchHistory(targetUid: String): Flow<List<CloudWatchHistoryDoc>> = flow {
        val authUid = requireUserId()
        val safeUid = sanitizeDocId(targetUid, "usr")
        val path = "$COLLECTION_USERS/$safeUid/$SUBCOLLECTION_WATCH_HISTORY"
        emitAll(
            db.collection(COLLECTION_USERS).document(safeUid)
                .collection(SUBCOLLECTION_WATCH_HISTORY)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudWatchHistoryDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.lastWatchedAtMillis }
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, path, authUid) }
        )
    }

    suspend fun syncWatchHistoryEntry(
        videoId: String,
        videoTitle: String,
        genre: String,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean
    ): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google not connected."))
        val docId = sanitizeDocId(videoId, "vid")
        val path = "$COLLECTION_USERS/$uid/$SUBCOLLECTION_WATCH_HISTORY/$docId"
        return try {
            val docRef = db.collection(COLLECTION_USERS).document(uid)
                .collection(SUBCOLLECTION_WATCH_HISTORY).document(docId)
            val exists = docRef.get().await().exists()
            val updateFields = mapOf(
                "videoTitle" to videoTitle.trim().ifEmpty { docId }.take(140),
                "genre" to genre.trim().take(60),
                "positionMs" to positionMs.coerceAtLeast(0L),
                "durationMs" to durationMs.coerceAtLeast(0L),
                "completed" to completed,
                "lastWatchedAtMillis" to System.currentTimeMillis(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (exists) {
                docRef.update(updateFields).await()
            } else {
                docRef.set(
                    updateFields + mapOf(
                        "ownerUid" to uid,
                        "videoId" to docId,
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

    // --- Real-Time Membership Payment Requests ---

    fun observeOwnPaymentRequests(): Flow<List<CloudPaymentRequestDoc>> = flow {
        val uid = requireUserId()
        emitAll(
            db.collection(COLLECTION_PAYMENTS)
                .whereEqualTo("ownerUid", uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudPaymentRequestDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, COLLECTION_PAYMENTS, uid) }
        )
    }

    fun observeAllPaymentRequests(): Flow<List<CloudPaymentRequestDoc>> = flow {
        val uid = requireUserId()
        emitAll(
            db.collection(COLLECTION_PAYMENTS)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudPaymentRequestDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedWith(
                        compareBy<CloudPaymentRequestDoc> {
                            if (PaymentRequestStatus.fromName(it.status) == PaymentRequestStatus.PENDING) 0 else 1
                        }.thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
                    )
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, COLLECTION_PAYMENTS, uid) }
        )
    }

    suspend fun createPaymentRequest(
        userName: String,
        userEmail: String,
        tier: MembershipTier,
        cycle: BillingCycle,
        amountDisplay: String,
        currencyCode: String,
        upiRefId: String,
        ownerUidOverride: String? = null,
        status: PaymentRequestStatus = PaymentRequestStatus.PENDING,
        expiresAtMillis: Long = 0L
    ): Result<String> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google not connected."))
        val safeTier = if (tier == MembershipTier.FREE) MembershipTier.PLUS else tier
        val docId = "pay_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val path = "$COLLECTION_PAYMENTS/$docId"
        return try {
            val isPending = status == PaymentRequestStatus.PENDING
            val reviewer = if (isPending) "" else currentUserEmail.orEmpty()
            val payload = mapOf(
                "ownerUid" to (ownerUidOverride?.takeIf { it.isNotBlank() } ?: uid),
                "userName" to userName.trim().ifEmpty { "Member" }.take(80),
                "userEmail" to userEmail.trim().lowercase().ifEmpty { "member@allcrazyhindi.local" }.take(120),
                "requestedTier" to safeTier.name,
                "billingCycle" to cycle.name,
                "amountDisplay" to amountDisplay.trim().ifEmpty { "₹149" }.take(40),
                "currencyCode" to currencyCode.trim().ifEmpty { "INR" }.take(8),
                "upiRefId" to upiRefId.trim().ifEmpty { "UPI-${System.currentTimeMillis().toString().takeLast(6)}" }.take(120),
                "status" to status.name,
                "membershipExpiresAtMillis" to if (isPending) 0L else expiresAtMillis.coerceAtLeast(0L),
                "reviewedByEmail" to reviewer.take(120),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.collection(COLLECTION_PAYMENTS).document(docId).set(payload).await()
            Result.success(docId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun adminReviewPayment(
        cloudPaymentId: String,
        status: PaymentRequestStatus,
        expiresAtMillis: Long
    ): Result<Unit> {
        val docId = sanitizeDocId(cloudPaymentId, "pay")
        val path = "$COLLECTION_PAYMENTS/$docId"
        return try {
            requireUserId()
            val reviewer = currentUserEmail.orEmpty().take(120)
            db.collection(COLLECTION_PAYMENTS).document(docId).update(
                mapOf(
                    "status" to status.name,
                    "membershipExpiresAtMillis" to if (status == PaymentRequestStatus.APPROVED) expiresAtMillis.coerceAtLeast(0L) else 0L,
                    "reviewedByEmail" to reviewer,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun adminDeletePayment(cloudPaymentId: String): Result<Unit> {
        val docId = sanitizeDocId(cloudPaymentId, "pay")
        val path = "$COLLECTION_PAYMENTS/$docId"
        return try {
            requireUserId()
            db.collection(COLLECTION_PAYMENTS).document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // --- Real-Time Admin-Only Audit History ---

    fun observeAdminHistory(): Flow<List<AdminHistoryEntry>> = flow {
        val uid = requireUserId()
        emitAll(
            db.collection(COLLECTION_ADMIN_HISTORY)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudAdminHistoryDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).map { it.toDomain() }
                        .sortedByDescending { it.createdAt }
                }
                .catch { error -> handleFlowError(error, OperationType.LIST, COLLECTION_ADMIN_HISTORY, uid) }
        )
    }

    suspend fun logAdminEvent(
        actionType: String,
        title: String,
        details: String,
        targetUserEmail: String = ""
    ): Result<Unit> {
        val uid = currentUserUid ?: return Result.failure(IllegalStateException("Google not connected."))
        val email = currentUserEmail ?: return Result.failure(IllegalStateException("No verified email."))
        val docId = "evt_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val path = "$COLLECTION_ADMIN_HISTORY/$docId"
        return try {
            db.collection(COLLECTION_ADMIN_HISTORY).document(docId).set(
                mapOf(
                    "actorUid" to uid,
                    "actorEmail" to email.take(120),
                    "actionType" to actionType.trim().take(40),
                    "title" to title.trim().ifEmpty { actionType }.take(140),
                    "details" to details.trim().take(400),
                    "targetUserEmail" to targetUserEmail.trim().take(120),
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    private suspend fun handleFlowError(
        error: Throwable,
        operationType: OperationType,
        path: String,
        uid: String
    ): Nothing {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
        throw error
    }

    companion object {
        const val COLLECTION_USERS = "users"
        const val COLLECTION_PAYMENTS = "payment_requests"
        const val COLLECTION_ADMIN_HISTORY = "admin_history"
        const val SUBCOLLECTION_WATCH_HISTORY = "watch_history"
        const val SUBCOLLECTION_AUTH_EVENTS = "auth_events"
    }
}
