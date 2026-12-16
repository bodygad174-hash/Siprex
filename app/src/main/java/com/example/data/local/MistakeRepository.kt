package com.example.data.local

import kotlinx.coroutines.flow.Flow

class MistakeRepository(private val mistakeDao: MistakeDao) {
    val allMistakes: Flow<List<MistakeRecord>> = mistakeDao.getAllMistakes()

    suspend fun saveMistake(record: MistakeRecord) {
        mistakeDao.insertMistake(record)
    }

    suspend fun deleteMistake(id: Long) {
        mistakeDao.deleteMistakeById(id)
    }

    suspend fun clearAll() {
        mistakeDao.clearAllMistakes()
    }
}
