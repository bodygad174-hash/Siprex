package com.example.service

import android.content.Intent

/**
 * حالة موافقة MediaProjection في العملية الحالية (Android 14+ يُعامل الرمز كأحادي الاستخدام).
 */
enum class CaptureConsentState {
    MISSING,   // لا توجد موافقة بعد
    AVAILABLE, // تم الحصول على موافقة حديثة لم تُستهلك بعد
    CONSUMED,  // تم استهلاك الرمز مسبقاً ويلزم طلب موافقة جديدة لإعادة التشغيل
    REVOKED    // تم إلغاء أو إيقاف مشاركة الشاشة من النظام/المستخدم
}

/**
 * حالة دورة حياة التقاط الشاشة الفعلية بشكل منفصل عن إعدادات التطبيق.
 */
enum class CapturePipelineStatus {
    IDLE,                    // متوقف ولم يبدأ بعد
    CONSENT_REQUIRED,        // يلزم منح موافقة قراءة الشاشة
    INITIALIZING,            // جارٍ تهيئة MediaProjection وVirtualDisplay
    PROJECTION_ACTIVE,       // تم إنشاء MediaProjection وVirtualDisplay وبانتظار أول إطار
    ACTIVE_RECEIVING_FRAMES, // تم استلام إطارات فعلية وحلقة المراقبة تعمل
    FAILED_INIT,             // فشل إنشاء MediaProjection أو VirtualDisplay
    FAILED_NO_FRAMES,        // نجح الإنشاء لكن لم تصل أي إطارات ضمن المهلة
    STOPPED                  // توقفت المشاركة يدوياً أو من النظام أو بعد انتهاء الجلسة
}

/**
 * يحتفظ بتصريح MediaProjection الرسمي داخل الذاكرة أثناء حياة العملية الحالية فقط.
 * ملاحظة أمنية في Android 14+: لا يمكن حفظ رمز MediaProjection أو إعادة استخدامه بعد استهلاكه أو موت العملية.
 */
object ScreenCaptureHolder {
    @Volatile
    var resultCode: Int? = null
        private set

    @Volatile
    var resultData: Intent? = null
        private set

    @Volatile
    var consentState: CaptureConsentState = CaptureConsentState.MISSING
        private set

    @Volatile
    var pipelineStatus: CapturePipelineStatus = CapturePipelineStatus.IDLE
        private set

    @Volatile
    var isConsentRequestInFlight: Boolean = false

    @Volatile
    var lastErrorMessage: String? = null
        private set

    val hasUsableConsent: Boolean
        get() = consentState == CaptureConsentState.AVAILABLE && resultCode != null && resultData != null

    /**
     * متوافق مع الاستدعاءات السابقة: يشير فقط إلى توفر رمز موافقة صالح لم يُستهلك بعد في العملية الحالية.
     */
    val hasPermission: Boolean
        get() = hasUsableConsent

    fun setProjectionResult(code: Int, data: Intent?) {
        isConsentRequestInFlight = false
        if (data != null) {
            resultCode = code
            resultData = data
            consentState = CaptureConsentState.AVAILABLE
            lastErrorMessage = null
        } else {
            resultCode = null
            resultData = null
            consentState = CaptureConsentState.MISSING
        }
    }

    /**
     * استهلاك رمز الموافقة مرة واحدة فقط احترامًا لقيود Android 14+.
     */
    fun consumeProjectionResult(): Pair<Int, Intent>? {
        val code = resultCode
        val data = resultData
        if (consentState != CaptureConsentState.AVAILABLE || code == null || data == null) {
            return null
        }
        consentState = CaptureConsentState.CONSUMED
        resultCode = null
        resultData = null
        return code to data
    }

    fun markConsumed() {
        resultCode = null
        resultData = null
        consentState = CaptureConsentState.CONSUMED
    }

    fun markRevoked(errorMessage: String? = null) {
        resultCode = null
        resultData = null
        consentState = CaptureConsentState.REVOKED
        pipelineStatus = CapturePipelineStatus.STOPPED
        lastErrorMessage = errorMessage
    }

    fun updatePipelineStatus(status: CapturePipelineStatus, errorMessage: String? = null) {
        pipelineStatus = status
        lastErrorMessage = errorMessage
    }

    fun clear() {
        resultCode = null
        resultData = null
        consentState = CaptureConsentState.MISSING
        pipelineStatus = CapturePipelineStatus.IDLE
        isConsentRequestInFlight = false
        lastErrorMessage = null
    }
}
