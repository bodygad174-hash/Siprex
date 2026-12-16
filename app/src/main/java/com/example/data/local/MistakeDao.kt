package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MistakeDao {
    @Query("SELECT * FROM mistake_records ORDER BY timestamp DESC")
    fun getAllMistakes(): Flow<List<MistakeRecord>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMistake(record: MistakeRecord)

    @Query("DELETE FROM mistake_records WHERE id = :id")
    suspend fun deleteMistakeById(id: Long)

    @Query("DELETE FROM mistake_records")
    suspend fun clearAllMistakes()
}
