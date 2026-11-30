package com.broccolist.checklist.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SectionEntity(
    /** Client-generated UUID. */
    val id: String,
    val name: String,
    @SerialName("list_id")
    val listId: String,
    val position: Double? = null,
    /** Set by the server on every write; what delta sync orders by. */
    @SerialName("updated_at")
    val updatedAt: String? = null,
    /** Non-null once the row has been deleted (soft delete). */
    @SerialName("deleted_at")
    val deletedAt: String? = null,
)
