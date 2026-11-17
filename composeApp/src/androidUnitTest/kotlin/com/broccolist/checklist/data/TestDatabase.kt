package com.broccolist.checklist.data

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.broccolist.db.BroccolistDatabase
import kotlinx.coroutines.CoroutineDispatcher

/** A fresh in-memory database with the app's schema. */
internal fun testDriver(): SqlDriver =
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { BroccolistDatabase.Schema.create(it) }

/** A [LocalListRepository] on [driver] whose clock ticks once per call: "t001", "t002", … */
internal fun testLocalRepository(
    driver: SqlDriver,
    dispatcher: CoroutineDispatcher,
): LocalListRepository {
    var tick = 0
    return LocalListRepository(
        driver = driver,
        database = BroccolistDatabase(driver),
        dispatcher = dispatcher,
        now = { "t" + (++tick).toString().padStart(3, '0') },
    )
}
