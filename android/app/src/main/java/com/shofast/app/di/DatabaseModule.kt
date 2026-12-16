package com.shofast.app.di

import android.content.Context
import androidx.room.Room
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.LogDao
import com.shofast.app.data.local.PendingSyncDao
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.SharedPrefsDeviceDirectoryStore
import com.shofast.app.data.local.ShoFastDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideShoFastDatabase(@ApplicationContext context: Context): ShoFastDatabase =
        Room.databaseBuilder(
            context,
            ShoFastDatabase::class.java,
            ShoFastDatabase.DATABASE_NAME,
        ).build()

    @Provides
    fun provideQueueDao(db: ShoFastDatabase): QueueDao = db.queueDao()

    @Provides
    fun provideDeviceSettingsDao(db: ShoFastDatabase): DeviceSettingsDao = db.deviceSettingsDao()

    @Provides
    fun provideLogDao(db: ShoFastDatabase): LogDao = db.logDao()

    @Provides
    fun providePendingSyncDao(db: ShoFastDatabase): PendingSyncDao = db.pendingSyncDao()

    @Provides
    @Singleton
    fun provideDeviceDirectoryCache(
        @ApplicationContext context: Context,
        json: Json,
    ): DeviceDirectoryCache {
        val prefs = context.getSharedPreferences(
            DeviceDirectoryCache.PREFS_FILE_NAME,
            Context.MODE_PRIVATE,
        )
        return DeviceDirectoryCache(
            store = SharedPrefsDeviceDirectoryStore(prefs),
            json = json,
        )
    }
}
