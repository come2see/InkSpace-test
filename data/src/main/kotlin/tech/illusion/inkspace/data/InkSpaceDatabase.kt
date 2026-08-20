package tech.illusion.inkspace.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [BookEntity::class, ProgressEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class InkSpaceDatabase : RoomDatabase() {

    abstract fun bookDao(): BookDao
    abstract fun progressDao(): ProgressDao

    companion object {
        @Volatile private var instance: InkSpaceDatabase? = null

        fun get(context: Context): InkSpaceDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    InkSpaceDatabase::class.java,
                    "inkspace.db",
                ).build().also { instance = it }
            }
    }
}
