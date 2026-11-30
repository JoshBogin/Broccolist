package com.broccolist.di

import com.broccolist.checklist.data.ListRepository
import com.broccolist.checklist.data.LocalListRepository
import com.broccolist.checklist.data.SupabaseRepository
import com.broccolist.checklist.data.SupabaseRepositoryImpl
import com.broccolist.core.data.AuthApi
import com.broccolist.core.data.AuthApiImpl
import com.broccolist.core.data.GuestModeRepository
import com.broccolist.core.data.PersistedGuestModeRepository
import com.broccolist.core.data.SessionLoader
import com.broccolist.db.BroccolistDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.dsl.module

val dataModule = module {
    single<AuthApi> { AuthApiImpl(get()) }
    single { SessionLoader(get()) }

    // The SqlDriver itself is platform-specific; see `platformModule`.
    single { BroccolistDatabase(get()) }
    single { LocalListRepository(driver = get(), database = get()) }
    single<SupabaseRepository> { SupabaseRepositoryImpl(get()) }
    single<GuestModeRepository> { PersistedGuestModeRepository(get()) }
    single {
        ListRepository(
            local = get(),
            remote = get(),
            // App-lifetime: syncing carries on after the screen that made a
            // change has closed.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }
}
