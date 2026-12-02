package com.example.unimarket.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        UserEntity::class,
        CategoryEntity::class,
        ProductEntity::class,
        MessageEntity::class,
        OrderEntity::class
    ],
    version = 8,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class UniMarketDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun categoryDao(): CategoryDao
    abstract fun productDao(): ProductDao
    abstract fun messageDao(): MessageDao
    abstract fun orderDao(): OrderDao

    companion object {
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN remoteId INTEGER")
                db.execSQL("CREATE UNIQUE INDEX index_messages_remoteId ON messages(remoteId)")
            }
        }

        @Volatile
        private var Instance: UniMarketDatabase? = null

        fun getDatabase(context: Context): UniMarketDatabase {
            return Instance ?: synchronized(this) {
                Instance ?: Room.databaseBuilder(context, UniMarketDatabase::class.java, "unimarket_database")
                    .addMigrations(MIGRATION_7_8)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { Instance = it }
            }
        }
    }
}
