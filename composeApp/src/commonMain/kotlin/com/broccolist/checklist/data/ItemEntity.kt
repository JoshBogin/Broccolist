package com.broccolist.checklist.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ItemEntity(
    /** Client-generated UUID. */
    val id: String,
    val name: String,
    @SerialName("is_checked")
    val isChecked: Boolean,
    @SerialName("section_id")
    val sectionId: String,
    val position: Double? = null,
)
