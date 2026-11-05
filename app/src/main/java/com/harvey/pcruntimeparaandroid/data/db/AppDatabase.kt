package com.harvey.pcruntimeparaandroid.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Conversores de tipos usados por las entidades de Room. */
class DbConverters {
    @TypeConverter
    fun fromOnlineStatus(value: OnlineStatus): String = value.name

    @TypeConverter
    fun toOnlineStatus(value: String?): OnlineStatus =
        value?.let { runCatching { OnlineStatus.valueOf(it) }.getOrNull() } ?: OnlineStatus.UNKNOWN
}

@Database(
    entities = [
        GameEntity::class,
        GameProfileEntity::class,
        EngineVersionEntity::class,
        ControlProfileEntity::class,
        CompatibilityReportEntity::class,
    ],
    version = 8,
    exportSchema = false
)
@TypeConverters(DbConverters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun gameDao(): GameDao
    abstract fun gameProfileDao(): GameProfileDao
    abstract fun engineVersionDao(): EngineVersionDao
    abstract fun controlProfileDao(): ControlProfileDao
    abstract fun compatibilityDao(): CompatibilityDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /** v8: ejecutable elegido a mano, estado online y notas de red. */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE games ADD COLUMN customExecutable INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE games ADD COLUMN onlineStatus TEXT NOT NULL DEFAULT 'UNKNOWN'")
                db.execSQL("ALTER TABLE games ADD COLUMN networkNotes TEXT")
            }
        }

        fun getInstance(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "pc_runtime.db"
                )
                    .addMigrations(MIGRATION_7_8)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
