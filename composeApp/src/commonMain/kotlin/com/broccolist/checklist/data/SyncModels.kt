package com.broccolist.checklist.data

import kotlinx.serialization.json.JsonObject

/** The server tables that are mirrored on the device. */
enum class SyncTable(val tableName: String) {
    LISTS("lists"),
    SECTIONS("sections"),
    ITEMS("items");

    companion object {
        fun of(tableName: String): SyncTable = entries.first { it.tableName == tableName }
    }
}

enum class ChangeKind(val key: String) {
    /** A whole new row. Safe to send twice: the row's id is its identity. */
    UPSERT("upsert"),

    /** Only the columns that changed, so it can't undo someone else's edit to the others. */
    UPDATE("update");

    companion object {
        fun of(key: String): ChangeKind = entries.first { it.key == key }
    }
}

/** One change waiting in the outbox to be sent to the server. */
data class PendingChange(
    /** Position in the outbox; changes are sent in ascending order. */
    val seq: Long,
    val table: SyncTable,
    val rowId: String,
    val kind: ChangeKind,
    /** Column name → value, as sent. */
    val columns: JsonObject,
)

/** Rows the server reports as changed (or deleted: `deletedAt != null`) since a cursor. */
data class RemoteChanges(
    val lists: List<CheckListEntity> = emptyList(),
    val sections: List<SectionEntity> = emptyList(),
    val items: List<ItemEntity> = emptyList(),
) {
    /** Every `updated_at` in the batch. */
    val updatedAts: List<String>
        get() = lists.mapNotNull { it.updatedAt } +
            sections.mapNotNull { it.updatedAt } +
            items.mapNotNull { it.updatedAt }
}

/**
 * The server understood a change and refused it (bad data, a rule violation,
 * a row it won't let this user touch). Retrying won't help.
 */
class RejectedChangeException(message: String, cause: Throwable? = null) : Exception(message, cause)
