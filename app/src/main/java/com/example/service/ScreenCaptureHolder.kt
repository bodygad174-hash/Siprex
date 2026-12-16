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
 * جميع القراءات والانتقالات محمية بقفل داخلي واحد (lock) بدون استدعاءات خارجية لمنع سباق الخيوط (Race Condition)
 * والالتزام الصارم بقاعدة الاستخدام الواحد لرمز Android 14+.
 */
object ScreenCaptureHolder {
    private val lock = Any()

    private var _resultCode: Int? = null
    private var _resultData: Intent? = null
    private var _consentState: CaptureConsentState = CaptureConsentState.MISSING
    private var _pipelineStatus: CapturePipelineStatus = CapturePipelineStatus.IDLE
    private var _isConsentRequestInFlight: Boolean = false
    private var _lastErrorMessage: String? = null

    val resultCode: Int?
        get() = synchronized(lock) { _resultCode }

    val resultData: Intent?
        get() = synchronized(lock) { _resultData }

    val consentState: CaptureConsentState
        get() = synchronized(lock) { _consentState }

    val pipelineStatus: CapturePipelineStatus
        get() = synchronized(lock) { _pipelineStatus }

    var isConsentRequestInFlight: Boolean
        get() = synchronized(lock) { _isConsentRequestInFlight }
        set(value) = synchronized(lock) { _isConsentRequestInFlight = value }

    val lastErrorMessage: String?
        get() = synchronized(lock) { _lastErrorMessage }

    val hasUsableConsent: Boolean
        get() = synchronized(lock) {
            _consentState == CaptureConsentState.AVAILABLE && _resultCode != null && _resultData != null
        }

    /**
     * متوافق مع الاستدعاءات السابقة: يشير فقط إلى توفر رمز موافقة صالح لم يُستهلك بعد في العملية الحالية.
     */
    val hasPermission: Boolean
        get() = hasUsableConsent

    /**
     * يحجز إطلاق نافذة موافقة النظام بشكل ذرّي لمنع فتح أكثر من نافذة موافقة عند الضغط السريع المتكرر.
     */
    fun tryBeginConsentRequest(): Boolean = synchronized(lock) {
        if (_isConsentRequestInFlight) {
            false
        } else {
            _isConsentRequestInFlight = true
            true
        }
    }

    fun setProjectionResult(code: Int, data: Intent?) = synchronized(lock) {
        _isConsentRequestInFlight = false
        if (data != null) {
            _resultCode = code
            _resultData = data
            _consentState = CaptureConsentState.AVAILABLE
            _lastErrorMessage = null
        } else {
            _resultCode = null
            _resultData = null
            _consentState = CaptureConsentState.MISSING
        }
    }

    /**
     * استهلاك ذرّي (Atomic) لرمز الموافقة مرة واحدة فقط:
     * يضمن ألا يحصل أكثر من خيط واحد على نفس رمز MediaProjection حتى عند التشغيل المتزامن.
     */
    fun consumeProjectionResult(): Pair<Int, Intent>? = synchronized(lock) {
        val code = _resultCode
        val data = _resultData
        if (_consentState != CaptureConsentState.AVAILABLE || code == null || data == null) {
            return null
        }
        _consentState = CaptureConsentState.CONSUMED
        _resultCode = null
        _resultData = null
        code to data
    }

    fun markConsumed() = synchronized(lock) {
        _resultCode = null
        _resultData = null
        _consentState = CaptureConsentState.CONSUMED
    }

    fun markRevoked(errorMessage: String? = null) = synchronized(lock) {
        _resultCode = null
        _resultData = null
        _consentState = CaptureConsentState.REVOKED
        _pipelineStatus = CapturePipelineStatus.STOPPED
        _lastErrorMessage = errorMessage
    }

    fun updatePipelineStatus(status: CapturePipelineStatus, errorMessage: String? = null) = synchronized(lock) {
        _pipelineStatus = status
        _lastErrorMessage = errorMessage
    }

    fun clear() = synchronized(lock) {
        _resultCode = null
        _resultData = null
        _consentState = CaptureConsentState.MISSING
        _pipelineStatus = CapturePipelineStatus.IDLE
        _isConsentRequestInFlight = false
        _lastErrorMessage = null
    }
}
