package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.R
import com.example.data.model.AppSettings
import com.example.data.model.AuditLog
import com.example.data.model.ExportPreferences
import com.example.data.model.KasGroup
import com.example.data.model.KasGroupMember
import com.example.data.model.KasMemberRole
import com.example.data.model.PublicKasHelper
import com.example.data.model.PublicKasReport
import com.example.data.model.PublicKasTransaction
import com.example.data.model.PublicKasUiState
import com.example.data.model.Transaction
import com.example.data.util.OperationType
import com.example.data.util.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.UUID

data class AutoBackupStatus(
    val isEnabled: Boolean = true,
    val isBackingUp: Boolean = false,
    val isRestoring: Boolean = false,
    val lastBackedUpAt: Long = 0L,
    val lastError: String? = null
)

private data class GroupSnapshotBatch(
    val groups: List<KasGroup>,
    val isFromCache: Boolean
)

class KasRepository(
    private val db: FirebaseFirestore,
    private val context: Context? = null
) {

    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            FirebaseApp.getInstance(),
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        context.applicationContext
    )

    private val localStore = KasLocalStore(context)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val groupBootstrapMutex = Mutex()

    private val _settingsFlow = MutableStateFlow(localStore.loadSettingsLocal())
    private val _transactionsFlow = MutableStateFlow<List<Transaction>>(emptyList())
    private val _auditLogsFlow = MutableStateFlow<List<AuditLog>>(emptyList())
    private val _exportPrefsFlow = MutableStateFlow(localStore.loadExportPreferencesLocal())
    private val _activeGroupFlow = MutableStateFlow<KasGroup?>(null)
    private val _availableGroupsFlow = MutableStateFlow<List<KasGroup>>(emptyList())
    private val _autoBackupStatusFlow = MutableStateFlow(
        AutoBackupStatus(
            isEnabled = localStore.isAutoBackupEnabled(),
            lastBackedUpAt = localStore.getLastAutoBackupTimestamp()
        )
    )

    private var groupsSyncJob: Job? = null
    private var subcollectionSyncJob: Job? = null
    private var syncedUid: String? = null
    private var subscribedGroupId: String? = null

    private val auth: FirebaseAuth?
        get() = try {
            if (context != null && FirebaseApp.getApps(context).isNotEmpty()) {
                Firebase.auth
            } else if (FirebaseApp.getApps(db.app.applicationContext).isNotEmpty()) {
                Firebase.auth
            } else null
        } catch (_: Exception) {
            null
        }

    companion object {
        @Volatile
        private var instance: KasRepository? = null

        private val EMAIL_REGEX = Regex("^[a-zA-Z0-9._%+\\-]+@[a-zA-Z0-9.\\-]+\\.[a-zA-Z]{2,}$")

        fun getInstance(context: Context): KasRepository {
            return instance ?: synchronized(this) {
                instance ?: KasRepository(context.applicationContext).also { instance = it }
            }
        }
    }

    fun getSignedInTreasurerEmail(): String? {
        return auth?.currentUser?.email ?: auth?.currentUser?.displayName
    }

    fun getSignedInUserEmail(): String? {
        return auth?.currentUser?.email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
    }

    fun getSignedInUserDisplayName(): String {
        val user = auth?.currentUser
        val email = user?.email.orEmpty()
        return user?.displayName?.takeIf { it.isNotBlank() }
            ?: email.substringBefore("@").takeIf { it.isNotBlank() }
            ?: "Pengurus Kas"
    }

    fun isTreasurerSignedIn(): Boolean {
        return auth?.currentUser != null
    }

    fun currentUserRole(): KasMemberRole {
        val user = auth?.currentUser ?: return KasMemberRole.ADMIN
        val group = _activeGroupFlow.value ?: return KasMemberRole.ADMIN
        return group.roleForUser(user.uid, user.email)
    }

    fun loadSettingsLocal(): AppSettings = localStore.loadSettingsLocal()

    fun loadExportPreferencesLocal(): ExportPreferences = localStore.loadExportPreferencesLocal()

    fun clearActiveSession() {
        groupsSyncJob?.cancel()
        groupsSyncJob = null
        subcollectionSyncJob?.cancel()
        subcollectionSyncJob = null
        syncedUid = null
        subscribedGroupId = null
        _availableGroupsFlow.value = emptyList()
        _activeGroupFlow.value = null
        _transactionsFlow.value = emptyList()
        _auditLogsFlow.value = emptyList()
        _autoBackupStatusFlow.value = AutoBackupStatus(
            isEnabled = localStore.isAutoBackupEnabled(),
            lastBackedUpAt = 0L
        )
    }

    fun ensureSessionSynced() {
        val currentUser = auth?.currentUser ?: return
        startGroupSyncIfNeeded(currentUser)
    }

    fun observeActiveGroup(): Flow<KasGroup?> = _activeGroupFlow.asStateFlow()

    fun observeAvailableGroups(): Flow<List<KasGroup>> = _availableGroupsFlow.asStateFlow()

    fun observeExportPreferences(): Flow<ExportPreferences> = _exportPrefsFlow.asStateFlow()

    fun observeAutoBackupStatus(): Flow<AutoBackupStatus> = _autoBackupStatusFlow.asStateFlow()

    fun saveExportPreferences(newPrefs: ExportPreferences): Result<Unit> {
        if (newPrefs.activeCount == 0) {
            return Result.failure(IllegalArgumentException("Minimal 1 opsi ekspor harus tetap aktif"))
        }
        val saved = localStore.saveExportPreferencesLocal(newPrefs)
        _exportPrefsFlow.value = saved

        val group = _activeGroupFlow.value
        val uid = auth?.currentUser?.uid
        if (group != null && uid != null && group.roleForUser(uid, auth?.currentUser?.email) == KasMemberRole.ADMIN) {
            val prefsMap = exportPrefsToMap(saved)
            val updatedGroup = group.copy(exportPreferences = prefsMap)
            updateCachedGroup(updatedGroup)
            repoScope.launch {
                try {
                    val now = System.currentTimeMillis()
                    db.collection("kas_groups").document(group.id).update(
                        mapOf(
                            "exportPreferences" to prefsMap,
                            "lastAutoBackupAt" to now,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                    recordAutoBackupConfirmed(now, group.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("KasRepository", "Sync export preferences skipped: ${e.message}")
                }
            }
        }
        return Result.success(Unit)
    }

    // --- COLLABORATIVE GROUP SYNC ---

    private fun startGroupSyncIfNeeded(user: FirebaseUser) {
        val uid = user.uid
        if (syncedUid == uid && groupsSyncJob?.isActive == true) return

        groupsSyncJob?.cancel()
        subcollectionSyncJob?.cancel()
        syncedUid = uid
        subscribedGroupId = null

        val email = user.email?.trim()?.lowercase().orEmpty()
        val canQueryByEmail = user.isEmailVerified && email.isNotBlank()

        groupsSyncJob = repoScope.launch {
            try {
                val uidGroupsFlow = db.collection("kas_groups")
                    .whereArrayContains("memberUids", uid)
                    .snapshots(MetadataChanges.INCLUDE)
                    .map { snap -> GroupSnapshotBatch(parseGroupsSnapshot(snap.documents), snap.metadata.isFromCache) }

                val mergedFlow: Flow<GroupSnapshotBatch> = if (canQueryByEmail) {
                    val emailGroupsFlow = db.collection("kas_groups")
                        .whereArrayContains("memberEmails", email)
                        .snapshots(MetadataChanges.INCLUDE)
                        .map { snap -> GroupSnapshotBatch(parseGroupsSnapshot(snap.documents), snap.metadata.isFromCache) }
                        .catch { emit(GroupSnapshotBatch(emptyList(), isFromCache = false)) }

                    combine(uidGroupsFlow, emailGroupsFlow) { byUid, byEmail ->
                        val merged = LinkedHashMap<String, KasGroup>()
                        byUid.groups.forEach { merged[it.id] = it }
                        byEmail.groups.forEach { if (!merged.containsKey(it.id)) merged[it.id] = it }
                        GroupSnapshotBatch(
                            groups = merged.values.toList().sortedBy { it.groupName.lowercase() },
                            isFromCache = byUid.isFromCache || byEmail.isFromCache
                        )
                    }
                } else {
                    uidGroupsFlow
                }

                mergedFlow.collect { batch ->
                    val groups = batch.groups
                    if (groups.isEmpty()) {
                        // Never bootstrap a new solo group from an unconfirmed local cache snapshot
                        if (!batch.isFromCache) {
                            ensureActiveGroup()
                        }
                    } else {
                        val resolved = if (canQueryByEmail) {
                            groups.map { candidate ->
                                if (uid !in candidate.memberUids && candidate.memberEmails.any { m -> m.equals(email, true) }) {
                                    claimGroupInvitation(candidate, user)
                                } else {
                                    candidate
                                }
                            }
                        } else {
                            groups
                        }
                        applyDiscoveredGroups(resolved, uid)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, "kas_groups")
            }
        }
    }

    private fun parseGroupsSnapshot(docs: List<DocumentSnapshot>): List<KasGroup> {
        return docs.mapNotNull { doc ->
            try {
                doc.toObject(KasGroup::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    ?.copy(id = doc.id)
            } catch (e: Exception) {
                Log.e("KasRepository", "Failed to parse KasGroup ${doc.id}", e)
                null
            }
        }
    }

    private fun applyDiscoveredGroups(groups: List<KasGroup>, uid: String) {
        _availableGroupsFlow.value = groups
        val currentActiveId = _activeGroupFlow.value?.id
        val savedPreferredId = localStore.getSelectedGroupId(uid)
        val chosen = groups.firstOrNull { it.id == currentActiveId }
            ?: groups.firstOrNull { it.id == savedPreferredId }
            ?: groups.firstOrNull { it.ownerUid == uid && it.members.size > 1 }
            ?: groups.firstOrNull { it.ownerUid != uid }
            ?: groups.firstOrNull { it.ownerUid == uid }
            ?: groups.first()

        localStore.setSelectedGroupId(uid, chosen.id)
        _activeGroupFlow.value = chosen

        val groupSettings = chosen.toAppSettings()
        val preservedLocal = _settingsFlow.value
        val role = chosen.roleForUser(uid, auth?.currentUser?.email)
        val effectiveSettings = if (role == KasMemberRole.EDITOR) {
            groupSettings.copy(
                themeMode = preservedLocal.themeMode.ifBlank { groupSettings.themeMode },
                language = preservedLocal.language.ifBlank { groupSettings.language }
            )
        } else {
            groupSettings
        }
        _settingsFlow.value = localStore.saveSettingsLocal(effectiveSettings)

        chosen.toExportPreferences()?.let { remoteExportPrefs ->
            _exportPrefsFlow.value = localStore.saveExportPreferencesLocal(remoteExportPrefs)
        }

        val effectiveBackupTime = maxOf(
            chosen.lastAutoBackupAt,
            _autoBackupStatusFlow.value.lastBackedUpAt
        )
        localStore.setAutoBackupEnabled(chosen.autoBackupEnabled)
        if (effectiveBackupTime > 0L) {
            localStore.setLastAutoBackupTimestamp(effectiveBackupTime)
        }
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
            isEnabled = chosen.autoBackupEnabled,
            lastBackedUpAt = effectiveBackupTime,
            lastError = null
        )

        attachSubcollectionListenersIfNeeded(chosen, uid)
    }

    private fun attachSubcollectionListenersIfNeeded(group: KasGroup, uid: String) {
        if (subscribedGroupId == group.id && subcollectionSyncJob?.isActive == true) return

        subcollectionSyncJob?.cancel()
        subscribedGroupId = group.id

        val cachedTx = localStore.loadTransactionsForGroup(group.id)
        if (cachedTx.isNotEmpty() || _transactionsFlow.value.isEmpty()) {
            _transactionsFlow.value = cachedTx
        }
        val cachedAudit = localStore.loadAuditLogsForGroup(group.id)
        if (cachedAudit.isNotEmpty() || _auditLogsFlow.value.isEmpty()) {
            _auditLogsFlow.value = cachedAudit
        }

        val user = auth?.currentUser
        val email = user?.email?.trim()?.lowercase().orEmpty()
        val useEmailQuery = uid !in group.memberUids && user?.isEmailVerified == true && email.isNotBlank()
        val filterField = if (useEmailQuery) "memberEmails" else "memberUids"
        val filterValue = if (useEmailQuery) email else uid

        subcollectionSyncJob = repoScope.launch {
            launch {
                try {
                    db.collection("kas_groups").document(group.id).collection("transactions")
                        .whereArrayContains(filterField, filterValue)
                        .snapshots()
                        .collect { snapshot ->
                            val remoteList = snapshot.documents.mapNotNull { doc ->
                                try {
                                    doc.toObject(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                                        ?.copy(id = doc.id, groupId = group.id)
                                } catch (_: Exception) {
                                    null
                                }
                            }.sortedWith(
                                compareByDescending<Transaction> { it.date }
                                    .thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
                            )
                            localStore.saveTransactionsForGroup(group.id, remoteList)
                            _transactionsFlow.value = remoteList
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    handleFirestoreError(e, OperationType.LIST, "kas_groups/${group.id}/transactions")
                }
            }

            launch {
                try {
                    db.collection("kas_groups").document(group.id).collection("audit_logs")
                        .whereArrayContains(filterField, filterValue)
                        .snapshots()
                        .collect { snapshot ->
                            val remoteLogs = snapshot.documents.mapNotNull { doc ->
                                try {
                                    doc.toObject(AuditLog::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                                        ?.copy(id = doc.id, groupId = group.id)
                                } catch (_: Exception) {
                                    null
                                }
                            }.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                            localStore.saveAuditLogsForGroup(group.id, remoteLogs)
                            _auditLogsFlow.value = remoteLogs
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    handleFirestoreError(e, OperationType.LIST, "kas_groups/${group.id}/audit_logs")
                }
            }
        }
    }

    private suspend fun claimGroupInvitation(group: KasGroup, user: FirebaseUser): KasGroup {
        val uid = user.uid
        val email = user.email?.trim()?.lowercase().orEmpty()
        if (email.isBlank() || !user.isEmailVerified) return group
        if (uid in group.memberUids) return group
        if (!group.memberEmails.any { it.equals(email, ignoreCase = true) }) return group

        return try {
            val newMemberUids = (group.memberUids + uid).distinct().take(KasGroup.MAX_MEMBERS)
            val isAdminInvite = group.adminEmails.any { it.equals(email, ignoreCase = true) }
            val newAdminUids = if (isAdminInvite) {
                (group.adminUids + uid).distinct().take(KasGroup.MAX_MEMBERS)
            } else {
                group.adminUids
            }
            val displayName = getSignedInUserDisplayName()
            val updatedMembers = group.members.map { m ->
                if (m.email.equals(email, ignoreCase = true)) {
                    m.copy(
                        uid = uid,
                        displayName = m.displayName.ifBlank { displayName },
                        status = "ACTIVE"
                    )
                } else {
                    m
                }
            }
            val updates = mapOf(
                "memberUids" to newMemberUids,
                "adminUids" to newAdminUids,
                "members" to updatedMembers.map { memberToMap(it) },
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.collection("kas_groups").document(group.id).update(updates).await()

            // Claim UID on subcollections so future queries can use memberUids cleanly
            claimUidOnSubcollections(group.id, email, newMemberUids)
            group.copy(
                memberUids = newMemberUids,
                adminUids = newAdminUids,
                members = updatedMembers
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("KasRepository", "Claim group invitation skipped: ${e.message}")
            group
        }
    }

    private suspend fun claimUidOnSubcollections(groupId: String, email: String, updatedMemberUids: List<String>) {
        try {
            val txDocs = db.collection("kas_groups").document(groupId).collection("transactions")
                .whereArrayContains("memberEmails", email).get().await().documents
            for (chunk in txDocs.chunked(400)) {
                val batch = db.batch()
                for (doc in chunk) {
                    val existingUids = (doc.get("memberUids") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                    val mergedUids = (existingUids + updatedMemberUids).distinct().take(KasGroup.MAX_MEMBERS)
                    batch.update(
                        doc.reference,
                        mapOf(
                            "memberUids" to mergedUids,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
                batch.commit().await()
            }

            val logDocs = db.collection("kas_groups").document(groupId).collection("audit_logs")
                .whereArrayContains("memberEmails", email).get().await().documents
            for (chunk in logDocs.chunked(400)) {
                val batch = db.batch()
                for (doc in chunk) {
                    val existingUids = (doc.get("memberUids") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                    val mergedUids = (existingUids + updatedMemberUids).distinct().take(KasGroup.MAX_MEMBERS)
                    batch.update(doc.reference, mapOf("memberUids" to mergedUids))
                }
                batch.commit().await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("KasRepository", "Claim UID subcollections skipped: ${e.message}")
        }
    }

    private suspend fun fetchDiscoveredGroupsForUser(
        uid: String,
        rawEmail: String,
        isEmailVerified: Boolean,
        source: Source
    ): LinkedHashMap<String, KasGroup> {
        val merged = LinkedHashMap<String, KasGroup>()
        val uidSnap = db.collection("kas_groups")
            .whereArrayContains("memberUids", uid)
            .get(source)
            .await()
        parseGroupsSnapshot(uidSnap.documents).forEach { merged[it.id] = it }

        if (isEmailVerified && rawEmail.isNotBlank()) {
            try {
                val emailSnap = db.collection("kas_groups")
                    .whereArrayContains("memberEmails", rawEmail)
                    .get(source)
                    .await()
                parseGroupsSnapshot(emailSnap.documents).forEach {
                    if (!merged.containsKey(it.id)) merged[it.id] = it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("KasRepository", "Email group lookup skipped: ${e.message}")
            }
        }

        val personalGroupId = "grp_${uid.take(24)}"
        if (!merged.containsKey(personalGroupId)) {
            try {
                val directDoc = db.collection("kas_groups").document(personalGroupId).get(source).await()
                if (directDoc.exists()) {
                    parseGroupsSnapshot(listOf(directDoc)).firstOrNull()?.let { parsed ->
                        merged[parsed.id] = parsed
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Document does not exist or caller is not a member
            }
        }

        return merged
    }

    private suspend fun ensureActiveGroup(): Result<KasGroup> = groupBootstrapMutex.withLock {
        val currentUser = auth?.currentUser ?: return@withLock Result.failure(
            FirebaseFirestoreException(
                "Silakan login dengan akun Google terlebih dahulu.",
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            )
        )
        val existingActive = _activeGroupFlow.value
        if (existingActive != null && existingActive.id.isNotBlank()) {
            return@withLock Result.success(existingActive)
        }

        val uid = currentUser.uid
        val rawEmail = currentUser.email?.trim()?.lowercase().orEmpty()
        val email = rawEmail.ifBlank { "user_${uid.take(8)}@kastransparan.app" }

        return@withLock try {
            var serverConfirmedEmpty = false
            val merged = try {
                val fromServer = fetchDiscoveredGroupsForUser(uid, rawEmail, currentUser.isEmailVerified, Source.SERVER)
                serverConfirmedEmpty = fromServer.isEmpty()
                fromServer
            } catch (e: CancellationException) {
                throw e
            } catch (serverErr: Exception) {
                Log.w("KasRepository", "Server group lookup unavailable, checking local cache: ${serverErr.message}")
                fetchDiscoveredGroupsForUser(uid, rawEmail, currentUser.isEmailVerified, Source.CACHE)
            }

            if (merged.isNotEmpty()) {
                val groups = merged.values.map { candidate ->
                    if (currentUser.isEmailVerified && uid !in candidate.memberUids && candidate.memberEmails.any { m -> m.equals(rawEmail, true) }) {
                        claimGroupInvitation(candidate, currentUser)
                    } else {
                        candidate
                    }
                }
                applyDiscoveredGroups(groups, uid)
                return@withLock Result.success(_activeGroupFlow.value ?: groups.first())
            }

            if (!serverConfirmedEmpty) {
                return@withLock Result.failure(
                    FirebaseFirestoreException(
                        "Perangkat sedang offline. Hubungkan ke internet untuk memuat data buku kas Anda.",
                        FirebaseFirestoreException.Code.UNAVAILABLE
                    )
                )
            }

            // Bootstrap default personal collaborative group ONLY after server confirmed no groups exist
            val groupId = "grp_${uid.take(24)}"
            val localSettings = localStore.loadSettingsLocal()
            val legacyTx = localStore.loadLegacyTransactionsIfUnmigrated()
            val legacyLogs = localStore.loadLegacyAuditLogsIfUnmigrated()
            val canAdoptLocalSettings = legacyTx.isNotEmpty() || legacyLogs.isNotEmpty() || context != null

            val publicKasId = if (canAdoptLocalSettings && PublicKasHelper.isValidPublicKasId(localSettings.publicKasId)) {
                localSettings.publicKasId
            } else {
                PublicKasHelper.generatePublicKasId()
            }
            val writeSecret = if (canAdoptLocalSettings && PublicKasHelper.isValidWriteSecret(localSettings.writeSecret)) {
                localSettings.writeSecret
            } else {
                PublicKasHelper.generateWriteSecret()
            }
            val displayName = getSignedInUserDisplayName()

            val ownerMember = KasGroupMember(
                email = email,
                uid = uid,
                displayName = displayName,
                role = KasMemberRole.ADMIN.rawValue,
                status = "ACTIVE",
                addedAtMillis = System.currentTimeMillis()
            )
            val nowMillis = System.currentTimeMillis()
            val newGroup = KasGroup(
                id = groupId,
                ownerUid = uid,
                ownerEmail = email,
                groupName = if (canAdoptLocalSettings) localSettings.groupName.ifBlank { "Kas Transparan" } else "Kas Transparan",
                adminName = if (canAdoptLocalSettings) localSettings.adminName.ifBlank { displayName } else displayName,
                description = if (canAdoptLocalSettings) localSettings.description else "",
                initialBalance = if (canAdoptLocalSettings) localSettings.initialBalance else 0L,
                currencyCode = if (canAdoptLocalSettings) localSettings.currencyCode.ifBlank { "IDR" } else "IDR",
                language = if (canAdoptLocalSettings) localSettings.language.ifBlank { "id" } else "id",
                themeMode = if (canAdoptLocalSettings) localSettings.themeMode else "LIGHT",
                logoUrl = if (canAdoptLocalSettings) localSettings.logoUrl else "",
                publicKasId = publicKasId,
                writeSecret = writeSecret,
                publicAutoSync = true,
                publicLastSyncedAt = if (canAdoptLocalSettings) localSettings.publicLastSyncedAt else 0L,
                publicBaseUrl = AppSettings.PUBLIC_WEB_BASE_URL,
                memberUids = listOf(uid),
                memberEmails = listOf(email),
                adminUids = listOf(uid),
                adminEmails = listOf(email),
                members = listOf(ownerMember),
                autoBackupEnabled = localStore.isAutoBackupEnabled(),
                lastAutoBackupAt = nowMillis,
                exportPreferences = exportPrefsToMap(_exportPrefsFlow.value)
            )

            db.collection("kas_groups").document(groupId).set(buildGroupCreatePayload(newGroup)).await()

            if (legacyTx.isNotEmpty() || legacyLogs.isNotEmpty()) {
                migrateLegacyLocalDataToGroup(newGroup, uid, email, displayName, legacyTx, legacyLogs)
                localStore.markLegacyMigrated(uid)
            }

            _availableGroupsFlow.value = listOf(newGroup)
            _activeGroupFlow.value = newGroup
            localStore.setSelectedGroupId(uid, groupId)
            _settingsFlow.value = localStore.saveSettingsLocal(newGroup.toAppSettings())
            recordAutoBackupConfirmed(nowMillis, groupId)
            attachSubcollectionListenersIfNeeded(newGroup, uid)

            Result.success(newGroup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "kas_groups")
            Result.failure(e)
        }
    }

    private suspend fun migrateLegacyLocalDataToGroup(
        group: KasGroup,
        uid: String,
        email: String,
        displayName: String,
        legacyTx: List<Transaction>,
        legacyLogs: List<AuditLog>
    ) {
        val groupRef = db.collection("kas_groups").document(group.id)
        for (chunk in legacyTx.chunked(400)) {
            val batch = db.batch()
            for (tx in chunk) {
                val txId = tx.id.ifBlank { UUID.randomUUID().toString() }
                val payload = mutableMapOf<String, Any>(
                    "userId" to uid,
                    "groupId" to group.id,
                    "createdByEmail" to email,
                    "createdByName" to displayName,
                    "memberUids" to listOf(uid),
                    "memberEmails" to listOf(email),
                    "type" to tx.type,
                    "title" to tx.title.ifBlank { "Transaksi" }.take(200),
                    "amount" to tx.amount.coerceAtLeast(0L),
                    "category" to tx.category.ifBlank { "Umum" }.take(100),
                    "date" to tx.date.ifBlank { "2026-01-01" }.take(10),
                    "status" to tx.status,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (tx.description.isNotBlank()) payload["description"] = tx.description.take(1000)
                if (tx.paymentMethod.isNotBlank()) payload["paymentMethod"] = tx.paymentMethod.take(100)
                if (tx.receiptUrl.isNotBlank()) payload["receiptUrl"] = tx.receiptUrl.take(2000)
                if (tx.voidReason.isNotBlank()) payload["voidReason"] = tx.voidReason.take(500)
                batch.set(groupRef.collection("transactions").document(txId), payload)
            }
            batch.commit().await()
        }

        for (chunk in legacyLogs.chunked(400)) {
            val batch = db.batch()
            for (log in chunk) {
                val logId = log.id.ifBlank { UUID.randomUUID().toString() }
                val payload = mapOf(
                    "userId" to uid,
                    "groupId" to group.id,
                    "actorEmail" to email,
                    "actorName" to displayName,
                    "memberUids" to listOf(uid),
                    "memberEmails" to listOf(email),
                    "transactionId" to log.transactionId.take(128),
                    "action" to log.action,
                    "details" to log.details.take(2000),
                    "reason" to log.reason.take(500),
                    "createdAt" to FieldValue.serverTimestamp()
                )
                batch.set(groupRef.collection("audit_logs").document(logId), payload)
            }
            batch.commit().await()
        }
    }

    // --- PUBLIC STREAM OBSERVERS ---

    fun observeTransactions(userId: String): Flow<List<Transaction>> {
        val currentUser = auth?.currentUser
        if (currentUser == null) {
            if (context == null) {
                return db.collection("kas_groups")
                    .whereArrayContains("memberUids", userId)
                    .snapshots()
                    .map { emptyList() }
            }
            return _transactionsFlow.asStateFlow()
        }
        startGroupSyncIfNeeded(currentUser)
        return _transactionsFlow.asStateFlow()
    }

    fun observeSettings(userId: String): Flow<AppSettings?> {
        val currentUser = auth?.currentUser
        if (currentUser == null) {
            if (context == null) {
                return db.collection("kas_groups")
                    .whereArrayContains("memberUids", userId)
                    .snapshots()
                    .map { null }
            }
            return _settingsFlow.asStateFlow()
        }
        startGroupSyncIfNeeded(currentUser)
        return _settingsFlow.asStateFlow()
    }

    fun observeAuditLogs(userId: String): Flow<List<AuditLog>> {
        val currentUser = auth?.currentUser
        if (currentUser == null) {
            if (context == null) {
                return db.collection("kas_groups")
                    .whereArrayContains("memberUids", userId)
                    .snapshots()
                    .map { emptyList() }
            }
            return _auditLogsFlow.asStateFlow()
        }
        startGroupSyncIfNeeded(currentUser)
        return _auditLogsFlow.asStateFlow()
    }

    // --- TEAM & MULTI-ACCOUNT MANAGEMENT (UP TO 5 ACCOUNTS) ---

    suspend fun switchActiveGroup(groupId: String) {
        val uid = auth?.currentUser?.uid ?: return
        val target = _availableGroupsFlow.value.firstOrNull { it.id == groupId } ?: return
        localStore.setSelectedGroupId(uid, target.id)
        _activeGroupFlow.value = target
        _settingsFlow.value = localStore.saveSettingsLocal(target.toAppSettings())
        target.toExportPreferences()?.let { remoteExportPrefs ->
            _exportPrefsFlow.value = localStore.saveExportPreferencesLocal(remoteExportPrefs)
        }
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
            isEnabled = target.autoBackupEnabled,
            lastBackedUpAt = target.lastAutoBackupAt,
            lastError = null
        )
        subscribedGroupId = null
        attachSubcollectionListenersIfNeeded(target, uid)
    }

    suspend fun createNewSharedGroup(groupName: String): Result<String> {
        val currentUser = auth?.currentUser ?: return Result.failure(Exception("Silakan login dengan Google terlebih dahulu."))
        val cleanName = groupName.trim().take(200)
        if (cleanName.isBlank()) return Result.failure(IllegalArgumentException("Nama buku kas tidak boleh kosong."))

        val uid = currentUser.uid
        val email = currentUser.email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: "user_${uid.take(8)}@kastransparan.app"
        val displayName = getSignedInUserDisplayName()
        val groupId = "grp_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val nowMillis = System.currentTimeMillis()

        val newGroup = KasGroup(
            id = groupId,
            ownerUid = uid,
            ownerEmail = email,
            groupName = cleanName,
            adminName = displayName,
            currencyCode = _settingsFlow.value.currencyCode.ifBlank { "IDR" },
            language = _settingsFlow.value.language.ifBlank { "id" },
            themeMode = _settingsFlow.value.themeMode.ifBlank { "LIGHT" },
            publicKasId = PublicKasHelper.generatePublicKasId(),
            writeSecret = PublicKasHelper.generateWriteSecret(),
            publicAutoSync = true,
            memberUids = listOf(uid),
            memberEmails = listOf(email),
            adminUids = listOf(uid),
            adminEmails = listOf(email),
            members = listOf(
                KasGroupMember(
                    email = email,
                    uid = uid,
                    displayName = displayName,
                    role = KasMemberRole.ADMIN.rawValue,
                    status = "ACTIVE",
                    addedAtMillis = nowMillis
                )
            ),
            autoBackupEnabled = localStore.isAutoBackupEnabled(),
            lastAutoBackupAt = nowMillis,
            exportPreferences = exportPrefsToMap(_exportPrefsFlow.value)
        )

        return try {
            db.collection("kas_groups").document(groupId).set(buildGroupCreatePayload(newGroup)).await()
            val updated = _availableGroupsFlow.value + newGroup
            _availableGroupsFlow.value = updated
            switchActiveGroup(groupId)
            recordAutoBackupConfirmed(nowMillis, groupId)
            Result.success(groupId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, "kas_groups/$groupId")
            Result.failure(e)
        }
    }

    suspend fun addGroupMember(
        rawEmail: String,
        displayName: String,
        role: KasMemberRole
    ): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        if (group.roleForUser(uid, auth?.currentUser?.email) != KasMemberRole.ADMIN) {
            return Result.failure(IllegalStateException("Hanya Admin yang dapat menambah akun pengguna."))
        }

        val email = rawEmail.trim().lowercase()
        if (!EMAIL_REGEX.matches(email)) {
            return Result.failure(IllegalArgumentException("Format alamat email Google tidak valid."))
        }
        if (group.members.any { it.email.equals(email, ignoreCase = true) }) {
            return Result.failure(IllegalArgumentException("Akun $email sudah terdaftar di buku kas ini."))
        }
        if (group.members.size >= KasGroup.MAX_MEMBERS) {
            return Result.failure(IllegalStateException("Maksimal ${KasGroup.MAX_MEMBERS} akun pengguna per buku kas."))
        }

        val newMember = KasGroupMember(
            email = email,
            uid = "",
            displayName = displayName.trim().ifBlank { email.substringBefore("@") },
            role = role.rawValue,
            status = "INVITED",
            addedAtMillis = System.currentTimeMillis()
        )
        val newMembers = group.members + newMember
        val newMemberEmails = (group.memberEmails + email).distinct().take(KasGroup.MAX_MEMBERS)
        val newAdminEmails = if (role == KasMemberRole.ADMIN) {
            (group.adminEmails + email).distinct().take(KasGroup.MAX_MEMBERS)
        } else {
            group.adminEmails
        }

        return try {
            val nowMillis = System.currentTimeMillis()
            db.collection("kas_groups").document(group.id).update(
                mapOf(
                    "memberEmails" to newMemberEmails,
                    "adminEmails" to newAdminEmails,
                    "members" to newMembers.map { memberToMap(it) },
                    "lastAutoBackupAt" to nowMillis,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            val updatedGroup = group.copy(
                memberEmails = newMemberEmails,
                adminEmails = newAdminEmails,
                members = newMembers,
                lastAutoBackupAt = nowMillis
            )
            updateCachedGroup(updatedGroup)
            recordAutoBackupConfirmed(nowMillis, group.id)
            syncMembershipToSubcollections(group.id, uid, updatedGroup.memberUids, newMemberEmails)
            addAuditLog(
                transactionId = "TEAM_ACCESS",
                action = "UPDATE",
                details = "Menambahkan akun $email sebagai ${role.rawValue}",
                reason = "Pengaturan akses tim kolaborasi"
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "kas_groups/${group.id}")
            Result.failure(e)
        }
    }

    suspend fun updateGroupMemberRole(targetEmail: String, newRole: KasMemberRole): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        if (group.roleForUser(uid, auth?.currentUser?.email) != KasMemberRole.ADMIN) {
            return Result.failure(IllegalStateException("Hanya Admin yang dapat mengubah peran akun."))
        }

        val cleanEmail = targetEmail.trim().lowercase()
        if (cleanEmail == group.ownerEmail.lowercase()) {
            return Result.failure(IllegalStateException("Peran pemilik utama buku kas tidak dapat diubah."))
        }
        val targetMember = group.members.firstOrNull { it.email.equals(cleanEmail, ignoreCase = true) }
            ?: return Result.failure(IllegalArgumentException("Akun tidak ditemukan."))

        val updatedMembers = group.members.map {
            if (it.email.equals(cleanEmail, ignoreCase = true)) it.copy(role = newRole.rawValue) else it
        }
        val newAdminEmails = if (newRole == KasMemberRole.ADMIN) {
            (group.adminEmails + cleanEmail).distinct().take(KasGroup.MAX_MEMBERS)
        } else {
            group.adminEmails.filterNot { it.equals(cleanEmail, ignoreCase = true) }
        }
        val newAdminUids = if (newRole == KasMemberRole.ADMIN && targetMember.uid.isNotBlank()) {
            (group.adminUids + targetMember.uid).distinct().take(KasGroup.MAX_MEMBERS)
        } else if (newRole != KasMemberRole.ADMIN && targetMember.uid.isNotBlank()) {
            group.adminUids.filterNot { it == targetMember.uid }
        } else {
            group.adminUids
        }

        return try {
            db.collection("kas_groups").document(group.id).update(
                mapOf(
                    "adminEmails" to newAdminEmails,
                    "adminUids" to newAdminUids,
                    "members" to updatedMembers.map { memberToMap(it) },
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            updateCachedGroup(
                group.copy(
                    adminEmails = newAdminEmails,
                    adminUids = newAdminUids,
                    members = updatedMembers
                )
            )
            addAuditLog(
                transactionId = "TEAM_ACCESS",
                action = "UPDATE",
                details = "Mengubah peran $cleanEmail menjadi ${newRole.rawValue}",
                reason = "Pembaruan peran akun tim"
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "kas_groups/${group.id}")
            Result.failure(e)
        }
    }

    suspend fun removeGroupMember(targetEmail: String): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        if (group.roleForUser(uid, auth?.currentUser?.email) != KasMemberRole.ADMIN) {
            return Result.failure(IllegalStateException("Hanya Admin yang dapat menghapus akun."))
        }

        val cleanEmail = targetEmail.trim().lowercase()
        if (cleanEmail == group.ownerEmail.lowercase()) {
            return Result.failure(IllegalStateException("Pemilik utama buku kas tidak dapat dihapus."))
        }
        val targetMember = group.members.firstOrNull { it.email.equals(cleanEmail, ignoreCase = true) }
            ?: return Result.failure(IllegalArgumentException("Akun tidak ditemukan."))

        val updatedMembers = group.members.filterNot { it.email.equals(cleanEmail, ignoreCase = true) }
        val newMemberEmails = group.memberEmails.filterNot { it.equals(cleanEmail, ignoreCase = true) }
        val newAdminEmails = group.adminEmails.filterNot { it.equals(cleanEmail, ignoreCase = true) }
        val newMemberUids = if (targetMember.uid.isNotBlank()) {
            group.memberUids.filterNot { it == targetMember.uid }
        } else {
            group.memberUids
        }
        val newAdminUids = if (targetMember.uid.isNotBlank()) {
            group.adminUids.filterNot { it == targetMember.uid }
        } else {
            group.adminUids
        }

        return try {
            db.collection("kas_groups").document(group.id).update(
                mapOf(
                    "memberUids" to newMemberUids,
                    "memberEmails" to newMemberEmails,
                    "adminUids" to newAdminUids,
                    "adminEmails" to newAdminEmails,
                    "members" to updatedMembers.map { memberToMap(it) },
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            val updatedGroup = group.copy(
                memberUids = newMemberUids,
                memberEmails = newMemberEmails,
                adminUids = newAdminUids,
                adminEmails = newAdminEmails,
                members = updatedMembers
            )
            updateCachedGroup(updatedGroup)
            syncMembershipToSubcollections(group.id, uid, newMemberUids, newMemberEmails)
            addAuditLog(
                transactionId = "TEAM_ACCESS",
                action = "VOID",
                details = "Menghapus akses akun $cleanEmail dari buku kas",
                reason = "Pencabutan akses anggota"
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "kas_groups/${group.id}")
            Result.failure(e)
        }
    }

    private suspend fun syncMembershipToSubcollections(
        groupId: String,
        callerUid: String,
        memberUids: List<String>,
        memberEmails: List<String>
    ) {
        try {
            val safeUids = memberUids.ifEmpty { listOf(callerUid) }.distinct().take(KasGroup.MAX_MEMBERS)
            val safeEmails = memberEmails.distinct().take(KasGroup.MAX_MEMBERS)

            val txDocs = db.collection("kas_groups").document(groupId).collection("transactions")
                .whereArrayContains("memberUids", callerUid).get().await().documents
            for (chunk in txDocs.chunked(400)) {
                val batch = db.batch()
                for (doc in chunk) {
                    batch.update(
                        doc.reference,
                        mapOf(
                            "memberUids" to safeUids,
                            "memberEmails" to safeEmails,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
                batch.commit().await()
            }

            val logDocs = db.collection("kas_groups").document(groupId).collection("audit_logs")
                .whereArrayContains("memberUids", callerUid).get().await().documents
            for (chunk in logDocs.chunked(400)) {
                val batch = db.batch()
                for (doc in chunk) {
                    batch.update(
                        doc.reference,
                        mapOf(
                            "memberUids" to safeUids,
                            "memberEmails" to safeEmails
                        )
                    )
                }
                batch.commit().await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("KasRepository", "Sync membership to subcollections skipped: ${e.message}")
        }
    }

    private fun updateCachedGroup(updated: KasGroup) {
        _activeGroupFlow.value = updated
        _availableGroupsFlow.value = _availableGroupsFlow.value.map {
            if (it.id == updated.id) updated else it
        }
        _settingsFlow.value = localStore.saveSettingsLocal(updated.toAppSettings())
    }

    // --- PUBLIC 1-LINK REAL-TIME TRANSPARENCY (public_kas/{publicKasId}) ---

    suspend fun publishPublicKasReport(): Result<Long> {
        val ctx = context
        if (ctx != null && !PublicKasHelper.isOnline(ctx)) {
            return Result.failure(
                Exception("Perangkat sedang offline. Hubungkan ke internet untuk memperbarui Laporan Publik.")
            )
        }

        val activeGroup = _activeGroupFlow.value
        val currentSettings = _settingsFlow.value
        val publicKasId = (activeGroup?.publicKasId ?: currentSettings.publicKasId).let {
            if (PublicKasHelper.isValidPublicKasId(it)) it else PublicKasHelper.generatePublicKasId()
        }
        val writeSecret = (activeGroup?.writeSecret ?: currentSettings.writeSecret).let {
            if (PublicKasHelper.isValidWriteSecret(it)) it else PublicKasHelper.generateWriteSecret()
        }

        val activeTransactions = _transactionsFlow.value
            .filter { it.status == "ACTIVE" }
            .sortedWith(
                compareByDescending<Transaction> { it.date }
                    .thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
            )

        val totalIncome = activeTransactions.filter { it.type == "INCOME" }.sumOf { it.amount }
        val totalExpense = activeTransactions.filter { it.type == "EXPENSE" }.sumOf { it.amount }
        val initialBal = activeGroup?.initialBalance ?: currentSettings.initialBalance
        val totalBalance = initialBal + totalIncome - totalExpense

        val publicTransactions = activeTransactions.take(2000).map { tx ->
            mapOf(
                "id" to tx.id,
                "title" to tx.title.take(200),
                "category" to tx.category.ifBlank { "Umum" }.take(100),
                "type" to if (tx.type == "INCOME") "income" else "expense",
                "amount" to tx.amount.coerceAtLeast(0L),
                "date" to tx.date,
                "notes" to tx.description.take(500)
            )
        }

        val payload = hashMapOf<String, Any>(
            "writeSecret" to writeSecret,
            "ownerUid" to (activeGroup?.ownerUid?.ifBlank { auth?.currentUser?.uid.orEmpty() } ?: auth?.currentUser?.uid.orEmpty()),
            "groupName" to (activeGroup?.groupName ?: currentSettings.groupName).ifBlank { "Kas Transparan" }.take(120),
            "description" to (activeGroup?.description ?: currentSettings.description).take(500),
            "currencyCode" to (activeGroup?.currencyCode ?: currentSettings.currencyCode).ifBlank { "IDR" }.take(5),
            "initialBalance" to initialBal,
            "totalBalance" to totalBalance,
            "totalIncome" to totalIncome.coerceAtLeast(0L),
            "totalExpense" to totalExpense.coerceAtLeast(0L),
            "updatedAt" to FieldValue.serverTimestamp(),
            "transactions" to publicTransactions
        )

        val path = "public_kas/$publicKasId"
        return try {
            db.collection("public_kas").document(publicKasId).set(payload).await()
            val syncedNow = System.currentTimeMillis()
            _settingsFlow.value = localStore.saveSettingsLocal(
                currentSettings.copy(
                    publicKasId = publicKasId,
                    writeSecret = writeSecret,
                    publicLastSyncedAt = syncedNow
                )
            )
            if (activeGroup != null) {
                updateCachedGroup(activeGroup.copy(publicLastSyncedAt = syncedNow))
                try {
                    db.collection("kas_groups").document(activeGroup.id).update(
                        mapOf(
                            "publicLastSyncedAt" to syncedNow,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } catch (_: Exception) {
                    // Best-effort timestamp mirror on group doc
                }
            }
            Result.success(syncedNow)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            val friendlyMsg = when {
                e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    "Kunci pengaman kelompok tidak cocok untuk ID Kas ini. Pulihkan cadangan data bendahara jika Anda baru berganti HP."
                e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.UNAVAILABLE ->
                    "Server tidak dapat dijangkau. Periksa koneksi internet Anda."
                else -> e.localizedMessage ?: "Gagal menyinkronkan laporan ke web."
            }
            Result.failure(Exception(friendlyMsg, e))
        }
    }

    private fun triggerAutoSyncIfEnabled() {
        val currentSettings = _settingsFlow.value
        val activeGroup = _activeGroupFlow.value
        val autoSync = activeGroup?.publicAutoSync ?: currentSettings.publicAutoSync
        val ctx = context ?: return
        if (!autoSync) return
        if (!PublicKasHelper.isOnline(ctx)) return

        repoScope.launch {
            try {
                publishPublicKasReport()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("KasRepository", "Background public auto-sync skipped: ${e.message}")
            }
        }
    }

    fun observePublicKasReport(rawKasId: String): Flow<PublicKasUiState> {
        val cleanId = PublicKasHelper.normalizePublicKasId(rawKasId)
        if (!PublicKasHelper.isValidPublicKasId(cleanId)) {
            return flowOf(PublicKasUiState.NotFound(rawKasId.trim()))
        }

        val path = "public_kas/$cleanId"
        return db.collection("public_kas")
            .document(cleanId)
            .snapshots()
            .map { snapshot ->
                if (!snapshot.exists()) {
                    PublicKasUiState.NotFound(cleanId)
                } else {
                    val data = snapshot.getData(DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        ?: return@map PublicKasUiState.NotFound(cleanId)

                    val rawTxList = data["transactions"] as? List<*> ?: emptyList<Any>()
                    val parsedTransactions = rawTxList.mapNotNull { item ->
                        val map = item as? Map<*, *> ?: return@mapNotNull null
                        val rawType = (map["type"] as? String)?.lowercase() ?: "income"
                        PublicKasTransaction(
                            id = (map["id"] as? String).orEmpty(),
                            title = (map["title"] as? String).orEmpty(),
                            category = (map["category"] as? String).orEmpty().ifBlank { "Umum" },
                            type = if (rawType == "expense") "expense" else "income",
                            amount = (map["amount"] as? Number)?.toLong() ?: 0L,
                            date = (map["date"] as? String).orEmpty(),
                            notes = (map["notes"] as? String).orEmpty()
                        )
                    }

                    val updatedAtMillis = when (val ts = data["updatedAt"]) {
                        is Timestamp -> ts.toDate().time
                        is Number -> ts.toLong()
                        else -> 0L
                    }

                    PublicKasUiState.Success(
                        PublicKasReport(
                            publicKasId = cleanId,
                            ownerUid = (data["ownerUid"] as? String).orEmpty(),
                            groupName = (data["groupName"] as? String).orEmpty().ifBlank { "Kas Transparan" },
                            description = (data["description"] as? String).orEmpty(),
                            currencyCode = (data["currencyCode"] as? String).orEmpty().ifBlank { "IDR" },
                            initialBalance = (data["initialBalance"] as? Number)?.toLong() ?: 0L,
                            totalBalance = (data["totalBalance"] as? Number)?.toLong() ?: 0L,
                            totalIncome = (data["totalIncome"] as? Number)?.toLong() ?: 0L,
                            totalExpense = (data["totalExpense"] as? Number)?.toLong() ?: 0L,
                            updatedAtMillis = updatedAtMillis,
                            transactions = parsedTransactions
                        )
                    )
                }
            }
            .onStart { emit(PublicKasUiState.Loading) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (error is CancellationException && firestoreError == null) {
                    throw error
                }
                val root = firestoreError ?: error
                handleFirestoreError(root, OperationType.GET, path)
                emit(
                    PublicKasUiState.Error(
                        root.localizedMessage ?: "Gagal memuat laporan publik. Periksa koneksi internet Anda."
                    )
                )
            }
    }

    // --- COLLABORATIVE MUTATIONS ---

    suspend fun saveSettings(settings: AppSettings, triggerPublicSync: Boolean = true): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        val role = group.roleForUser(uid, auth?.currentUser?.email)

        if (role == KasMemberRole.EDITOR) {
            // Editors may customize local device theme/language only; shared group profile is Admin-only.
            val localOnly = _settingsFlow.value.copy(
                themeMode = settings.themeMode,
                language = settings.language
            )
            _settingsFlow.value = localStore.saveSettingsLocal(localOnly)
            val changedGroupFields = settings.groupName != group.groupName ||
                settings.adminName != group.adminName ||
                settings.initialBalance != group.initialBalance ||
                settings.currencyCode != group.currencyCode ||
                settings.publicAutoSync != group.publicAutoSync
            return if (changedGroupFields) {
                Result.failure(IllegalStateException("Hanya Admin yang dapat mengubah profil, saldo awal, atau mata uang grup."))
            } else {
                Result.success(Unit)
            }
        }

        val updatedGroup = group.copy(
            groupName = settings.groupName.ifBlank { "Kas Transparan" }.take(200),
            adminName = settings.adminName.take(100),
            description = settings.description.take(500),
            initialBalance = settings.initialBalance,
            currencyCode = settings.currencyCode.ifBlank { "IDR" }.take(5),
            language = settings.language.ifBlank { "id" }.take(10),
            themeMode = settings.themeMode.ifBlank { "LIGHT" },
            logoUrl = settings.logoUrl.take(2000),
            publicAutoSync = settings.publicAutoSync,
            publicBaseUrl = AppSettings.PUBLIC_WEB_BASE_URL
        )
        updateCachedGroup(updatedGroup)

        val updates = mapOf(
            "groupName" to updatedGroup.groupName,
            "adminName" to updatedGroup.adminName,
            "description" to updatedGroup.description,
            "initialBalance" to updatedGroup.initialBalance,
            "currencyCode" to updatedGroup.currencyCode,
            "language" to updatedGroup.language,
            "themeMode" to updatedGroup.themeMode,
            "logoUrl" to updatedGroup.logoUrl,
            "publicAutoSync" to updatedGroup.publicAutoSync,
            "publicBaseUrl" to updatedGroup.publicBaseUrl,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        return try {
            val writeTask = db.collection("kas_groups").document(group.id).update(updates)
            if (context == null) {
                writeTask.await()
                markAutoBackupCompleted(group.id, persistToGroupDoc = false)
            } else {
                repoScope.launch {
                    try {
                        writeTask.await()
                        markAutoBackupCompleted(group.id, persistToGroupDoc = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.UPDATE, "kas_groups/${group.id}")
                    }
                }
            }
            if (triggerPublicSync) triggerAutoSyncIfEnabled()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "kas_groups/${group.id}")
            Result.failure(e)
        }
    }

    suspend fun addInitialBalance(addedAmount: Long, note: String = ""): Result<Long> {
        val current = _settingsFlow.value
        val newBalance = (current.initialBalance + addedAmount).coerceAtLeast(0L)
        saveSettings(current.copy(initialBalance = newBalance)).onFailure { return Result.failure(it) }
        addAuditLog(
            transactionId = "INITIAL_BALANCE",
            action = "UPDATE",
            details = "Penambahan saldo awal sebesar $addedAmount (Saldo awal baru: $newBalance)",
            reason = note.ifBlank { "Penambahan saldo awal kas" }
        )
        return Result.success(newBalance)
    }

    suspend fun setInitialBalance(newAmount: Long, note: String = ""): Result<Long> {
        val current = _settingsFlow.value
        val prevBalance = current.initialBalance
        val cleanAmount = newAmount.coerceAtLeast(0L)
        saveSettings(current.copy(initialBalance = cleanAmount)).onFailure { return Result.failure(it) }
        addAuditLog(
            transactionId = "INITIAL_BALANCE",
            action = "UPDATE",
            details = "Perubahan saldo awal dari $prevBalance menjadi $cleanAmount",
            reason = note.ifBlank { "Penyesuaian saldo awal kas" }
        )
        return Result.success(cleanAmount)
    }

    suspend fun addTransaction(transaction: Transaction): Result<String> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        val email = getSignedInUserEmail() ?: group.ownerEmail
        val actorName = getSignedInUserDisplayName()
        val docId = if (transaction.id.isNotBlank()) transaction.id else UUID.randomUUID().toString()
        val timestampNow = transaction.createdAt ?: Timestamp.now()

        val safeUids = (group.memberUids + uid).distinct().take(KasGroup.MAX_MEMBERS)
        val safeEmails = (group.memberEmails + email).distinct().take(KasGroup.MAX_MEMBERS)

        val newTx = transaction.copy(
            id = docId,
            userId = uid,
            groupId = group.id,
            createdByEmail = email,
            createdByName = actorName,
            memberUids = safeUids,
            memberEmails = safeEmails,
            status = "ACTIVE",
            createdAt = timestampNow,
            updatedAt = timestampNow
        )

        val currentList = _transactionsFlow.value.toMutableList()
        currentList.add(0, newTx)
        val sortedList = currentList.sortedWith(
            compareByDescending<Transaction> { it.date }
                .thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
        )
        _transactionsFlow.value = sortedList
        localStore.saveTransactionsForGroup(group.id, sortedList)

        val path = "kas_groups/${group.id}/transactions/$docId"
        val docRef = db.collection("kas_groups").document(group.id).collection("transactions").document(docId)
        val payload = mutableMapOf<String, Any>(
            "userId" to uid,
            "groupId" to group.id,
            "createdByEmail" to email.take(200),
            "createdByName" to actorName.take(120),
            "memberUids" to safeUids,
            "memberEmails" to safeEmails,
            "type" to transaction.type,
            "title" to transaction.title.take(200),
            "amount" to transaction.amount.coerceAtLeast(0L),
            "category" to transaction.category.ifBlank { "Umum" }.take(100),
            "date" to transaction.date,
            "status" to "ACTIVE",
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        if (transaction.description.isNotBlank()) payload["description"] = transaction.description.take(1000)
        if (transaction.paymentMethod.isNotBlank()) payload["paymentMethod"] = transaction.paymentMethod.take(100)
        if (transaction.receiptUrl.isNotBlank()) payload["receiptUrl"] = transaction.receiptUrl.take(2000)
        if (transaction.voidReason.isNotBlank()) payload["voidReason"] = transaction.voidReason.take(500)

        return try {
            val writeTask = docRef.set(payload)
            if (context == null) {
                writeTask.await()
                markAutoBackupCompleted(group.id, persistToGroupDoc = false)
            } else {
                repoScope.launch {
                    try {
                        writeTask.await()
                        markAutoBackupCompleted(group.id, persistToGroupDoc = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.CREATE, path)
                    }
                }
            }
            addAuditLog(
                transactionId = docId,
                action = "CREATE",
                details = "Transaksi ${transaction.type} ditambahkan oleh $actorName: ${transaction.title} sebesar ${transaction.amount}",
                reason = "Pencatatan kas baru"
            )
            triggerAutoSyncIfEnabled()
            Result.success(docId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateTransaction(transaction: Transaction, reason: String): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val actorName = getSignedInUserDisplayName()
        val currentList = _transactionsFlow.value.toMutableList()
        val index = currentList.indexOfFirst { it.id == transaction.id }
        if (index != -1) {
            currentList[index] = transaction
            _transactionsFlow.value = currentList
            localStore.saveTransactionsForGroup(group.id, currentList)
        }

        val path = "kas_groups/${group.id}/transactions/${transaction.id}"
        val docRef = db.collection("kas_groups").document(group.id).collection("transactions").document(transaction.id)
        val updates = mapOf(
            "type" to transaction.type,
            "title" to transaction.title.take(200),
            "amount" to transaction.amount.coerceAtLeast(0L),
            "category" to transaction.category.ifBlank { "Umum" }.take(100),
            "date" to transaction.date,
            "description" to transaction.description.take(1000),
            "paymentMethod" to transaction.paymentMethod.take(100),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        return try {
            val writeTask = docRef.update(updates)
            if (context == null) {
                writeTask.await()
                markAutoBackupCompleted(group.id, persistToGroupDoc = false)
            } else {
                repoScope.launch {
                    try {
                        writeTask.await()
                        markAutoBackupCompleted(group.id, persistToGroupDoc = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.UPDATE, path)
                    }
                }
            }
            addAuditLog(
                transactionId = transaction.id,
                action = "UPDATE",
                details = "Koreksi transaksi ${transaction.title} oleh $actorName",
                reason = reason.ifBlank { "Koreksi data oleh pengurus" }
            )
            triggerAutoSyncIfEnabled()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun voidTransaction(transaction: Transaction, reason: String): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val actorName = getSignedInUserDisplayName()
        val currentList = _transactionsFlow.value.toMutableList()
        val index = currentList.indexOfFirst { it.id == transaction.id }
        if (index != -1) {
            currentList[index] = currentList[index].copy(
                status = "VOID",
                voidReason = reason.ifBlank { "Dibatalkan oleh pengurus" }
            )
            _transactionsFlow.value = currentList
            localStore.saveTransactionsForGroup(group.id, currentList)
        }

        val path = "kas_groups/${group.id}/transactions/${transaction.id}"
        val docRef = db.collection("kas_groups").document(group.id).collection("transactions").document(transaction.id)
        val updates = mapOf(
            "status" to "VOID",
            "voidReason" to reason.take(500),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        return try {
            val writeTask = docRef.update(updates)
            if (context == null) {
                writeTask.await()
                markAutoBackupCompleted(group.id, persistToGroupDoc = false)
            } else {
                repoScope.launch {
                    try {
                        writeTask.await()
                        markAutoBackupCompleted(group.id, persistToGroupDoc = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.UPDATE, path)
                    }
                }
            }
            addAuditLog(
                transactionId = transaction.id,
                action = "VOID",
                details = "Pembatalan transaksi ${transaction.title} sebesar ${transaction.amount} oleh $actorName",
                reason = reason.ifBlank { "Dibatalkan oleh pengurus" }
            )
            triggerAutoSyncIfEnabled()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteTransaction(transactionId: String): Result<Unit> {
        val group = ensureActiveGroup().getOrElse { return Result.failure(it) }
        val uid = auth?.currentUser?.uid ?: return Result.failure(Exception("Harus login terlebih dahulu."))
        if (group.roleForUser(uid, auth?.currentUser?.email) != KasMemberRole.ADMIN) {
            return Result.failure(IllegalStateException("Hanya Admin yang dapat menghapus permanen."))
        }

        val currentList = _transactionsFlow.value.toMutableList()
        currentList.removeAll { it.id == transactionId }
        _transactionsFlow.value = currentList
        localStore.saveTransactionsForGroup(group.id, currentList)

        val path = "kas_groups/${group.id}/transactions/$transactionId"
        val docRef = db.collection("kas_groups").document(group.id).collection("transactions").document(transactionId)
        return try {
            val writeTask = docRef.delete()
            if (context == null) {
                writeTask.await()
                markAutoBackupCompleted(group.id, persistToGroupDoc = false)
            } else {
                repoScope.launch {
                    try {
                        writeTask.await()
                        markAutoBackupCompleted(group.id, persistToGroupDoc = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.DELETE, path)
                    }
                }
            }
            addAuditLog(
                transactionId = transactionId,
                action = "VOID",
                details = "Transaksi dihapus permanen oleh Admin",
                reason = "Penghapusan oleh admin"
            )
            triggerAutoSyncIfEnabled()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    private suspend fun addAuditLog(
        transactionId: String,
        action: String,
        details: String,
        reason: String
    ) {
        val group = _activeGroupFlow.value ?: return
        val uid = auth?.currentUser?.uid ?: return
        val email = getSignedInUserEmail() ?: group.ownerEmail
        val actorName = getSignedInUserDisplayName()
        val logId = UUID.randomUUID().toString()

        val safeUids = (group.memberUids + uid).distinct().take(KasGroup.MAX_MEMBERS)
        val safeEmails = (group.memberEmails + email).distinct().take(KasGroup.MAX_MEMBERS)

        val newLog = AuditLog(
            id = logId,
            userId = uid,
            groupId = group.id,
            actorEmail = email,
            actorName = actorName,
            memberUids = safeUids,
            memberEmails = safeEmails,
            transactionId = transactionId,
            action = action,
            details = details,
            reason = reason
        )
        val currentLogs = _auditLogsFlow.value.toMutableList()
        currentLogs.add(0, newLog)
        _auditLogsFlow.value = currentLogs
        localStore.saveAuditLogsForGroup(group.id, currentLogs)

        val path = "kas_groups/${group.id}/audit_logs/$logId"
        val logRef = db.collection("kas_groups").document(group.id).collection("audit_logs").document(logId)
        val logData = mapOf(
            "userId" to uid,
            "groupId" to group.id,
            "actorEmail" to email.take(200),
            "actorName" to actorName.take(120),
            "memberUids" to safeUids,
            "memberEmails" to safeEmails,
            "transactionId" to transactionId.take(128),
            "action" to action,
            "details" to details.take(2000),
            "reason" to reason.take(500),
            "createdAt" to FieldValue.serverTimestamp()
        )
        repoScope.launch {
            try {
                logRef.set(logData).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.CREATE, path)
            }
        }
    }

    // --- BACKUP & RESTORE ---

    fun exportBackupJson(): String {
        return KasBackupHelper.exportBackupJson(
            settings = _settingsFlow.value,
            transactions = _transactionsFlow.value,
            auditLogs = _auditLogsFlow.value,
            exportPrefs = _exportPrefsFlow.value
        )
    }

    fun createBackupFile(): File? {
        val ctx = context ?: return null
        val file = KasBackupHelper.createBackupFile(ctx, exportBackupJson())
        if (file != null) {
            setLastBackupTimestamp(System.currentTimeMillis())
        }
        return file
    }

    suspend fun restoreBackup(jsonString: String): Result<Int> {
        return try {
            val existing = _settingsFlow.value
            val payload = KasBackupHelper.parseBackupJson(
                jsonString = jsonString,
                fallbackPublicId = existing.publicKasId,
                fallbackWriteSecret = existing.writeSecret
            )

            val group = ensureActiveGroup().getOrNull()
            val uid = auth?.currentUser?.uid
            val email = getSignedInUserEmail() ?: group?.ownerEmail.orEmpty()
            val actorName = getSignedInUserDisplayName()

            payload.settings?.let { restored ->
                if (group != null && group.roleForUser(uid, auth?.currentUser?.email) == KasMemberRole.ADMIN) {
                    saveSettings(restored, triggerPublicSync = false)
                } else {
                    _settingsFlow.value = localStore.saveSettingsLocal(restored)
                }
            }

            var restoredCount = 0
            payload.transactions?.let { list ->
                restoredCount = list.size
                if (group != null && uid != null) {
                    val enriched = list.map { tx ->
                        tx.copy(
                            userId = uid,
                            groupId = group.id,
                            createdByEmail = tx.createdByEmail.ifBlank { email },
                            createdByName = tx.createdByName.ifBlank { actorName },
                            memberUids = group.memberUids.ifEmpty { listOf(uid) },
                            memberEmails = group.memberEmails.ifEmpty { listOf(email) }
                        )
                    }
                    _transactionsFlow.value = enriched
                    localStore.saveTransactionsForGroup(group.id, enriched)
                    val groupRef = db.collection("kas_groups").document(group.id)
                    for (chunk in enriched.chunked(400)) {
                        val batch = db.batch()
                        for (tx in chunk) {
                            val txMap = mutableMapOf<String, Any>(
                                "userId" to uid,
                                "groupId" to group.id,
                                "createdByEmail" to tx.createdByEmail.take(200),
                                "createdByName" to tx.createdByName.take(120),
                                "memberUids" to tx.memberUids,
                                "memberEmails" to tx.memberEmails,
                                "type" to tx.type,
                                "title" to tx.title.ifBlank { "Transaksi" }.take(200),
                                "amount" to tx.amount.coerceAtLeast(0L),
                                "category" to tx.category.ifBlank { "Umum" }.take(100),
                                "date" to tx.date.ifBlank { "2026-01-01" }.take(10),
                                "status" to tx.status,
                                "createdAt" to FieldValue.serverTimestamp(),
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                            if (tx.description.isNotBlank()) txMap["description"] = tx.description.take(1000)
                            if (tx.paymentMethod.isNotBlank()) txMap["paymentMethod"] = tx.paymentMethod.take(100)
                            batch.set(groupRef.collection("transactions").document(tx.id), txMap)
                        }
                        batch.commit().await()
                    }
                }
            }

            payload.auditLogs?.let { logs ->
                if (group != null) {
                    _auditLogsFlow.value = logs
                    localStore.saveAuditLogsForGroup(group.id, logs)
                }
            }

            payload.exportPreferences?.let { exportPrefs ->
                saveExportPreferences(exportPrefs)
            }

            if (group != null) {
                markAutoBackupCompleted(group.id, persistToGroupDoc = true)
            }
            triggerAutoSyncIfEnabled()
            Result.success(restoredCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("KasRepository", "Failed to restore backup", e)
            Result.failure(e)
        }
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean): Result<Unit> {
        localStore.setAutoBackupEnabled(enabled)
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(isEnabled = enabled, lastError = null)

        val group = _activeGroupFlow.value ?: return Result.success(Unit)
        val uid = auth?.currentUser?.uid ?: return Result.success(Unit)
        if (group.roleForUser(uid, auth?.currentUser?.email) != KasMemberRole.ADMIN) {
            return Result.success(Unit)
        }

        return try {
            db.collection("kas_groups").document(group.id).update(
                mapOf(
                    "autoBackupEnabled" to enabled,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            updateCachedGroup(group.copy(autoBackupEnabled = enabled))
            if (enabled) {
                performAutoBackupNow()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("KasRepository", "Toggle auto backup error: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun performAutoBackupNow(): Result<Long> {
        val ctx = context
        if (ctx != null && !PublicKasHelper.isOnline(ctx)) {
            val msg = "Perangkat sedang offline. Hubungkan ke internet untuk mencadangkan data."
            _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(isBackingUp = false, lastError = msg)
            return Result.failure(Exception(msg))
        }

        val currentUser = auth?.currentUser ?: return Result.failure(Exception("Silakan masuk dengan akun Google terlebih dahulu."))
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(isBackingUp = true, lastError = null)

        return try {
            val group = ensureActiveGroup().getOrElse { throw it }
            val uid = currentUser.uid
            val email = getSignedInUserEmail() ?: group.ownerEmail
            val actorName = getSignedInUserDisplayName()
            val role = group.roleForUser(uid, currentUser.email)
            val groupRef = db.collection("kas_groups").document(group.id)
            val nowMillis = System.currentTimeMillis()

            // Push local transactions that may have been queued while offline
            val safeUids = (group.memberUids + uid).distinct().take(KasGroup.MAX_MEMBERS)
            val safeEmails = (group.memberEmails + email).distinct().take(KasGroup.MAX_MEMBERS)
            val currentTxs = _transactionsFlow.value
            for (chunk in currentTxs.chunked(400)) {
                val batch = db.batch()
                for (tx in chunk) {
                    val txId = tx.id.ifBlank { UUID.randomUUID().toString() }
                    val txMap = mutableMapOf<String, Any>(
                        "userId" to tx.userId.ifBlank { uid },
                        "groupId" to group.id,
                        "createdByEmail" to tx.createdByEmail.ifBlank { email }.take(200),
                        "createdByName" to tx.createdByName.ifBlank { actorName }.take(120),
                        "memberUids" to safeUids,
                        "memberEmails" to safeEmails,
                        "type" to tx.type,
                        "title" to tx.title.ifBlank { "Transaksi" }.take(200),
                        "amount" to tx.amount.coerceAtLeast(0L),
                        "category" to tx.category.ifBlank { "Umum" }.take(100),
                        "date" to tx.date.ifBlank { "2026-01-01" }.take(10),
                        "status" to tx.status,
                        "createdAt" to (tx.createdAt ?: FieldValue.serverTimestamp()),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (tx.description.isNotBlank()) txMap["description"] = tx.description.take(1000)
                    if (tx.paymentMethod.isNotBlank()) txMap["paymentMethod"] = tx.paymentMethod.take(100)
                    if (tx.receiptUrl.isNotBlank()) txMap["receiptUrl"] = tx.receiptUrl.take(2000)
                    if (tx.voidReason.isNotBlank()) txMap["voidReason"] = tx.voidReason.take(500)
                    batch.set(groupRef.collection("transactions").document(txId), txMap)
                }
                batch.commit().await()
            }

            if (role == KasMemberRole.ADMIN) {
                val curSettings = _settingsFlow.value
                val exportMap = exportPrefsToMap(_exportPrefsFlow.value)
                groupRef.update(
                    mapOf(
                        "groupName" to curSettings.groupName.ifBlank { "Kas Transparan" }.take(200),
                        "adminName" to curSettings.adminName.take(100),
                        "description" to curSettings.description.take(500),
                        "initialBalance" to curSettings.initialBalance,
                        "currencyCode" to curSettings.currencyCode.ifBlank { "IDR" }.take(5),
                        "language" to curSettings.language.ifBlank { "id" }.take(10),
                        "themeMode" to curSettings.themeMode.ifBlank { "LIGHT" },
                        "publicAutoSync" to curSettings.publicAutoSync,
                        "autoBackupEnabled" to _autoBackupStatusFlow.value.isEnabled,
                        "lastAutoBackupAt" to nowMillis,
                        "exportPreferences" to exportMap,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                updateCachedGroup(
                    group.copy(
                        groupName = curSettings.groupName.ifBlank { "Kas Transparan" }.take(200),
                        adminName = curSettings.adminName.take(100),
                        description = curSettings.description.take(500),
                        initialBalance = curSettings.initialBalance,
                        currencyCode = curSettings.currencyCode.ifBlank { "IDR" }.take(5),
                        language = curSettings.language.ifBlank { "id" }.take(10),
                        themeMode = curSettings.themeMode.ifBlank { "LIGHT" },
                        publicAutoSync = curSettings.publicAutoSync,
                        autoBackupEnabled = _autoBackupStatusFlow.value.isEnabled,
                        lastAutoBackupAt = nowMillis,
                        exportPreferences = exportMap
                    )
                )
            } else {
                groupRef.update(
                    mapOf(
                        "lastAutoBackupAt" to nowMillis,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                updateCachedGroup(group.copy(lastAutoBackupAt = nowMillis))
            }

            recordAutoBackupConfirmed(nowMillis, group.id)
            Result.success(nowMillis)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("KasRepository", "Auto backup failed", e)
            val errMsg = e.localizedMessage ?: "Gagal mencadangkan data otomatis."
            _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
                isBackingUp = false,
                lastError = errMsg
            )
            Result.failure(Exception(errMsg, e))
        }
    }

    suspend fun restoreFromAutoBackup(): Result<Int> {
        val ctx = context
        if (ctx != null && !PublicKasHelper.isOnline(ctx)) {
            return Result.failure(Exception("Perangkat sedang offline. Hubungkan ke internet untuk memulihkan data."))
        }

        val currentUser = auth?.currentUser ?: return Result.failure(Exception("Silakan masuk dengan akun Google terlebih dahulu."))
        val uid = currentUser.uid
        val rawEmail = currentUser.email?.trim()?.lowercase().orEmpty()
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(isRestoring = true, lastError = null)

        return try {
            val discoveredMap = fetchDiscoveredGroupsForUser(uid, rawEmail, currentUser.isEmailVerified, Source.SERVER)
            if (discoveredMap.isEmpty()) {
                _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(isRestoring = false)
                return Result.failure(Exception("Belum ada cadangan otomatis tersimpan untuk akun Google ini."))
            }

            val resolvedGroups = discoveredMap.values.map { candidate ->
                if (currentUser.isEmailVerified && uid !in candidate.memberUids && candidate.memberEmails.any { m -> m.equals(rawEmail, true) }) {
                    claimGroupInvitation(candidate, currentUser)
                } else {
                    candidate
                }
            }
            applyDiscoveredGroups(resolvedGroups, uid)

            val chosenGroup = _activeGroupFlow.value ?: resolvedGroups.first()
            val filterField = if (uid !in chosenGroup.memberUids && currentUser.isEmailVerified && rawEmail.isNotBlank()) {
                "memberEmails"
            } else {
                "memberUids"
            }
            val filterValue = if (filterField == "memberEmails") rawEmail else uid

            val txSnap = db.collection("kas_groups").document(chosenGroup.id).collection("transactions")
                .whereArrayContains(filterField, filterValue)
                .get(Source.SERVER)
                .await()
            val restoredTransactions = txSnap.documents.mapNotNull { doc ->
                try {
                    doc.toObject(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        ?.copy(id = doc.id, groupId = chosenGroup.id)
                } catch (_: Exception) {
                    null
                }
            }.sortedWith(
                compareByDescending<Transaction> { it.date }
                    .thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
            )
            localStore.saveTransactionsForGroup(chosenGroup.id, restoredTransactions)
            _transactionsFlow.value = restoredTransactions

            val logSnap = db.collection("kas_groups").document(chosenGroup.id).collection("audit_logs")
                .whereArrayContains(filterField, filterValue)
                .get(Source.SERVER)
                .await()
            val restoredLogs = logSnap.documents.mapNotNull { doc ->
                try {
                    doc.toObject(AuditLog::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        ?.copy(id = doc.id, groupId = chosenGroup.id)
                } catch (_: Exception) {
                    null
                }
            }.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
            localStore.saveAuditLogsForGroup(chosenGroup.id, restoredLogs)
            _auditLogsFlow.value = restoredLogs

            _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
                isRestoring = false,
                lastBackedUpAt = maxOf(chosenGroup.lastAutoBackupAt, _autoBackupStatusFlow.value.lastBackedUpAt),
                lastError = null
            )
            Result.success(restoredTransactions.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("KasRepository", "Auto restore failed", e)
            val errMsg = e.localizedMessage ?: "Gagal memulihkan cadangan otomatis."
            _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
                isRestoring = false,
                lastError = errMsg
            )
            Result.failure(Exception(errMsg, e))
        }
    }

    private suspend fun markAutoBackupCompleted(groupId: String, persistToGroupDoc: Boolean) {
        if (!_autoBackupStatusFlow.value.isEnabled) return
        val nowMillis = System.currentTimeMillis()
        recordAutoBackupConfirmed(nowMillis, groupId)
        if (persistToGroupDoc) {
            try {
                db.collection("kas_groups").document(groupId).update(
                    mapOf(
                        "lastAutoBackupAt" to nowMillis,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort timestamp mirror
            }
        }
    }

    private fun recordAutoBackupConfirmed(timestampMillis: Long, groupId: String) {
        localStore.setLastAutoBackupTimestamp(timestampMillis)
        _autoBackupStatusFlow.value = _autoBackupStatusFlow.value.copy(
            isBackingUp = false,
            lastBackedUpAt = maxOf(timestampMillis, _autoBackupStatusFlow.value.lastBackedUpAt),
            lastError = null
        )
        val active = _activeGroupFlow.value
        if (active != null && active.id == groupId && timestampMillis > active.lastAutoBackupAt) {
            val updated = active.copy(lastAutoBackupAt = timestampMillis)
            _activeGroupFlow.value = updated
            _availableGroupsFlow.value = _availableGroupsFlow.value.map {
                if (it.id == groupId) updated else it
            }
        }
    }

    private fun exportPrefsToMap(prefs: ExportPreferences): Map<String, Any> {
        val safe = prefs.ensureAtLeastOneActive()
        return mapOf(
            "showShareImage" to safe.showShareImage,
            "showSharePdf" to safe.showSharePdf,
            "showShareExcel" to safe.showShareExcel,
            "excelColumnMode" to safe.excelColumnMode.key,
            "showShareDoc" to safe.showShareDoc
        )
    }

    fun getLastBackupTimestamp(): Long = localStore.getLastBackupTimestamp()

    fun setLastBackupTimestamp(time: Long) = localStore.setLastBackupTimestamp(time)

    // --- BACKUP PAYLOAD HELPERS ---

    private fun buildGroupCreatePayload(group: KasGroup): Map<String, Any> {
        return mapOf(
            "ownerUid" to group.ownerUid,
            "ownerEmail" to group.ownerEmail.lowercase(),
            "groupName" to group.groupName.ifBlank { "Kas Transparan" }.take(200),
            "adminName" to group.adminName.take(100),
            "description" to group.description.take(500),
            "initialBalance" to group.initialBalance,
            "currencyCode" to group.currencyCode.ifBlank { "IDR" }.take(5),
            "language" to group.language.ifBlank { "id" }.take(10),
            "themeMode" to group.themeMode.ifBlank { "LIGHT" },
            "logoUrl" to group.logoUrl.take(2000),
            "publicKasId" to group.publicKasId,
            "writeSecret" to group.writeSecret,
            "publicAutoSync" to group.publicAutoSync,
            "publicLastSyncedAt" to group.publicLastSyncedAt,
            "publicBaseUrl" to group.publicBaseUrl.take(500),
            "memberUids" to group.memberUids.distinct().take(KasGroup.MAX_MEMBERS),
            "memberEmails" to group.memberEmails.map { it.lowercase() }.distinct().take(KasGroup.MAX_MEMBERS),
            "adminUids" to group.adminUids.distinct().take(KasGroup.MAX_MEMBERS),
            "adminEmails" to group.adminEmails.map { it.lowercase() }.distinct().take(KasGroup.MAX_MEMBERS),
            "members" to group.members.take(KasGroup.MAX_MEMBERS).map { memberToMap(it) },
            "autoBackupEnabled" to group.autoBackupEnabled,
            "lastAutoBackupAt" to group.lastAutoBackupAt,
            "exportPreferences" to (group.exportPreferences.ifEmpty { exportPrefsToMap(_exportPrefsFlow.value) }),
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
    }

    private fun memberToMap(member: KasGroupMember): Map<String, Any> {
        return mapOf(
            "email" to member.email.trim().lowercase(),
            "uid" to member.uid,
            "displayName" to member.displayName.take(120),
            "role" to member.role,
            "status" to member.status,
            "addedAtMillis" to member.addedAtMillis
        )
    }
}
