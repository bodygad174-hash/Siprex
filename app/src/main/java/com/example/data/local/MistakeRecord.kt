package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * سجل خطأ محفوظ محلياً داخل قاعدة بيانات Room عند تأكيد إجابة غير صحيحة.
 */
@Entity(tableName = "mistake_records")
data class MistakeRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val questionId: Int,
    val category: String,
    val questionText: String,
    val selectedOptionNumber: Int,
    val selectedOptionText: String,
    val correctOptionNumber: Int,
    val correctOptionText: String,
    val explanation: String,
    val timestamp: Long = System.currentTimeMillis()
)
