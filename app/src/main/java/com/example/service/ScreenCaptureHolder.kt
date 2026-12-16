package com.example.service

import android.content.Intent

/**
 * يحتفظ مؤقتاً بتصريح MediaProjection الرسمي (بعد موافقة المستخدم)
 * لتمكين خدمة الروبوت من قراءة الشاشة تلقائياً واكتشاف أسئلة البرمجة.
 */
object ScreenCaptureHolder {
    var resultCode: Int? = null
    var resultData: Intent? = null

    val hasPermission: Boolean
        get() = resultCode != null && resultData != null

    fun setProjectionResult(code: Int, data: Intent?) {
        resultCode = code
        resultData = data
    }

    fun clear() {
        resultCode = null
        resultData = null
    }
}
