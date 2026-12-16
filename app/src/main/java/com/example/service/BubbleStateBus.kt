package com.example.service

import android.content.Context
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
 * مراحل دورة الفقاعة العائمة (3 مراحل واضحة + خطأ + تنبيه):
 * 1) QUESTION_DETECTED -> «تم اكتشاف سؤال برمجة»
 * 2) QUESTION_READING / SOLVING -> «تمت قراءة السؤال بنجاح» ثم «تمت قراءة السؤال — جارٍ الحل...»
 * 3) ANSWER_READY -> «الحل: ...»
 */
enum class BubbleDisplayMode {
    HIDDEN,            // مخفية تماماً (GONE)
    CAPTURE_FLASH,     // متوافق مع النسخ السابقة
    QUESTION_DETECTED, // المرحلة 1: تم اكتشاف سؤال برمجة
    QUESTION_READING,  // المرحلة 2: تمت قراءة السؤال بنجاح
    SOLVING,           // المرحلة 2b: جارٍ تحليل السؤال وحله...
    ANSWER_READY,      // المرحلة 3: عرض الحل النهائي الكامل
    ANSWER,            // متوافق مع النسخ السابقة
    WRONG_ALERT,       // تنبيه مدمج عند اكتشاف إجابة خاطئة
    ERROR              // رسالة خطأ واضحة دون اختلاق إجابة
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
    val activeQuestionId: String = "",
    val stageMessage: String = "",
    val orderedAnswers: List<OrderedBubbleAnswer> = emptyList(),
    val currentAnswerIndex: Int = 0,
    val shortAnswerText: String = "",
    val shortAnswerCode: String? = null,
    val isManualInputMode: Boolean = false,
    val copyPayload: String = "",
    val isPreviewVisibleInApp: Boolean = false,
    val connectionStatus: BubbleConnectionStatus = BubbleConnectionStatus.IDLE,
    val lastStatusMessage: String = "جاهز للتشغيل",
    val lastStageTimingsMs: String = "",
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

    // تدفق أحداث غير مضغوط (non-conflating) لضمان عدم تخطي أي مرحلة متتابعة عند تحديث الواجهة
    private val _events = MutableSharedFlow<BubbleState>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<BubbleState> = _events.asSharedFlow()

    private fun emitStage(newState: BubbleState) {
        _events.tryEmit(newState)
    }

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
                activeQuestionId = if (!running) "" else it.activeQuestionId,
                stageMessage = if (!running) "" else it.stageMessage,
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

    fun setStageTimings(timings: String) {
        _state.update { it.copy(lastStageTimingsMs = timings) }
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
     * المرحلة 1: إظهار الفقاعة فوراً عند اكتشاف سؤال برمجة قبل اكتمال القراءة أو الحل.
     */
    fun showQuestionDetected(questionId: String) {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (questionId.isNotBlank() &&
                current.activeQuestionId == questionId &&
                current.displayMode != BubbleDisplayMode.HIDDEN
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.QUESTION_DETECTED,
                isQuestionVisible = true,
                activeQuestionId = questionId,
                stageMessage = "تم اكتشاف سؤال برمجة",
                shortAnswerText = "تم اكتشاف سؤال برمجة",
                shortAnswerCode = null,
                orderedAnswers = emptyList(),
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.SYNCING,
                lastStatusMessage = "تم اكتشاف سؤال برمجة",
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * المرحلة 2: تأكيد حقيقي بنجاح استخراج نص السؤال قبل الحل.
     */
    fun showQuestionReadingSucceeded(questionId: String) {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (questionId.isNotBlank() &&
                current.activeQuestionId.isNotBlank() &&
                current.activeQuestionId != questionId
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.QUESTION_READING,
                isQuestionVisible = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "تمت قراءة السؤال بنجاح",
                shortAnswerText = "تمت قراءة السؤال بنجاح",
                connectionStatus = BubbleConnectionStatus.SYNCING,
                lastStatusMessage = "تمت قراءة السؤال بنجاح",
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * المرحلة 2b: إظهار حالة التحليل والحل مباشرة بعد تأكيد قراءة السؤال.
     */
    fun showSolving(questionId: String) {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (questionId.isNotBlank() &&
                current.activeQuestionId.isNotBlank() &&
                current.activeQuestionId != questionId
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.SOLVING,
                isQuestionVisible = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "جارٍ تحليل السؤال وحله...",
                shortAnswerText = "جارٍ تحليل السؤال وحله...",
                connectionStatus = BubbleConnectionStatus.SYNCING,
                lastStatusMessage = "جارٍ تحليل السؤال وحله...",
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * متوافقة مع الاستدعاءات السابقة — تُظهر مرحلة اكتشاف السؤال فوراً.
     */
    fun showCaptureFlash() {
        showQuestionDetected("")
    }

    /**
     * المرحلة 3: عرض الحل النهائي الكامل بدون اقتطاع مع الحفاظ على ترتيب الأسئلة والنسخ الكامل.
     */
    fun showOrderedAnswers(
        answers: List<OrderedBubbleAnswer>,
        questionId: String = ""
    ) {
        if (answers.isEmpty()) {
            showError("لم يتم استخراج إجابة مؤكدة", questionId)
            return
        }

        val sortedAnswers = answers.sortedBy { it.number }
        val first = sortedAnswers.first()
        val hasManualInput = sortedAnswers.any { it.isManualInput || !it.codeSnippet.isNullOrBlank() }

        val formattedBody: String
        val payloadToCopy: String
        val manualMode: Boolean

        if (sortedAnswers.size > 1) {
            val formattedItems = sortedAnswers.map { ans ->
                val isCodeOrManual = ans.isManualInput || !ans.codeSnippet.isNullOrBlank()
                val raw = if (isCodeOrManual) {
                    ans.copyValue?.takeIf { it.isNotBlank() }
                        ?: ans.codeSnippet?.takeIf { it.isNotBlank() }
                        ?: ans.shortText
                } else {
                    ans.shortText
                }
                val clean = sanitizeAnswerValue(raw, preserveNewlines = isCodeOrManual)
                "س${ans.number} $clean"
            }
            formattedBody = formattedItems.joinToString(" | ")
            payloadToCopy = formattedBody
            manualMode = hasManualInput
        } else if (hasManualInput) {
            val rawCopy = first.copyValue?.takeIf { it.isNotBlank() }
                ?: first.codeSnippet?.takeIf { it.isNotBlank() }
                ?: first.shortText
            val cleanValue = sanitizeAnswerValue(rawCopy, preserveNewlines = true)
            formattedBody = "س${first.number} $cleanValue"
            payloadToCopy = cleanValue
            manualMode = true
        } else {
            val cleanValue = sanitizeAnswerValue(first.shortText, preserveNewlines = false)
            formattedBody = "س${first.number} $cleanValue"
            payloadToCopy = cleanValue
            manualMode = false
        }

        val displayWithLabel = "الحل: $formattedBody"

        var emitted: BubbleState? = null
        _state.update { current ->
            if (questionId.isNotBlank() &&
                current.activeQuestionId.isNotBlank() &&
                current.activeQuestionId != questionId
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.ANSWER_READY,
                isQuestionVisible = true,
                isExpanded = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "الحل جاهز",
                orderedAnswers = sortedAnswers,
                currentAnswerIndex = 0,
                shortAnswerText = displayWithLabel,
                shortAnswerCode = null,
                isManualInputMode = manualMode,
                copyPayload = payloadToCopy,
                connectionStatus = BubbleConnectionStatus.READY,
                lastStatusMessage = "جاهز (${sortedAnswers.size} سؤال)",
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * حالة خطأ واضحة ومحددة دون اختلاق إجابة فارغة أو وهمية.
     */
    fun showError(message: String, questionId: String = "") {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (questionId.isNotBlank() &&
                current.activeQuestionId.isNotBlank() &&
                current.activeQuestionId != questionId
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.ERROR,
                isQuestionVisible = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = message,
                shortAnswerText = message,
                shortAnswerCode = null,
                orderedAnswers = emptyList(),
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE,
                lastStatusMessage = message,
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * تنظيف القيمة الفعلية للإجابة مع إزالة بادئات الاختيارات الواضحة فقط (مثل "3 • 60" أو "3. 60" أو "الاختيار 3 (60)")
     * مع الحفاظ الكامل على الأعداد العشرية (مثل "3.60" و"0.25") والطول الكامل وفواصل أسطر الكود عند تفعيل preserveNewlines.
     */
    internal fun sanitizeAnswerValue(raw: String, preserveNewlines: Boolean = false): String {
        var value = if (preserveNewlines) {
            raw.replace("\r\n", "\n")
                .replace("\r", "\n")
                .lines()
                .joinToString("\n") { it.trimEnd() }
                .trim()
        } else {
            raw.replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        // إزالة بادئة رقم السؤال مثل "س1:" أو "Q1:" إن أُعيدت بالغلط
        value = value.replace(Regex("^(?:س|Q)\\s*\\d+\\s*[:\\-•.]\\s*", RegexOption.IGNORE_CASE), "")

        // إزالة بادئة "الاختيار 3 (60)" أو "Option 3: 60"
        Regex("^(?:الاختيار|الإجابة|خيار|Option|Choice|Answer)\\s*[0-9A-Da-d]{1,2}\\s*\\(([^)]+)\\)$", RegexOption.IGNORE_CASE)
            .find(value)?.let { value = it.groupValues[1].trim() }
        value = value.replace(
            Regex("^(?:الاختيار|الإجابة|خيار|Option|Choice|Answer)\\s*[0-9A-Da-d]{1,2}\\s*[:\\-•.)]?\\s*", RegexOption.IGNORE_CASE),
            ""
        )

        // إزالة رقم اختيار متبوع بفاصل صريح فقط مثل "3 • 60" أو "3. 60" أو "3) 60" أو "3 - 60" أو "B • true"
        // (مع عدم المساس بالأعداد العشرية الحقيقية مثل "3.60" أو "1.25" أو "0.25")
        value = value.replace(Regex("^[1-9A-Da-d]\\s*[•\\-:)\\]]\\s*"), "")
        value = value.replace(Regex("^[1-9A-Da-d]\\.\\s+"), "")

        // إزالة أقواس خارجية متبقية فقط إن كانت تحيط بكل القيمة ولا تحتوي على عدة أسطر كود
        if (!value.contains("\n") && value.startsWith("(") && value.endsWith(")") && value.length > 2) {
            value = value.substring(1, value.length - 1).trim()
        }

        return value.trim()
    }

    /**
     * تنبيه مدمج عند اكتشاف إجابة خاطئة من الطالب قبل الضغط على تأكيد/إرسال.
     */
    fun showWrongAnswerAlert(expectedDisplay: String, copyPayload: String, isManualInput: Boolean) {
        val compact = sanitizeAnswerValue(expectedDisplay, preserveNewlines = isManualInput)
        var emitted: BubbleState? = null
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
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }

    /**
     * الانتقال للسؤال التالي أو الإخفاء الفوري.
     */
    fun nextAnswerOrHide() {
        hideForNoQuestion()
    }

    /**
     * إخفاء الفقاعة تماماً (GONE) عند الإغلاق أو عدم وجود سؤال نشط.
     */
    fun hideForNoQuestion() {
        var emitted: BubbleState? = null
        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                isQuestionVisible = false,
                activeQuestionId = "",
                stageMessage = "",
                orderedAnswers = emptyList(),
                currentAnswerIndex = 0,
                shortAnswerCode = null,
                shortAnswerText = "",
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }
}
