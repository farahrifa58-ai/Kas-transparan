package com.example

import com.example.base.FirestoreEmulatorTestBase
import com.example.data.model.AppSettings
import com.example.data.model.Transaction
import com.example.data.repository.KasRepository
import com.example.data.model.ExcelColumnMode
import com.example.data.model.ExportPreferences
import com.example.data.model.KasMemberRole
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class KasRepositoryRuleTest : FirestoreEmulatorTestBase() {

    private suspend fun signInVerifiedTestUser(email: String): String {
        val uid = signInTestUser(email)
        withContext(Dispatchers.IO) {
            val url = URL("http://$EMULATOR_HOST:$AUTH_PORT/identitytoolkit.googleapis.com/v1/projects/$PROJECT_ID/accounts:update")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer owner")
                setRequestProperty("Content-Type", "application/json")
            }
            val payload = """{"localId":"$uid","emailVerified":true}"""
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            check(code in 200..299) { "Failed to verify emulator email for $uid: HTTP $code" }
        }
        auth.currentUser?.reload()?.await()
        auth.currentUser?.getIdToken(true)?.await()
        return uid
    }

    @Test
    fun addTransaction_authenticatedUser_success() = runBlocking {
        val uid = signInTestUser(ALICE_EMAIL)
        val repository = KasRepository(firestore)

        val transaction = Transaction(
            userId = uid,
            type = "INCOME",
            title = "Iuran Kas Bulanan",
            amount = 500000,
            category = "Iuran Warga",
            date = "2026-11-01",
            description = "Iuran blok A",
            paymentMethod = "Tunai"
        )

        val result = withTimeout(DEFAULT_TIMEOUT_MS) { repository.addTransaction(transaction) }
        assertTrue(result.isSuccess)
        val docId = result.getOrThrow()
        assertTrue(docId.isNotEmpty())

        // Verify transaction is observable
        val list = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeTransactions(uid).first()
        }
        assertTrue(list.any { it.title == "Iuran Kas Bulanan" })
    }

    @Test
    fun saveSettings_and_observeSettings_success() = runBlocking {
        val uid = signInTestUser(ALICE_EMAIL)
        val repository = KasRepository(firestore)

        val settings = AppSettings(
            userId = uid,
            groupName = "Kas RT 01 RW 05",
            adminName = "Budi Santoso",
            initialBalance = 1000000,
            currencyCode = "IDR",
            language = "id"
        )

        val saveResult = withTimeout(DEFAULT_TIMEOUT_MS) { repository.saveSettings(settings) }
        assertTrue(saveResult.isSuccess)

        val loaded = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeSettings(uid).first()
        }
        assertEquals("Kas RT 01 RW 05", loaded?.groupName)
    }

    @Test
    fun observeTransactions_unauthenticatedUser_failsWithPermissionDenied() = runBlocking {
        auth.signOut()
        val repository = KasRepository(firestore)

        var caughtException: Exception? = null
        try {
            withTimeout(DEFAULT_TIMEOUT_MS) {
                repository.observeTransactions("random_user_123").first()
            }
        } catch (e: Exception) {
            caughtException = e
        }
        assertNotNull(caughtException)
        val firestoreException = checkNotNull(caughtException?.unwrapFirestoreException()) {
            "Expected nested FirebaseFirestoreException, got $caughtException"
        }
        assertEquals(FirebaseFirestoreException.Code.PERMISSION_DENIED, firestoreException.code)
    }

    @Test
    fun addGroupMember_enforcesMaxFiveMembers_and_updatesGroup() = runBlocking {
        val uid = signInTestUser(ALICE_EMAIL)
        val repository = KasRepository(firestore)

        // Bootstrap Alice's group (member 1/5)
        val initResult = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.saveSettings(AppSettings(userId = uid, groupName = "Kas Bersama RT 03"))
        }
        assertTrue(initResult.isSuccess)

        // Add 4 more members (2 Admins + 2 Editors -> total 5/5)
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember("bendahara2@example.com", "Bendahara 2", KasMemberRole.ADMIN)
        }.isSuccess)
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember("editor1@example.com", "Editor 1", KasMemberRole.EDITOR)
        }.isSuccess)
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember("editor2@example.com", "Editor 2", KasMemberRole.EDITOR)
        }.isSuccess)
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember("editor3@example.com", "Editor 3", KasMemberRole.EDITOR)
        }.isSuccess)

        // 6th account must be rejected (max 5)
        val sixthResult = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember("sixth@example.com", "Keenam", KasMemberRole.EDITOR)
        }
        assertTrue(sixthResult.isFailure)

        // Remove 1 Editor -> back to 4/5
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.removeGroupMember("editor3@example.com")
        }.isSuccess)

        val group = withTimeout(DEFAULT_TIMEOUT_MS) { repository.observeActiveGroup().first() }
        assertEquals(4, group?.members?.size)
    }

    @Test
    fun adminAndEditor_accountSwitchPreservesTeamMembers() = runBlocking {
        val adminEmail = "admin_switch_${System.currentTimeMillis()}@example.com"
        val editorEmail = "editor_switch_${System.currentTimeMillis()}@example.com"

        val adminUid = signInVerifiedTestUser(adminEmail)
        val repository = KasRepository(firestore)

        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.saveSettings(AppSettings(userId = adminUid, groupName = "Kas Tim Switch", adminName = "Admin Switch"))
        }.isSuccess)
        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addGroupMember(editorEmail, "Editor Switch", KasMemberRole.EDITOR)
        }.isSuccess)

        val adminGroupBefore = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeActiveGroup().first { (it?.members?.size ?: 0) == 2 }
        }
        assertEquals(2, adminGroupBefore?.members?.size)

        // Switch from Admin -> Editor
        repository.clearActiveSession()
        auth.signOut()

        val editorUid = signInVerifiedTestUser(editorEmail)
        repository.observeTransactions(editorUid).first()
        val editorGroup = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeActiveGroup().first { it != null && it.members.size == 2 }
        }
        assertEquals("Kas Tim Switch", editorGroup?.groupName)
        assertEquals(2, editorGroup?.members?.size)
        assertTrue(editorGroup?.memberEmails?.contains(adminEmail) == true)
        assertTrue(editorGroup?.memberEmails?.contains(editorEmail) == true)

        // Switch back from Editor -> Admin (simulating ViewModelStore reuse + ensureSessionSynced)
        repository.clearActiveSession()
        auth.signOut()

        signInVerifiedTestUser(adminEmail)
        repository.ensureSessionSynced()
        val adminGroupAfter = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeActiveGroup().first { it != null && it.members.size == 2 }
        }
        assertNotNull(adminGroupAfter)
        assertEquals(2, adminGroupAfter?.members?.size)
        assertTrue(adminGroupAfter?.memberEmails?.contains(editorEmail) == true)
        assertTrue(adminGroupAfter?.adminEmails?.contains(adminEmail) == true)
    }

    @Test
    fun autoBackupAndRestore_persistsTransactionsAndExportPreferences() = runBlocking {
        val adminEmail = "backup_admin_${System.currentTimeMillis()}@example.com"
        val adminUid = signInVerifiedTestUser(adminEmail)
        val repository = KasRepository(firestore)

        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.saveSettings(
                AppSettings(
                    userId = adminUid,
                    groupName = "Kas Cadangan Otomatis",
                    adminName = "Bendahara Cadangan",
                    initialBalance = 750000L
                )
            )
        }.isSuccess)

        assertTrue(
            repository.saveExportPreferences(
                ExportPreferences(
                    showShareImage = true,
                    showSharePdf = true,
                    showShareExcel = true,
                    excelColumnMode = ExcelColumnMode.COMPACT,
                    showShareDoc = true
                )
            ).isSuccess
        )

        assertTrue(withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.addTransaction(
                Transaction(
                    userId = adminUid,
                    type = "INCOME",
                    title = "Donasi Warga",
                    amount = 250000L,
                    category = "Donasi",
                    date = "2026-12-01"
                )
            )
        }.isSuccess)

        val backupResult = withTimeout(DEFAULT_TIMEOUT_MS) { repository.performAutoBackupNow() }
        assertTrue(backupResult.isSuccess)
        assertTrue((backupResult.getOrNull() ?: 0L) > 0L)

        // Clear local session state and verify restoreFromAutoBackup recovers everything from server
        repository.clearActiveSession()
        val restoreResult = withTimeout(DEFAULT_TIMEOUT_MS) { repository.restoreFromAutoBackup() }
        assertTrue(restoreResult.isSuccess)
        assertEquals(1, restoreResult.getOrNull())

        val restoredGroup = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeActiveGroup().first { it != null }
        }
        assertEquals("Kas Cadangan Otomatis", restoredGroup?.groupName)
        assertEquals(750000L, restoredGroup?.initialBalance)
        assertEquals(ExcelColumnMode.COMPACT, restoredGroup?.toExportPreferences()?.excelColumnMode)

        val restoredTxs = withTimeout(DEFAULT_TIMEOUT_MS) {
            repository.observeTransactions(adminUid).first { it.isNotEmpty() }
        }
        assertTrue(restoredTxs.any { it.title == "Donasi Warga" && it.amount == 250000L })
    }

    private companion object {
        const val ALICE_EMAIL = "alice@example.com"
        const val DEFAULT_TIMEOUT_MS = 10000L
    }
}
