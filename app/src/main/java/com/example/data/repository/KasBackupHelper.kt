package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.data.model.AppSettings
import com.example.data.model.AuditLog
import com.example.data.model.ExcelColumnMode
import com.example.data.model.ExportPreferences
import com.example.data.model.PublicKasHelper
import com.example.data.model.Transaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal object KasBackupHelper {

    data class RestoredBackupPayload(
        val settings: AppSettings?,
        val transactions: List<Transaction>?,
        val auditLogs: List<AuditLog>?,
        val exportPreferences: ExportPreferences?
    )

    fun exportBackupJson(
        settings: AppSettings,
        transactions: List<Transaction>,
        auditLogs: List<AuditLog>,
        exportPrefs: ExportPreferences
    ): String {
        val root = JSONObject()
        root.put("app", "Kas Transparan")
        root.put("version", 3)
        root.put("timestamp", System.currentTimeMillis())

        val settingsObj = JSONObject().apply {
            put("userId", settings.userId)
            put("groupName", settings.groupName)
            put("adminName", settings.adminName)
            put("description", settings.description)
            put("initialBalance", settings.initialBalance)
            put("currencyCode", settings.currencyCode)
            put("language", settings.language)
            put("themeMode", settings.themeMode)
            put("logoUrl", settings.logoUrl)
            put("publicKasId", settings.publicKasId)
            put("writeSecret", settings.writeSecret)
            put("publicAutoSync", settings.publicAutoSync)
            put("publicLastSyncedAt", settings.publicLastSyncedAt)
            put("publicBaseUrl", settings.publicBaseUrl)
        }
        root.put("settings", settingsObj)

        val txArray = JSONArray()
        for (tx in transactions) {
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
            }
            txArray.put(obj)
        }
        root.put("transactions", txArray)

        val auditArray = JSONArray()
        for (log in auditLogs) {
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
            auditArray.put(obj)
        }
        root.put("auditLogs", auditArray)

        val exportPrefsObj = JSONObject().apply {
            put("showShareImage", exportPrefs.showShareImage)
            put("showSharePdf", exportPrefs.showSharePdf)
            put("showShareExcel", exportPrefs.showShareExcel)
            put("excelColumnMode", exportPrefs.excelColumnMode.key)
            put("showShareDoc", exportPrefs.showShareDoc)
        }
        root.put("exportPreferences", exportPrefsObj)

        return root.toString(2)
    }

    fun createBackupFile(
        context: Context,
        jsonContent: String
    ): File? {
        return try {
            val dir = File(context.cacheDir, "backups").apply { mkdirs() }
            val timeStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val file = File(dir, "backup_kas_transparan_$timeStr.json")
            file.writeText(jsonContent)
            file
        } catch (e: Exception) {
            Log.e("KasBackupHelper", "Failed to create backup file", e)
            null
        }
    }

    fun parseBackupJson(
        jsonString: String,
        fallbackPublicId: String,
        fallbackWriteSecret: String
    ): RestoredBackupPayload {
        val root = JSONObject(jsonString)

        val restoredSettings = if (root.has("settings")) {
            val sObj = root.getJSONObject("settings")
            val backupPublicId = sObj.optString("publicKasId", "")
            val backupWriteSecret = sObj.optString("writeSecret", "")
            AppSettings(
                userId = sObj.optString("userId", "admin_local"),
                groupName = sObj.optString("groupName", "Kelompok Kas"),
                adminName = sObj.optString("adminName", "Admin Kas"),
                description = sObj.optString("description", ""),
                initialBalance = sObj.optLong("initialBalance", 0L),
                currencyCode = sObj.optString("currencyCode", "IDR"),
                language = sObj.optString("language", "id"),
                themeMode = sObj.optString("themeMode", "LIGHT"),
                logoUrl = sObj.optString("logoUrl", ""),
                publicKasId = if (PublicKasHelper.isValidPublicKasId(backupPublicId)) backupPublicId else fallbackPublicId,
                writeSecret = if (PublicKasHelper.isValidWriteSecret(backupWriteSecret)) backupWriteSecret else fallbackWriteSecret,
                publicAutoSync = sObj.optBoolean("publicAutoSync", true),
                publicLastSyncedAt = sObj.optLong("publicLastSyncedAt", 0L),
                publicBaseUrl = PublicKasHelper.sanitizePublicBaseUrl(
                    sObj.optString("publicBaseUrl", AppSettings.PUBLIC_WEB_BASE_URL)
                )
            )
        } else null

        val restoredTransactions = if (root.has("transactions")) {
            val txArray = root.getJSONArray("transactions")
            val list = mutableListOf<Transaction>()
            for (i in 0 until txArray.length()) {
                val obj = txArray.getJSONObject(i)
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
                        voidReason = obj.optString("voidReason", "")
                    )
                )
            }
            list.sortedByDescending { it.date }
        } else null

        val restoredLogs = if (root.has("auditLogs")) {
            val logArray = root.getJSONArray("auditLogs")
            val list = mutableListOf<AuditLog>()
            for (i in 0 until logArray.length()) {
                val obj = logArray.getJSONObject(i)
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
        } else null

        val restoredExportPrefs = if (root.has("exportPreferences")) {
            val epObj = root.getJSONObject("exportPreferences")
            ExportPreferences(
                showShareImage = epObj.optBoolean("showShareImage", true),
                showSharePdf = epObj.optBoolean("showSharePdf", true),
                showShareExcel = epObj.optBoolean("showShareExcel", true),
                excelColumnMode = ExcelColumnMode.fromKey(epObj.optString("excelColumnMode", "COMPLETE")),
                showShareDoc = epObj.optBoolean("showShareDoc", true)
            ).ensureAtLeastOneActive()
        } else null

        return RestoredBackupPayload(
            settings = restoredSettings,
            transactions = restoredTransactions,
            auditLogs = restoredLogs,
            exportPreferences = restoredExportPrefs
        )
    }
}
