package com.example.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.data.model.AppSettings
import com.example.data.model.AuditLog
import com.example.data.model.ExcelColumnMode
import com.example.data.model.ExportPreferences
import com.example.data.model.PublicKasHelper
import com.example.data.model.Transaction
import com.google.firebase.Timestamp
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date
import java.util.UUID

internal class KasLocalStore(context: Context?) {

    private val prefs: SharedPreferences? =
        context?.getSharedPreferences("kas_transparan_local_data", Context.MODE_PRIVATE)

    fun loadSettingsLocal(): AppSettings {
        val jsonStr = prefs?.getString("settings_data", null)
        val parsed = if (jsonStr == null) {
            AppSettings()
        } else {
            try {
                val json = JSONObject(jsonStr)
                AppSettings(
                    userId = json.optString("userId", "admin_local"),
                    groupName = json.optString("groupName", "Kelompok Kas"),
                    adminName = json.optString("adminName", "Admin Kas"),
                    description = json.optString("description", ""),
                    initialBalance = json.optLong("initialBalance", 0L),
                    currencyCode = json.optString("currencyCode", "IDR"),
                    language = json.optString("language", "id"),
                    themeMode = json.optString("themeMode", "LIGHT"),
                    logoUrl = json.optString("logoUrl", ""),
                    publicKasId = json.optString("publicKasId", ""),
                    writeSecret = json.optString("writeSecret", ""),
                    publicAutoSync = json.optBoolean("publicAutoSync", true),
                    publicLastSyncedAt = json.optLong("publicLastSyncedAt", 0L),
                    publicBaseUrl = PublicKasHelper.sanitizePublicBaseUrl(
                        json.optString("publicBaseUrl", AppSettings.PUBLIC_WEB_BASE_URL)
                    )
                )
            } catch (_: Exception) {
                AppSettings()
            }
        }

        val needsId = !PublicKasHelper.isValidPublicKasId(parsed.publicKasId)
        val needsSecret = !PublicKasHelper.isValidWriteSecret(parsed.writeSecret)
        val needsBaseMigration = parsed.publicBaseUrl != AppSettings.PUBLIC_WEB_BASE_URL
        return if (needsId || needsSecret || needsBaseMigration) {
            val initialized = parsed.copy(
                publicKasId = if (needsId) PublicKasHelper.generatePublicKasId() else parsed.publicKasId,
                writeSecret = if (needsSecret) PublicKasHelper.generateWriteSecret() else parsed.writeSecret,
                publicBaseUrl = AppSettings.PUBLIC_WEB_BASE_URL
            )
            saveSettingsLocal(initialized)
            initialized
        } else {
            parsed
        }
    }

    fun saveSettingsLocal(settings: AppSettings): AppSettings {
        val validPublicId = if (PublicKasHelper.isValidPublicKasId(settings.publicKasId)) {
            settings.publicKasId
        } else {
            PublicKasHelper.generatePublicKasId()
        }
        val validWriteSecret = if (PublicKasHelper.isValidWriteSecret(settings.writeSecret)) {
            settings.writeSecret
        } else {
            PublicKasHelper.generateWriteSecret()
        }
        val safeSettings = settings.copy(
            publicKasId = validPublicId,
            writeSecret = validWriteSecret,
            publicBaseUrl = PublicKasHelper.sanitizePublicBaseUrl(settings.publicBaseUrl)
        )
        try {
            val json = JSONObject().apply {
                put("userId", safeSettings.userId)
                put("groupName", safeSettings.groupName)
                put("adminName", safeSettings.adminName)
                put("description", safeSettings.description)
                put("initialBalance", safeSettings.initialBalance)
                put("currencyCode", safeSettings.currencyCode)
                put("language", safeSettings.language)
                put("themeMode", safeSettings.themeMode)
                put("logoUrl", safeSettings.logoUrl)
                put("publicKasId", safeSettings.publicKasId)
                put("writeSecret", safeSettings.writeSecret)
                put("publicAutoSync", safeSettings.publicAutoSync)
                put("publicLastSyncedAt", safeSettings.publicLastSyncedAt)
                put("publicBaseUrl", safeSettings.publicBaseUrl)
            }
            prefs?.edit()?.putString("settings_data", json.toString())?.apply()
        } catch (e: Exception) {
            Log.e("KasLocalStore", "Error saving settings locally", e)
        }
        return safeSettings
    }

    fun loadLegacyTransactionsIfUnmigrated(): List<Transaction> {
        val migratedBy = prefs?.getString("legacy_migrated_by_uid", null)
        if (!migratedBy.isNullOrBlank()) return emptyList()
        return loadTransactionsFromKey("transactions_data")
    }

    fun loadLegacyAuditLogsIfUnmigrated(): List<AuditLog> {
        val migratedBy = prefs?.getString("legacy_migrated_by_uid", null)
        if (!migratedBy.isNullOrBlank()) return emptyList()
        return loadAuditLogsFromKey("audit_logs_data")
    }

    fun markLegacyMigrated(uid: String) {
        prefs?.edit()?.putString("legacy_migrated_by_uid", uid)?.apply()
    }

    fun loadTransactionsForGroup(groupId: String): List<Transaction> {
        if (groupId.isBlank()) return emptyList()
        return loadTransactionsFromKey("tx_cache_$groupId")
    }

    fun saveTransactionsForGroup(groupId: String, list: List<Transaction>) {
        if (groupId.isBlank()) return
        saveTransactionsToKey("tx_cache_$groupId", list)
    }

    fun loadAuditLogsForGroup(groupId: String): List<AuditLog> {
        if (groupId.isBlank()) return emptyList()
        return loadAuditLogsFromKey("audit_cache_$groupId")
    }

    fun saveAuditLogsForGroup(groupId: String, list: List<AuditLog>) {
        if (groupId.isBlank()) return
        saveAuditLogsToKey("audit_cache_$groupId", list)
    }

    fun getSelectedGroupId(uid: String): String? {
        return prefs?.getString("active_group_id_$uid", null)
    }

    fun setSelectedGroupId(uid: String, groupId: String) {
        prefs?.edit()?.putString("active_group_id_$uid", groupId)?.apply()
    }

    private fun loadTransactionsFromKey(key: String): List<Transaction> {
        val jsonStr = prefs?.getString(key, null) ?: return emptyList()
        return try {
            val array = JSONArray(jsonStr)
            val list = mutableListOf<Transaction>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val createdAtMillis = obj.optLong("createdAtMillis", 0L)
                val createdAt = if (createdAtMillis > 0L) Timestamp(Date(createdAtMillis)) else null
                list.add(
                    Transaction(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        userId = obj.optString("userId", "admin_local"),
                        groupId = obj.optString("groupId", ""),
                        createdByEmail = obj.optString("createdByEmail", ""),
                        createdByName = obj.optString("createdByName", ""),
                        type = obj.optString("type", "INCOME"),
                        title = obj.optString("title", ""),
                        amount = obj.optLong("amount", 0L),
                        category = obj.optString("category", "Umum"),
                        date = obj.optString("date", ""),
                        description = obj.optString("description", ""),
                        paymentMethod = obj.optString("paymentMethod", "Tunai"),
                        receiptUrl = obj.optString("receiptUrl", ""),
                        status = obj.optString("status", "ACTIVE"),
                        voidReason = obj.optString("voidReason", ""),
                        createdAt = createdAt
                    )
                )
            }
            list.sortedWith(
                compareByDescending<Transaction> { it.date }
                    .thenByDescending { it.createdAt?.toDate()?.time ?: 0L }
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveTransactionsToKey(key: String, list: List<Transaction>) {
        try {
            val array = JSONArray()
            for (tx in list) {
                val obj = JSONObject().apply {
                    put("id", tx.id)
                    put("userId", tx.userId)
                    put("groupId", tx.groupId)
                    put("createdByEmail", tx.createdByEmail)
                    put("createdByName", tx.createdByName)
                    put("type", tx.type)
                    put("title", tx.title)
                    put("amount", tx.amount)
                    put("category", tx.category)
                    put("date", tx.date)
                    put("description", tx.description)
                    put("paymentMethod", tx.paymentMethod)
                    put("receiptUrl", tx.receiptUrl)
                    put("status", tx.status)
                    put("voidReason", tx.voidReason)
                    put("createdAtMillis", tx.createdAt?.toDate()?.time ?: System.currentTimeMillis())
                }
                array.put(obj)
            }
            prefs?.edit()?.putString(key, array.toString())?.apply()
        } catch (e: Exception) {
            Log.e("KasLocalStore", "Error saving transactions", e)
        }
    }

    private fun loadAuditLogsFromKey(key: String): List<AuditLog> {
        val jsonStr = prefs?.getString(key, null) ?: return emptyList()
        return try {
            val array = JSONArray(jsonStr)
            val list = mutableListOf<AuditLog>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    AuditLog(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        userId = obj.optString("userId", "admin_local"),
                        groupId = obj.optString("groupId", ""),
                        actorEmail = obj.optString("actorEmail", ""),
                        actorName = obj.optString("actorName", ""),
                        transactionId = obj.optString("transactionId", ""),
                        action = obj.optString("action", "CREATE"),
                        details = obj.optString("details", ""),
                        reason = obj.optString("reason", "")
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveAuditLogsToKey(key: String, list: List<AuditLog>) {
        try {
            val array = JSONArray()
            for (log in list) {
                val obj = JSONObject().apply {
                    put("id", log.id)
                    put("userId", log.userId)
                    put("groupId", log.groupId)
                    put("actorEmail", log.actorEmail)
                    put("actorName", log.actorName)
                    put("transactionId", log.transactionId)
                    put("action", log.action)
                    put("details", log.details)
                    put("reason", log.reason)
                }
                array.put(obj)
            }
            prefs?.edit()?.putString(key, array.toString())?.apply()
        } catch (e: Exception) {
            Log.e("KasLocalStore", "Error saving audit logs", e)
        }
    }

    fun loadExportPreferencesLocal(): ExportPreferences {
        val jsonStr = prefs?.getString("export_customization_prefs", null) ?: return ExportPreferences()
        return try {
            val obj = JSONObject(jsonStr)
            ExportPreferences(
                showShareImage = obj.optBoolean("showShareImage", true),
                showSharePdf = obj.optBoolean("showSharePdf", true),
                showShareExcel = obj.optBoolean("showShareExcel", true),
                excelColumnMode = ExcelColumnMode.fromKey(obj.optString("excelColumnMode", "COMPLETE")),
                showShareDoc = obj.optBoolean("showShareDoc", true)
            ).ensureAtLeastOneActive()
        } catch (_: Exception) {
            ExportPreferences()
        }
    }

    fun saveExportPreferencesLocal(exportPrefs: ExportPreferences): ExportPreferences {
        val safePrefs = exportPrefs.ensureAtLeastOneActive()
        try {
            val obj = JSONObject().apply {
                put("showShareImage", safePrefs.showShareImage)
                put("showSharePdf", safePrefs.showSharePdf)
                put("showShareExcel", safePrefs.showShareExcel)
                put("excelColumnMode", safePrefs.excelColumnMode.key)
                put("showShareDoc", safePrefs.showShareDoc)
            }
            prefs?.edit()?.putString("export_customization_prefs", obj.toString())?.apply()
        } catch (e: Exception) {
            Log.e("KasLocalStore", "Error saving export preferences", e)
        }
        return safePrefs
    }

    fun getLastBackupTimestamp(): Long {
        return prefs?.getLong("last_google_drive_backup_time", 0L) ?: 0L
    }

    fun setLastBackupTimestamp(time: Long) {
        prefs?.edit()?.putLong("last_google_drive_backup_time", time)?.apply()
    }

    fun isAutoBackupEnabled(): Boolean {
        return prefs?.getBoolean("auto_backup_enabled", true) ?: true
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean("auto_backup_enabled", enabled)?.apply()
    }

    fun getLastAutoBackupTimestamp(): Long {
        return prefs?.getLong("last_auto_backup_time", 0L) ?: 0L
    }

    fun setLastAutoBackupTimestamp(time: Long) {
        prefs?.edit()?.putLong("last_auto_backup_time", time)?.apply()
    }
}
