package com.broccolist.checklist.domain

data class CheckList(
    val id: String = newId(),
    val name: String,
    val createdAt: String? = null,
    val editedAt: String? = null,
    var sections: List<Section>,
    /** The owning account's id, or [GUEST_OWNER_ID]. */
    val userId: String,
)
