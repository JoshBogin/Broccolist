package com.broccolist.checklist.presentation.components

import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem

/*
 * Stable identity for checklist rows. Used as the LazyColumn key, the
 * drag-and-drop key, and the "currently swiped row" tracker.
 *
 * Ids are client-generated UUIDs that never change, so the id is the key. The
 * prefix tells a section's rows from an item's ("add:section:…" is the
 * add-item field under a section).
 */

internal val Section.rowKey: String
    get() = "section:$id"

internal val SectionItem.rowKey: String
    get() = "item:$id"
