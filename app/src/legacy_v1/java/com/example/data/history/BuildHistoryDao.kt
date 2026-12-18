package com.example.data.history

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface BuildHistoryDao {
  @Query("SELECT * FROM build_history ORDER BY timestampMs DESC")
  fun observeAll(): Flow<List<BuildHistoryEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(entry: BuildHistoryEntity): Long

  @Query("DELETE FROM build_history WHERE id = :id")
  suspend fun deleteById(id: Long)

  @Query("DELETE FROM build_history")
  suspend fun clearAll()
}
