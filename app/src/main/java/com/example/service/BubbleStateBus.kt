package com.example.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * حالة الاتصال والمعالجة المصغّرة داخل النظام.
 */
enum class BubbleConnectionStatus {
    IDLE,    // يراقب الشاشة في الخلفية
    SYNCING, // جارٍ تحليل السؤال المرئي على الشاشة
    READY    // الإجابة جاهزة
}

/**
 * وضع عرض الفقاعة العائمة (خطوتان فقط + إخفاء افتراضي تام).
 */
enum class BubbleDisplayMode {
    HIDDEN,        // مخفية تماماً (GONE)
    CAPTURE_FLASH, // وميض أيقونة الروبوت الدائرية فقط (~0.9 ثانية) عند التقاط سؤال جديد
    ANSWER,        // كبسولة النتيجة المختصرة فقط (أو نسخ مباشر للإدخال اليدوي)
    WRONG_ALERT    // تنبيه مدمج فقط عند اختيار أو كتابة إجابة خاطئة
}

/**
 * إجابة مرتبة لسؤال مكتشف تلقائياً على الشاشة.
 */
data class OrderedBubbleAnswer(
    val number: Int,
    val shortText: String,
    val codeSnippet: String? = null,
    val isManualInput: Boolean = false,
    val copyValue: String? = null
)

/**
 * حالة الفقاعة العائمة المشتركة بين الشاشة الرئيسية وخدمة الروبوت الجانبية.
 */
data class BubbleState(
    val isServiceRunning: Boolean = false,
    val isAutoWatchActive: Boolean = false,
    val displayMode: BubbleDisplayMode = BubbleDisplayMode.HIDDEN,
    val isQuestionVisible: Boolean = false,
    val isExpanded: Boolean = true,
    val isDarkTheme: Boolean = true,
    val orderedAnswers: List<OrderedBubbleAnswer> = emptyList(),
    val currentAnswerIndex: Int = 0,
    val shortAnswerText: String = "",
    val shortAnswerCode: String? = null,
    val isManualInputMode: Boolean = false,
    val copyPayload: String = "",
    val isPreviewVisibleInApp: Boolean = false,
    val connectionStatus: BubbleConnectionStatus = BubbleConnectionStatus.IDLE,
    val lastStatusMessage: String = "جاهز للتشغيل",
    val framesCapturedCount: Int = 0,
    val sessionDurationHours: Int = 24,
    val sessionEndsAtMillis: Long? = null,
    val updateTick: Int = 0
) {
    val hasMoreAnswers: Boolean
        get() = orderedAnswers.size > 1 && currentAnswerIndex < orderedAnswers.lastIndex

    val progressBadge: String?
        get() = if (orderedAnswers.size > 1) {
            "س${currentAnswerIndex + 1}/${orderedAnswers.size}"
        } else if (orderedAnswers.size == 1) {
            "س${orderedAnswers.first().number}"
        } else {
            null
        }
}

object BubbleStateBus {
    private val _state = MutableStateFlow(BubbleState())
    val state: StateFlow<BubbleState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun initFromPrefs(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val savedDark = SessionPreferences.loadDarkTheme(ctx)
        val savedHours = SessionPreferences.loadSessionDurationHours(ctx)
        val savedEndsAt = SessionPreferences.loadActiveSessionEndsAtMillis(ctx)
        val savedMonitoring = SessionPreferences.loadMonitoringActive(ctx) && savedEndsAt != null
        _state.update {
            it.copy(
                isDarkTheme = savedDark,
                sessionDurationHours = savedHours,
                sessionEndsAtMillis = savedEndsAt ?: it.sessionEndsAtMillis,
                isAutoWatchActive = if (it.isServiceRunning) it.isAutoWatchActive else savedMonitoring
            )
        }
    }

    fun setServiceRunning(running: Boolean) {
        appContext?.let { ctx ->
            SessionPreferences.saveMonitoringActive(ctx, running && _state.value.isAutoWatchActive)
            if (!running) {
                SessionPreferences.saveSessionEndsAtMillis(ctx, null)
            }
        }
        _state.update {
            it.copy(
                isServiceRunning = running,
                isAutoWatchActive = if (!running) false else it.isAutoWatchActive,
                displayMode = if (!running) BubbleDisplayMode.HIDDEN else it.displayMode,
                isQuestionVisible = if (!running) false else it.isQuestionVisible,
                sessionEndsAtMillis = if (!running) null else it.sessionEndsAtMillis
            )
        }
    }

    fun setAutoWatchActive(active: Boolean) {
        appContext?.let { SessionPreferences.saveMonitoringActive(it, active) }
        _state.update { it.copy(isAutoWatchActive = active) }
    }

    fun setSessionDurationHours(hours: Int) {
        val normalized = if (hours == 48) 48 else 24
        appContext?.let { SessionPreferences.saveSessionDurationHours(it, normalized) }
        _state.update { it.copy(sessionDurationHours = normalized) }
    }

    fun setSessionEndsAtMillis(endsAtMillis: Long?) {
        appContext?.let { SessionPreferences.saveSessionEndsAtMillis(it, endsAtMillis) }
        _state.update { it.copy(sessionEndsAtMillis = endsAtMillis) }
    }

    fun setDiagnosticStatus(message: String) {
        _state.update { it.copy(lastStatusMessage = message) }
    }

    fun incrementFramesCaptured() {
        _state.update { it.copy(framesCapturedCount = it.framesCapturedCount + 1) }
    }

    fun setDarkTheme(isDark: Boolean) {
        appContext?.let { SessionPreferences.saveDarkTheme(it, isDark) }
        _state.update { it.copy(isDarkTheme = isDark) }
    }

    fun toggleExpanded() {
        _state.update { it.copy(isExpanded = !it.isExpanded) }
    }

    fun setExpanded(expanded: Boolean) {
        _state.update { it.copy(isExpanded = expanded) }
    }

    fun setPreviewVisibleInApp(visible: Boolean) {
        _state.update { it.copy(isPreviewVisibleInApp = visible) }
    }

    fun setSyncing() {
        _state.update { it.copy(connectionStatus = BubbleConnectionStatus.SYNCING) }
    }

    /**
     * الخطوة 1: وميض أيقونة الروبوت الدائرية فقط (~1 ثانية) لتأكيد التقاط سؤال جديد ثم الإخفاء أثناء الحل.
     */
    fun showCaptureFlash() {
        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.CAPTURE_FLASH,
                isQuestionVisible = true,
                shortAnswerText = "",
                shortAnswerCode = null,
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.SYNCING,
                updateTick = it.updateTick + 1
            )
        }
    }

    /**
     * الخطوة 2: عرض النتيجة النهائية المختصرة فقط (اختيار/أسئلة متجاورة أو زر نسخ للإدخال اليدوي).
     */
    fun showOrderedAnswers(answers: List<OrderedBubbleAnswer>) {
        if (answers.isEmpty()) {
            hideForNoQuestion()
            return
        }

        val first = answers.first()
        val hasManualInput = answers.any { it.isManualInput || !it.codeSnippet.isNullOrBlank() }

        val conciseDisplay: String
        val payloadToCopy: String
        val manualMode: Boolean

        if (answers.size > 1) {
            // عرض جميع الأسئلة المتجاورة بصيغة موحّدة ونظيفة: "س1 24 | س2 4"
            conciseDisplay = answers.take(4).joinToString(" | ") { ans ->
                val raw = if (ans.isManualInput || !ans.codeSnippet.isNullOrBlank()) {
                    ans.copyValue?.takeIf { it.isNotBlank() } ?: ans.codeSnippet?.takeIf { it.isNotBlank() } ?: ans.shortText
                } else {
                    ans.shortText
                }
                val clean = sanitizeAnswerValue(raw)
                val preview = if (clean.length > 14) clean.take(13) + "…" else clean
                "س${ans.number} $preview"
            }
            payloadToCopy = if (hasManualInput) {
                sanitizeAnswerValue(
                    first.copyValue?.takeIf { it.isNotBlank() }
                        ?: first.codeSnippet?.takeIf { it.isNotBlank() }
                        ?: first.shortText
                )
            } else {
                conciseDisplay
            }
            manualMode = hasManualInput
        } else if (hasManualInput) {
            val rawCopy = first.copyValue?.takeIf { it.isNotBlank() }
                ?: first.codeSnippet?.takeIf { it.isNotBlank() }
                ?: first.shortText
            val cleanValue = sanitizeAnswerValue(rawCopy)
            val preview = if (cleanValue.length > 16) cleanValue.take(15) + "…" else cleanValue
            conciseDisplay = "س${first.number} $preview"
            payloadToCopy = cleanValue
            manualMode = true
        } else {
            val cleanValue = sanitizeAnswerValue(first.shortText)
            conciseDisplay = "س${first.number} $cleanValue"
            payloadToCopy = cleanValue
            manualMode = false
        }

        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.ANSWER,
                isQuestionVisible = true,
                isExpanded = true,
                orderedAnswers = answers,
                currentAnswerIndex = 0,
                shortAnswerText = conciseDisplay,
                shortAnswerCode = null,
                isManualInputMode = manualMode,
                copyPayload = payloadToCopy,
                connectionStatus = BubbleConnectionStatus.READY,
                updateTick = it.updateTick + 1
            )
        }
    }

    /**
     * تنظيف القيمة الفعلية للإجابة مع إزالة بادئات الاختيارات والنقاط العشوائية (مثل "3 • 60" أو "3. 60" أو "الاختيار 3 (60)")
     * مع الحفاظ التام على حالة الأحرف والرموز الأصلية مثل "Cairo_7".
     */
    private fun sanitizeAnswerValue(raw: String): String {
        var value = raw
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // إزالة بادئة رقم السؤال مثل "س1:" أو "Q1:" إن أُعيدت بالغلط
        value = value.replace(Regex("^(?:س|Q)\\s*\\d+\\s*[:\\-•.]\\s*", RegexOption.IGNORE_CASE), "")

        // إزالة بادئة "الاختيار 3 (60)" أو "Option 3: 60"
        Regex("^(?:الاختيار|الإجابة|خيار|Option|Choice|Answer)\\s*[0-9A-Da-d]{1,2}\\s*\\(([^)]+)\\)$", RegexOption.IGNORE_CASE)
            .find(value)?.let { value = it.groupValues[1].trim() }
        value = value.replace(
            Regex("^(?:الاختيار|الإجابة|خيار|Option|Choice|Answer)\\s*[0-9A-Da-d]{1,2}\\s*[:\\-•.)]?\\s*", RegexOption.IGNORE_CASE),
            ""
        )

        // إزالة رقم اختيار متبوع بفاصل مثل "3 • 60" أو "3. 60" أو "3) 60" أو "3 - 60" أو "B • true"
        value = value.replace(Regex("^[1-9A-Da-d]\\s*[•\\-:)\\]]\\s*"), "")
        value = value.replace(Regex("^[1-9A-Da-d]\\.\\s+"), "")

        // إزالة حالة دمج رقم الاختيار بنقطة مع عدد صحيح من خانتين أو أكثر مثل "3.60" → "60"
        Regex("^[1-6]\\.(\\d{2,})$").find(value)?.let { match ->
            value = match.groupValues[1]
        }

        // إزالة أقواس خارجية متبقية فقط إن كانت تحيط بكل القيمة
        if (value.startsWith("(") && value.endsWith(")") && value.length > 2) {
            value = value.substring(1, value.length - 1).trim()
        }

        return value.trim().take(24)
    }

    /**
     * تنبيه مدمج فقط عند اكتشاف إجابة خاطئة من الطالب قبل الضغط على تأكيد/إرسال.
     */
    fun showWrongAnswerAlert(expectedDisplay: String, copyPayload: String, isManualInput: Boolean) {
        val compact = sanitizeAnswerValue(expectedDisplay)
        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.WRONG_ALERT,
                isQuestionVisible = true,
                isExpanded = true,
                shortAnswerText = "خطأ ← $compact",
                shortAnswerCode = null,
                isManualInputMode = isManualInput,
                copyPayload = copyPayload,
                connectionStatus = BubbleConnectionStatus.READY,
                updateTick = it.updateTick + 1
            )
        }
    }

    /**
     * الانتقال للسؤال التالي أو الإخفاء الفوري.
     */
    fun nextAnswerOrHide() {
        hideForNoQuestion()
    }

    /**
     * إخفاء الفقاعة تماماً (GONE) عند عدم وجود سؤال أو أثناء الحل أو بعد النسخ.
     */
    fun hideForNoQuestion() {
        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                isQuestionVisible = false,
                orderedAnswers = emptyList(),
                currentAnswerIndex = 0,
                shortAnswerCode = null,
                shortAnswerText = "",
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE
            )
        }
    }
}
