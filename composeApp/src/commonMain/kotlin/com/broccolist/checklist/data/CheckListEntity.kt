package com.broccolist.checklist.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CheckListEntity(
    /** Client-generated UUID. */
    val id: String,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("edited_at")
    val editedAt: String,
    val name: String,
    @SerialName("user_id")
    val userId: String,
    /** Set by the server on every write; what delta sync orders by. */
    @SerialName("updated_at")
    val updatedAt: String? = null,
    /** Non-null once the row has been deleted (soft delete). */
    @SerialName("deleted_at")
    val deletedAt: String? = null,
)
