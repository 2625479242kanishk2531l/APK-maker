package com.example.data.history

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Database(entities = [BuildHistoryEntity::class], version = 1, exportSchema = false)
abstract class Zip2ApkDatabase : RoomDatabase() {
  abstract fun buildHistoryDao(): BuildHistoryDao

  companion object {
    @Volatile private var instance: Zip2ApkDatabase? = null

    fun getInstance(context: Context): Zip2ApkDatabase {
      return instance
        ?: synchronized(this) {
          instance
            ?: Room.databaseBuilder(
                context.applicationContext,
                Zip2ApkDatabase::class.java,
                "zip2apk_history.db",
              )
              .build()
              .also { instance = it }
        }
    }
  }
}

class BuildHistoryRepository(private val dao: BuildHistoryDao) {
  val historyFlow: Flow<List<BuildHistoryEntity>> = dao.observeAll()

  suspend fun record(entry: BuildHistoryEntity): Long = dao.insert(entry)

  suspend fun deleteById(id: Long) = dao.deleteById(id)

  suspend fun clearAll() = dao.clearAll()
}
