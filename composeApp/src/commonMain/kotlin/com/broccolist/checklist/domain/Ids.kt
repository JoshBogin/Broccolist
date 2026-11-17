package com.broccolist.checklist.domain

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A fresh id for a list, section or item. Ids are UUIDs generated on the
 * device, so a row has its final identity the moment it is created — before
 * (or without ever) reaching the server.
 */
@OptIn(ExperimentalUuidApi::class)
fun newId(): String = Uuid.random().toString()

/** Owner of every list created without an account. */
const val GUEST_OWNER_ID = "guest"
