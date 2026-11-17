package com.broccolist.di

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.broccolist.MainViewModel
import com.broccolist.db.BroccolistDatabase
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

actual val platformModule: Module
    get() = module {
        single<HttpClientEngine> { OkHttp.create() }
        single<SqlDriver> {
            AndroidSqliteDriver(BroccolistDatabase.Schema, androidContext(), DATABASE_NAME)
        }

        viewModelOf(::MainViewModel)
    }
