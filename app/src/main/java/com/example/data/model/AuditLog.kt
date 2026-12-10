package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class AuditLog(
    @DocumentId val id: String = "",
    val userId: String = "",
    val groupId: String = "",
    val actorEmail: String = "",
    val actorName: String = "",
    val memberUids: List<String> = emptyList(),
    val memberEmails: List<String> = emptyList(),
    val transactionId: String = "",
    val action: String = "CREATE", // "CREATE", "UPDATE", "VOID"
    val details: String = "",
    val reason: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
)
