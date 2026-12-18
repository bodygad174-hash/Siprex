package com.example.service

import android.content.Context
import com.example.ai.FormattedProgrammingSolution
import com.example.ai.OrchestratorStatus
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
 * حالة المسار الخلفي بشكل منفصل تماماً عن حالة ظهور الفقاعة على الشاشة.
 */
enum class PipelinePhase {
    IDLE,              // لا يوجد سؤال نشط
    DETECTED,          // تم اكتشاف سؤال برمجة (الظهور الأول)
    READING_CONFIRMED, // تمت قراءة السؤال بنجاح (تحديث نفس الظهور الأول)
    SOLVING,           // جارٍ الحل في الخلفية (الفقاعة مخفية تماماً)
    SOLUTION_READY,    // الحل الكامل جاهز للعرض (الظهور الثاني)
    MONITORING_ANSWER, // الفقاعة مخفية والمراقبة الخلفية مستمرة للتحقق من إجابة المستخدم
    COMPLETED          // تمت الإجابة بشكل صحيح — مكتمل بصمت دون أي ظهور
}

/**
 * مراحل ظهور الفقاعة العائمة (تظهر فقط في 3 حالات: الاكتشاف+القراءة، الحل الكامل، تنبيه الخطأ المؤقت).
 */
enum class BubbleDisplayMode {
    HIDDEN,            // مخفية تماماً (GONE)
    CAPTURE_FLASH,     // متوافق مع النسخ السابقة
    QUESTION_DETECTED, // الظهور الأول (أ): تم اكتشاف سؤال برمجة
    QUESTION_READING,  // الظهور الأول (ب): تمت قراءة السؤال بنجاح (نفس الفقاعة)
    SOLVING,           // مخفية تماماً في منطق العرض الجديد (للإبقاء على التوافق النوعي فقط)
    ANSWER_READY,      // الظهور الثاني: عرض الحل النهائي الكامل
    ANSWER,            // متوافق مع النسخ السابقة
    WRONG_ALERT,       // الظهور الثالث (مؤقت): تنبيه عند اكتشاف إجابة خاطئة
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
    val pipelinePhase: PipelinePhase = PipelinePhase.IDLE,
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
    val captureStatus: CapturePipelineStatus = CapturePipelineStatus.IDLE,
    val isMediaProjectionInitialized: Boolean = false,
    val isVirtualDisplayCreated: Boolean = false,
    val hasReceivedValidFrame: Boolean = false,
    val isMonitoringLoopRunning: Boolean = false,
    val aiOrchestratorStatus: OrchestratorStatus = OrchestratorStatus(),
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
    // أحدث حالة مؤكدة دائماً للعرض النهائي بدون فقدان (Single Source of Truth)
    private val _state = MutableStateFlow(BubbleState())
    val state: StateFlow<BubbleState> = _state.asStateFlow()

    // تدفق أحداث مرحلية سريعة (best-effort) بسعة 64:
    // قد تُستبدل الأحداث الأقدم عند التشبّع (DROP_OLDEST) بينما تظل state محتفظة بأحدث حالة دائماً.
    private val _events = MutableSharedFlow<BubbleState>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<BubbleState> = _events.asSharedFlow()

    private fun emitStage(newState: BubbleState) {
        _events.tryEmit(newState)
    }

    /**
     * تحقّق موحّد يمنع أي استدعاء متأخر أو فارغ المعرّف من تعديل أو إكمال سؤال نشط مختلف.
     * يسمح بالانتقال الأولي عندما لا يوجد سؤال نشط حالياً.
     */
    private fun isMatchingActiveQuestion(currentActiveId: String, incomingQuestionId: String): Boolean {
        if (currentActiveId.isBlank()) return true
        if (incomingQuestionId.isBlank()) return false
        return currentActiveId == incomingQuestionId
    }

    @Volatile
    private var appContext: Context? = null

    fun initFromPrefs(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val savedDark = SessionPreferences.loadDarkTheme(ctx)
        val savedHours = SessionPreferences.loadSessionDurationHours(ctx)
        val rawEndsAt = SessionPreferences.loadRawSessionEndsAtMillis(ctx)
        val savedEndsAt = SessionPreferences.loadActiveSessionEndsAtMillis(ctx)
        if (rawEndsAt > 0L && savedEndsAt == null) {
            // تنظيف الجلسة المنتهية من التخزين لمنع إعادة تشغيلها تلقائياً
            SessionPreferences.clearExpiredSession(ctx)
        }
        val savedMonitoring = SessionPreferences.loadMonitoringActive(ctx) && savedEndsAt != null
        val proxyConfigured = com.example.ai.SecretProvidersRegistry.isOpenRouterProxyConfigured()
        _state.update {
            val initialOrch = if (it.aiOrchestratorStatus.lastParallelReport == null &&
                it.aiOrchestratorStatus.openRouterHealthState == com.example.ai.OpenRouterHealthState.UNCONFIGURED
            ) {
                it.aiOrchestratorStatus.copy(
                    openRouterConfigured = proxyConfigured,
                    openRouterHealthState = if (proxyConfigured) {
                        com.example.ai.OpenRouterHealthState.STANDBY
                    } else {
                        com.example.ai.OpenRouterHealthState.UNCONFIGURED
                    }
                )
            } else {
                it.aiOrchestratorStatus.copy(openRouterConfigured = proxyConfigured)
            }
            it.copy(
                isDarkTheme = savedDark,
                sessionDurationHours = savedHours,
                sessionEndsAtMillis = savedEndsAt,
                isAutoWatchActive = if (it.isServiceRunning) it.isAutoWatchActive else savedMonitoring,
                aiOrchestratorStatus = initialOrch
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
                pipelinePhase = if (!running) PipelinePhase.IDLE else it.pipelinePhase,
                isQuestionVisible = if (!running) false else it.isQuestionVisible,
                activeQuestionId = if (!running) "" else it.activeQuestionId,
                stageMessage = if (!running) "" else it.stageMessage,
                sessionEndsAtMillis = if (!running) null else it.sessionEndsAtMillis,
                isMediaProjectionInitialized = if (!running) false else it.isMediaProjectionInitialized,
                isVirtualDisplayCreated = if (!running) false else it.isVirtualDisplayCreated,
                hasReceivedValidFrame = if (!running) false else it.hasReceivedValidFrame,
                isMonitoringLoopRunning = if (!running) false else it.isMonitoringLoopRunning,
                captureStatus = if (!running) {
                    if (it.captureStatus == CapturePipelineStatus.FAILED_INIT ||
                        it.captureStatus == CapturePipelineStatus.FAILED_NO_FRAMES ||
                        it.captureStatus == CapturePipelineStatus.CONSENT_REQUIRED
                    ) it.captureStatus else CapturePipelineStatus.STOPPED
                } else {
                    it.captureStatus
                }
            )
        }
    }

    fun updateCaptureState(
        status: CapturePipelineStatus,
        mediaProjectionInitialized: Boolean? = null,
        virtualDisplayCreated: Boolean? = null,
        receivedValidFrame: Boolean? = null,
        monitoringLoopRunning: Boolean? = null,
        statusMessage: String? = null
    ) {
        ScreenCaptureHolder.updatePipelineStatus(status, statusMessage)
        _state.update { current ->
            current.copy(
                captureStatus = status,
                isMediaProjectionInitialized = mediaProjectionInitialized ?: current.isMediaProjectionInitialized,
                isVirtualDisplayCreated = virtualDisplayCreated ?: current.isVirtualDisplayCreated,
                hasReceivedValidFrame = receivedValidFrame ?: current.hasReceivedValidFrame,
                isMonitoringLoopRunning = monitoringLoopRunning ?: current.isMonitoringLoopRunning,
                lastStatusMessage = statusMessage ?: current.lastStatusMessage
            )
        }
    }

    /**
     * ترقية المعرّف المؤقت المبني على بصمة الإطار (q_<hash>) إلى بصمة المحتوى الدلالية الحقيقية (cf_...)
     * دون إعادة إظهار الفقاعة أو تعطيل دورة السؤال الحالية.
     */
    fun promoteQuestionId(provisionalId: String, canonicalId: String) {
        if (canonicalId.isBlank() || provisionalId == canonicalId) return
        _state.update { current ->
            if (current.activeQuestionId.isBlank() || current.activeQuestionId == provisionalId) {
                current.copy(activeQuestionId = canonicalId)
            } else {
                current
            }
        }
    }

    fun setAutoWatchActive(active: Boolean) {
        appContext?.let { SessionPreferences.saveMonitoringActive(it, active) }
        _state.update { it.copy(isAutoWatchActive = active) }
    }

    fun setSessionDurationHours(hours: Int) {
        val normalized = SessionPreferences.normalizeDurationHours(hours)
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

    fun updateAiOrchestratorStatus(status: OrchestratorStatus) {
        _state.update { it.copy(aiOrchestratorStatus = status) }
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
                current.pipelinePhase != PipelinePhase.IDLE &&
                current.pipelinePhase != PipelinePhase.COMPLETED
            ) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.QUESTION_DETECTED,
                pipelinePhase = PipelinePhase.DETECTED,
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
     * الظهور الأول (ب): تحديث نفس الفقاعة لتأكيد نجاح استخراج نص السؤال.
     */
    fun showQuestionReadingSucceeded(questionId: String) {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.QUESTION_READING,
                pipelinePhase = PipelinePhase.READING_CONFIRMED,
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
     * مرحلة الحل: إخفاء الفقاعة تماماً بدون أي رسالة معالجة أو حالة وسيطة مع استمرار العمل في الخلفية.
     */
    fun showSolving(questionId: String) {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                pipelinePhase = PipelinePhase.SOLVING,
                isQuestionVisible = false,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "",
                shortAnswerText = "",
                connectionStatus = BubbleConnectionStatus.SYNCING,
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
     * تنبيه هادئ يطلب من المستخدم تمرير الشاشة لإظهار الجزء الناقص دون اختلاق حل.
     */
    fun showMissingInfoPrompt(questionId: String, message: String) {
        val promptText = message.trim().ifBlank { "السؤال غير مكتمل — يرجى إظهار الجزء الناقص" }
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.QUESTION_READING,
                pipelinePhase = PipelinePhase.READING_CONFIRMED,
                isQuestionVisible = true,
                isExpanded = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = promptText,
                shortAnswerText = promptText,
                shortAnswerCode = null,
                orderedAnswers = emptyList(),
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE,
                lastStatusMessage = promptText,
                updateTick = current.updateTick + 1
            ).also { emitted = it }
        }
        emitted?.let(::emitStage)
    }

    /**
     * المرحلة 3: عرض الحل النهائي الكامل بدون اقتطاع مع الحفاظ على ترتيب الأسئلة والنسخ الكامل.
     */
    fun showOrderedAnswers(
        answers: List<OrderedBubbleAnswer>,
        questionId: String = "",
        formattedSolution: FormattedProgrammingSolution? = null
    ) {
        if (answers.isEmpty()) {
            showError("لم يتم استخراج إجابة مؤكدة", questionId)
            return
        }

        val sortedAnswers = answers.sortedBy { it.number }
        val first = sortedAnswers.first()
        val hasManualInput = sortedAnswers.any { it.isManualInput || !it.codeSnippet.isNullOrBlank() }

        val displayWithLabel: String
        val payloadToCopy: String
        val manualMode: Boolean

        if (sortedAnswers.size == 1 && formattedSolution != null && formattedSolution.finalCode.isNotBlank()) {
            val cleanCode = sanitizeAnswerValue(formattedSolution.finalCode, preserveNewlines = true)
            displayWithLabel = formattedSolution.toUnifiedArabicResponse()
            payloadToCopy = cleanCode
            manualMode = hasManualInput || formattedSolution.finalCode.contains("\n") || formattedSolution.finalCode.contains("{")
        } else {
            val formattedBody: String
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
            displayWithLabel = "الحل: $formattedBody"
        }

        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.ANSWER_READY,
                pipelinePhase = PipelinePhase.SOLUTION_READY,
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
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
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

        // إزالة أقواس خارجية متبقية فقط في الخيارات القصيرة (وليس الكود) وعندما يطابق القوس الأول القوس الأخير فعلاً
        if (!preserveNewlines && !value.contains("\n") && value.startsWith("(") && value.endsWith(")") && value.length > 2) {
            var depth = 0
            var matchesWholeValue = true
            for (i in value.indices) {
                when (value[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0 && i < value.lastIndex) {
                            matchesWholeValue = false
                            break
                        }
                    }
                }
            }
            if (matchesWholeValue && depth == 0) {
                value = value.substring(1, value.length - 1).trim()
            }
        }

        return value.trim()
    }

    /**
     * الظهور الثالث (مؤقت فقط): تنبيه عند اكتشاف إجابة خاطئة من الطالب مع إبقاء المراقبة الخلفية نشطة.
     */
    fun showWrongAnswerAlert(
        expectedDisplay: String,
        copyPayload: String,
        isManualInput: Boolean,
        explanation: String? = null,
        questionId: String = ""
    ) {
        val compact = sanitizeAnswerValue(expectedDisplay, preserveNewlines = isManualInput)
        val cleanExplanation = explanation?.trim()?.takeIf { it.isNotEmpty() }
        val alertText = buildString {
            append("إجابتك غلط، الإجابة الصحيحة هي: ")
            append(compact)
            if (cleanExplanation != null) {
                append("\n")
                append(cleanExplanation)
            }
        }
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.WRONG_ALERT,
                pipelinePhase = PipelinePhase.MONITORING_ANSWER,
                isQuestionVisible = true,
                isExpanded = true,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "تنبيه إجابة خاطئة",
                shortAnswerText = alertText,
                shortAnswerCode = null,
                isManualInputMode = isManualInput,
                copyPayload = copyPayload,
                connectionStatus = BubbleConnectionStatus.READY,
                updateTick = current.updateTick + 1
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }

    /**
     * إخفاء الفقاعة تماماً مع استمرار مراقبة إجابة الطالب في الخلفية (دون إلغاء الجلسة أو المسار الخلفي).
     */
    fun hideAndMonitorAnswer(questionId: String = "") {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                pipelinePhase = PipelinePhase.MONITORING_ANSWER,
                isQuestionVisible = false,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "",
                shortAnswerText = "",
                shortAnswerCode = null,
                connectionStatus = BubbleConnectionStatus.IDLE,
                updateTick = current.updateTick + 1
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }

    /**
     * إكمال السؤال داخلياً عند اكتشاف إجابة صحيحة — الفقاعة تظل مخفية تماماً بدون أي رسالة نجاح.
     * يتحقق من تطابق معرّف السؤال النشط لمنع أي استدعاء متأخر من إكمال سؤال أحدث.
     */
    fun markQuestionCompleted(questionId: String = "") {
        var emitted: BubbleState? = null
        _state.update { current ->
            if (!isMatchingActiveQuestion(current.activeQuestionId, questionId)) {
                return@update current
            }
            current.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                pipelinePhase = PipelinePhase.COMPLETED,
                isQuestionVisible = false,
                activeQuestionId = questionId.ifBlank { current.activeQuestionId },
                stageMessage = "",
                shortAnswerText = "",
                shortAnswerCode = null,
                orderedAnswers = emptyList(),
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE,
                updateTick = current.updateTick + 1
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }

    /**
     * الانتقال للسؤال التالي أو الإخفاء الفوري.
     */
    fun nextAnswerOrHide() {
        hideAndMonitorAnswer()
    }

    /**
     * إخفاء الفقاعة تماماً (GONE) عند إيقاف الخدمة أو عدم وجود سؤال نشط.
     */
    fun hideForNoQuestion() {
        var emitted: BubbleState? = null
        _state.update {
            it.copy(
                displayMode = BubbleDisplayMode.HIDDEN,
                pipelinePhase = PipelinePhase.IDLE,
                isQuestionVisible = false,
                activeQuestionId = "",
                stageMessage = "",
                orderedAnswers = emptyList(),
                currentAnswerIndex = 0,
                shortAnswerCode = null,
                shortAnswerText = "",
                isManualInputMode = false,
                copyPayload = "",
                connectionStatus = BubbleConnectionStatus.IDLE,
                updateTick = it.updateTick + 1
            ).also { updated -> emitted = updated }
        }
        emitted?.let(::emitStage)
    }
}
