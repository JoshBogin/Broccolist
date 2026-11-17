package com.broccolist.checklist.domain

data class Section(
    val id: String = newId(),
    val section: GrocerySection,
    val items: List<SectionItem>?,
    val listId: String,
    /** Sort key within the list; see [Positioning]. */
    val position: Double = 0.0,
)

fun List<Section>.has(section: GrocerySection): Boolean {
    return this.any { it.section == section }
}
