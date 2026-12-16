package com.example.service

import android.content.Intent

/**
 * يحتفظ بتصريح MediaProjection الرسمي داخل الذاكرة أثناء حياة العملية الحالية.
 * ملاحظة أمنية في Android: لا يمكن حفظ رمز MediaProjection أو استعادته بعد موت العملية،
 * لذلك إذا أُعيد تشغيل الخدمة دون تصريح نشط تبلغ الخدمة المستخدم بإعادة منح الإذن بوضوح.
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
