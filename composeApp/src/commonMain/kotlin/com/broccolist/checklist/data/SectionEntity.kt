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
)
