package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GrocerySection
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.query.PostgrestRequestBuilder
import kotlinx.datetime.Clock

class SupabaseRepositoryImpl(
    private val client: SupabaseClient
) : SupabaseRepository {
    override suspend fun getListsForUser(userId: String): List<CheckList> {
        val listEntities = client.from("lists").select {
            filter { CheckListEntity::userId eq userId }
        }.decodeList<CheckListEntity>()
        return withSectionsAndItems(listEntities)
    }

    override suspend fun getListById(listId: String): CheckList? {
        val listEntities = client.from("lists").select {
            filter { CheckListEntity::id eq listId }
        }.decodeList<CheckListEntity>()
        return withSectionsAndItems(listEntities).firstOrNull()
    }

    /**
     * Two bulk queries (sections, then items) for however many lists there
     * are, rather than one per list / section.
     */
    private suspend fun withSectionsAndItems(listEntities: List<CheckListEntity>): List<CheckList> {
        val listIds = listEntities.map { it.id }
        if (listIds.isEmpty()) return emptyList()

        val sectionEntities = client.from("sections").select {
            filter { SectionEntity::listId isIn listIds }
            byPosition()
        }.decodeList<SectionEntity>()

        val sectionIds = sectionEntities.map { it.id }
        val itemsBySection = if (sectionIds.isEmpty()) {
            emptyMap()
        } else {
            client.from("items").select {
                filter { ItemEntity::sectionId isIn sectionIds }
                byPosition()
            }.decodeList<ItemEntity>().groupBy { it.sectionId }
        }

        val sectionsByList = sectionEntities.groupBy { it.listId }.mapValues { (_, entities) ->
            entities.map { entity ->
                Section(
                    id = entity.id,
                    section = GrocerySection.fromString(entity.name),
                    items = itemsBySection[entity.id].orEmpty().map { it.toDomain() },
                    listId = entity.listId,
                    position = entity.position ?: 0.0,
                )
            }
        }

        return listEntities.map { entity ->
            CheckList(
                id = entity.id,
                name = entity.name,
                createdAt = entity.createdAt,
                editedAt = entity.editedAt,
                sections = sectionsByList[entity.id].orEmpty(),
                userId = entity.userId,
            )
        }
    }

    private fun ItemEntity.toDomain() = SectionItem(
        id = id,
        name = name,
        isChecked = isChecked,
        sectionId = sectionId,
        position = position ?: 0.0,
    )

    /** Display order: by position, with id as a stable tie-break. */
    private fun PostgrestRequestBuilder.byPosition() {
        order("position", Order.ASCENDING)
        order("id", Order.ASCENDING)
    }

    override suspend fun upsertList(list: CheckList) {
        val now = Clock.System.now().toString()
        client.from("lists").upsert(
            CheckListEntity(
                id = list.id,
                createdAt = list.createdAt ?: now,
                editedAt = list.editedAt ?: now,
                name = list.name,
                userId = list.userId,
            )
        )
    }

    override suspend fun renameList(listId: String, name: String, editedAt: String) {
        client.from("lists").update(
            {
                CheckListEntity::name setTo name
                // Stamped by the client so "recently edited" ordering reflects
                // the rename. A server trigger takes this over with delta sync.
                CheckListEntity::editedAt setTo editedAt
            }
        ) {
            filter { CheckListEntity::id eq listId }
        }
    }

    override suspend fun deleteList(listId: String) {
        client.from("lists").delete {
            filter { CheckListEntity::id eq listId }
        }
    }

    override suspend fun upsertSection(section: Section) {
        client.from("sections").upsert(
            SectionEntity(
                id = section.id,
                name = section.section.displayName,
                listId = section.listId,
                position = section.position,
            )
        )
    }

    override suspend fun renameSection(sectionId: String, name: String) {
        client.from("sections").update(
            {
                SectionEntity::name setTo name
            }
        ) {
            filter { SectionEntity::id eq sectionId }
        }
    }

    override suspend fun deleteSection(sectionId: String) {
        client.from("sections").delete {
            filter { SectionEntity::id eq sectionId }
        }
    }

    override suspend fun upsertItem(item: SectionItem) {
        val sectionId = requireNotNull(item.sectionId) { "Item ${item.id} has no section" }
        client.from("items").upsert(
            ItemEntity(
                id = item.id,
                name = item.name,
                isChecked = item.isChecked,
                sectionId = sectionId,
                position = item.position,
            )
        )
    }

    override suspend fun updateItem(item: SectionItem) {
        // Only the columns this edit owns, so it can't undo a concurrent move.
        client.from("items").update(
            {
                ItemEntity::name setTo item.name
                ItemEntity::isChecked setTo item.isChecked
            }
        ) {
            filter { ItemEntity::id eq item.id }
        }
    }

    override suspend fun deleteItem(itemId: String) {
        client.from("items").delete {
            filter { ItemEntity::id eq itemId }
        }
    }

    override suspend fun moveItem(itemId: String, sectionId: String, position: Double) {
        client.from("items").update(
            {
                ItemEntity::sectionId setTo sectionId
                ItemEntity::position setTo position
            }
        ) {
            filter { ItemEntity::id eq itemId }
        }
    }

    override suspend fun moveSection(sectionId: String, position: Double) {
        client.from("sections").update(
            {
                SectionEntity::position setTo position
            }
        ) {
            filter { SectionEntity::id eq sectionId }
        }
    }
}
