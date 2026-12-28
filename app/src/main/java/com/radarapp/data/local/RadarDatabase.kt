package com.radarapp.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RadarEntity::class, DbMetadataEntity::class],
    version = 1,
    exportSchema = true
)
abstract class RadarDatabase : RoomDatabase() {
    abstract fun radarDao(): RadarDao

    companion object {
        @Volatile
        private var instance: RadarDatabase? = null

        fun getInstance(context: Context): RadarDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    RadarDatabase::class.java,
                    "radar_app.db"
                ).build().also { instance = it }
            }
        }
    }
}
