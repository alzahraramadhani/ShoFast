package com.shofast.app.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        QueueEntity::class,
        ProductEntity::class,
        DeviceSettingsEntity::class,
        LogEntity::class,
        PendingSyncEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(RoomConverters::class)
abstract class ShoFastDatabase : RoomDatabase() {
    abstract fun queueDao(): QueueDao
    abstract fun deviceSettingsDao(): DeviceSettingsDao
    abstract fun logDao(): LogDao
    abstract fun pendingSyncDao(): PendingSyncDao

    companion object {
        const val DATABASE_NAME = "shofast_offline.db"
    }
}
