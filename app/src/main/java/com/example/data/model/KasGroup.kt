package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class KasMemberRole(val rawValue: String) {
    ADMIN("ADMIN"),
    EDITOR("EDITOR");

    companion object {
        fun fromRaw(raw: String?): KasMemberRole {
            return entries.firstOrNull { it.rawValue.equals(raw?.trim(), ignoreCase = true) } ?: EDITOR
        }
    }
}

@Keep
@IgnoreExtraProperties
data class KasGroupMember(
    val email: String = "",
    val uid: String = "",
    val displayName: String = "",
    val role: String = KasMemberRole.EDITOR.rawValue,
    val status: String = "INVITED", // "ACTIVE" or "INVITED"
    val addedAtMillis: Long = 0L
) {
    fun resolvedRole(): KasMemberRole = KasMemberRole.fromRaw(role)
}

@Keep
@IgnoreExtraProperties
data class KasGroup(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val ownerEmail: String = "",
    val groupName: String = "Kas Transparan",
    val adminName: String = "Admin Kas",
    val description: String = "",
    val initialBalance: Long = 0L,
    val currencyCode: String = "IDR",
    val language: String = "id",
    val themeMode: String = "LIGHT",
    val logoUrl: String = "",
    val publicKasId: String = "",
    val writeSecret: String = "",
    val publicAutoSync: Boolean = true,
    val publicLastSyncedAt: Long = 0L,
    val publicBaseUrl: String = AppSettings.PUBLIC_WEB_BASE_URL,
    val memberUids: List<String> = emptyList(),
    val memberEmails: List<String> = emptyList(),
    val adminUids: List<String> = emptyList(),
    val adminEmails: List<String> = emptyList(),
    val members: List<KasGroupMember> = emptyList(),
    val autoBackupEnabled: Boolean = true,
    val lastAutoBackupAt: Long = 0L,
    val exportPreferences: Map<String, Any> = emptyMap(),
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    companion object {
        const val MAX_MEMBERS = 5
    }

    fun roleForUser(uid: String?, email: String?): KasMemberRole {
        val cleanUid = uid.orEmpty().trim()
        val cleanEmail = email.orEmpty().trim().lowercase()
        if (cleanUid.isNotEmpty() && (cleanUid == ownerUid || cleanUid in adminUids)) {
            return KasMemberRole.ADMIN
        }
        if (cleanEmail.isNotEmpty() && (cleanEmail == ownerEmail.lowercase() || adminEmails.any { it.equals(cleanEmail, ignoreCase = true) })) {
            return KasMemberRole.ADMIN
        }
        val memberMatch = members.firstOrNull {
            (cleanUid.isNotEmpty() && it.uid == cleanUid) ||
                (cleanEmail.isNotEmpty() && it.email.equals(cleanEmail, ignoreCase = true))
        }
        return memberMatch?.resolvedRole() ?: KasMemberRole.EDITOR
    }

    fun toAppSettings(): AppSettings {
        return AppSettings(
            userId = ownerUid,
            groupName = groupName,
            adminName = adminName,
            description = description,
            initialBalance = initialBalance,
            currencyCode = currencyCode,
            language = language,
            themeMode = themeMode,
            logoUrl = logoUrl,
            publicKasId = publicKasId,
            writeSecret = writeSecret,
            publicAutoSync = publicAutoSync,
            publicLastSyncedAt = publicLastSyncedAt,
            publicBaseUrl = PublicKasHelper.sanitizePublicBaseUrl(publicBaseUrl),
            updatedAt = updatedAt
        )
    }

    fun toExportPreferences(): ExportPreferences? {
        if (exportPreferences.isEmpty()) return null
        val showImage = exportPreferences["showShareImage"] as? Boolean ?: true
        val showPdf = exportPreferences["showSharePdf"] as? Boolean ?: true
        val showExcel = exportPreferences["showShareExcel"] as? Boolean ?: true
        val excelMode = ExcelColumnMode.fromKey(exportPreferences["excelColumnMode"] as? String)
        val showDoc = exportPreferences["showShareDoc"] as? Boolean ?: true
        return ExportPreferences(
            showShareImage = showImage,
            showSharePdf = showPdf,
            showShareExcel = showExcel,
            excelColumnMode = excelMode,
            showShareDoc = showDoc
        ).ensureAtLeastOneActive()
    }
}
