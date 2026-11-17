package com.broccolist.checklist.domain

data class SectionItem(
    val id: String = newId(),
    val name: String,
    val isChecked: Boolean,
    /** Null only for a draft that hasn't been added to a section yet. */
    val sectionId: String? = null,
    /** Sort key within the section; see [Positioning]. */
    val position: Double = 0.0,
)
