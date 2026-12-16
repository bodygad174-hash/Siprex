package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.service.OrderedBubbleAnswer
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject

private const val TAG = "GeminiVisionSolver"
private const val QUICK_DETECT_PRIMARY_TIMEOUT_MS = 6_000L
private const val QUICK_DETECT_FALLBACK_TIMEOUT_MS = 9_000L
private const val DETECT_PRIMARY_TIMEOUT_MS = 10_000L
private const val DETECT_FALLBACK_TIMEOUT_MS = 14_000L
private const val SOLVE_PRIMARY_TIMEOUT_MS = 16_000L
private const val SOLVE_FALLBACK_TIMEOUT_MS = 22_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded"
)

enum class UserAnswerCheck {
    NONE,
    CORRECT,
    WRONG,
    UNKNOWN
}

data class ExtractedQuestion(
    val number: Int,
    val questionText: String,
    val isManualInput: Boolean = false
)

data class QuickDetectionResult(
    val hasProgrammingQuestion: Boolean,
    val isKeyboardOpen: Boolean,
    val questionId: String,
    val quickDetectDurationMs: Long = 0L
)

data class QuestionDetectionResult(
    val hasProgrammingQuestion: Boolean,
    val readSucceeded: Boolean,
    val isKeyboardOpen: Boolean,
    val questionId: String,
    val questions: List<ExtractedQuestion>,
    val detectDurationMs: Long = 0L,
    val errorMessage: String? = null
)

data class ScreenScanResult(
    val hasProgrammingQuestion: Boolean,
    val isKeyboardOpen: Boolean,
    val isCurrentQuestionAnswered: Boolean,
    val userAnswerCheck: UserAnswerCheck,
    val detectedUserInput: String,
    val answers: List<OrderedBubbleAnswer>,
    val questionFingerprint: String,
    val analysisDurationMs: Long = 0L,
    val timeToFirstTokenMs: Long = 0L
)

/**
 * محلل الشاشة على مرحلتين عبر Firebase AI Logic (Gemini):
 * 1) Detect & Read: اكتشاف وجود سؤال برمجة واستخراج نصه بسرعة دون إرسال حسابات الحل الثقيلة.
 * 2) Solve: استقبال النص المستخرج فقط (بدون إعادة إرسال الصورة) وحله بدقة مع قياس زمن كل مرحلة.
 */
class GeminiTrainingAssistant {

    // ---------- المرحلة 1: Quick Detect فقط (بأقل زمن ممكن قبل قراءة النص) ----------
    private val quickDetectSchema = Schema.obj(
        properties = mapOf(
            "hasProgrammingQuestion" to Schema.boolean(
                description = "true فقط إذا ظهر سؤال برمجة واضح ومكتمل على الشاشة (JS، HTML، CSS، كود، متغيرات، حلقات، دوال، مصفوفات)."
            ),
            "isKeyboardOpen" to Schema.boolean(
                description = "true إذا كانت لوحة المفاتيح مفتوحة حالياً."
            ),
            "questionId" to Schema.string(
                description = "معرّف نصي قصير وثابت يميز السؤال الحالي عن غيره."
            )
        )
    )

    // ---------- المرحلة 2: Read Question Text ----------
    private val detectSchema = Schema.obj(
        properties = mapOf(
            "hasProgrammingQuestion" to Schema.boolean(
                description = "true فقط إذا كان هناك سؤال برمجة واضح ومكتمل على الشاشة (كود، متغيرات، شروط، حلقات، دوال، مصفوفات، HTML، CSS أو JS)، وليس مجرد نص عام."
            ),
            "isKeyboardOpen" to Schema.boolean(
                description = "true إذا كانت لوحة المفاتيح على الشاشة مفتوحة حالياً."
            ),
            "questionId" to Schema.string(
                description = "معرّف نصي قصير وثابت للسؤال البرمجي الظاهر حالياً (مثل q_js_slice_alex أو q1_q2_array)."
            ),
            "questions" to Schema.array(
                description = "جميع أسئلة البرمجة الظاهرة كاملة ومرتبة من 1 إلى N مع نص الكود والاختيارات/حقل الإدخال.",
                items = Schema.obj(
                    properties = mapOf(
                        "number" to Schema.integer(description = "رقم السؤال على الشاشة (1، 2، 3...)."),
                        "questionText" to Schema.string(
                            description = "نص السؤال البرمجي كاملاً مع الكود والاختيارات أو وصف الإدخال اليدوي، دون حل أو تخمين."
                        ),
                        "isManualInput" to Schema.boolean(
                            description = "true فقط إذا كان السؤال يتطلب كتابة نص أو كود داخل حقل إدخال."
                        )
                    )
                )
            )
        )
    )

    // ---------- المرحلة 2: Solve (نص فقط بدون صورة) ----------
    private val solveSchema = Schema.obj(
        properties = mapOf(
            "traceCheck" to Schema.string(
                description = "تتبّع داخلي دقيق (لا يُعرض): احسب كل جزء في الكود/التعبير بالترتيب — المتغيرات، slice (0-based)، النصوص الحرفية، العمليات الحسابية/المنطقية — ثم ادمج النتيجة النهائية كاملة."
            ),
            "userAnswerCheck" to Schema.string(
                description = "حالة اختيار أو إدخال الطالب مقارنة بالإجابة الصحيحة: NONE أو CORRECT أو WRONG أو UNKNOWN."
            ),
            "detectedUserInput" to Schema.string(
                description = "النص أو الاختيار الذي اختاره أو كتبه الطالب حالياً (فارغ إذا لم يختر بعد).",
                nullable = true
            ),
            "isCurrentQuestionAnswered" to Schema.boolean(
                description = "true إذا كان الطالب قد اختار أو كتب إجابة للسؤال النشط."
            ),
            "answers" to Schema.array(
                description = "جميع الإجابات الدقيقة لكل الأسئلة المستخرجة، مرتبة (1 ثم 2 ثم 3...).",
                items = Schema.obj(
                    properties = mapOf(
                        "number" to Schema.integer(description = "رقم السؤال (1، 2، 3...)."),
                        "shortAnswer" to Schema.string(
                            description = "الإجابة النهائية الكاملة والنظيفة بدون رقم الاختيار أو نقطة دمج: مثال \"60\" أو \"3.60\" أو \"Alex_9\" أو \"true\"."
                        ),
                        "isManualInput" to Schema.boolean(
                            description = "true إذا كان السؤال يتطلب إدخالاً يدوياً أو كتابة كود."
                        ),
                        "copyValue" to Schema.string(
                            description = "القيمة الكاملة الدقيقة الحساسة لحالة الأحرف (بما فيها فواصل الأسطر للأكواد متعددة الأسطر) الجاهزة للنسخ.",
                            nullable = true
                        )
                    ),
                    optionalProperties = listOf("copyValue")
                )
            )
        )
    )

    private fun createDetectModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "مهمتك الوحيدة هي اكتشاف وقراءة أسئلة البرمجة من الصورة بسرعة ودقة، **ولا تقم بحلها**.\n" +
                        "1. تحقق إن كانت لوحة المفاتيح مفتوحة (isKeyboardOpen).\n" +
                        "2. اعتبر hasProgrammingQuestion = true فقط إذا ظهر سؤال برمجة حقيقي (JS أو HTML أو CSS أو منطق برمجي/كود/اختيارات برمجية).\n" +
                        "3. استخرج نص كل سؤال ظاهر كاملاً بالترتيب (1، 2، 3...) مع الكود والاختيارات بدقة، واحتفظ برموز الكود كما هي.\n" +
                        "4. أعطِ questionId ثابتاً وقصيراً يعتمد على محتوى السؤال."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = detectSchema
                maxOutputTokens = 1536
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private fun createSolveModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "أنت محرك حل وتحقق برمجي عالي الدقة لتطبيق مساعد توفاس وسبريكس (أداة تدريب ومذاكرة).\n" +
                        "1. تستقبل نص السؤال البرمجي المستخرج بالفعل — احسب الإجابة الدقيقة لكل سؤال بالترتيب (1 ثم 2...).\n" +
                        "2. في traceCheck تتبّع الكود خطوة بخطوة ولا تتوقف عند أول جزء:\n" +
                        "   - عند وجود دمج نصوص (+) مثل `str.slice(0, 4) + \"_\" + (15 - 6)` احسب كل جزء كاملاً ثم ادمج الناتج الكامل (`Alex_9`).\n" +
                        "   - حافظ على الأعداد العشرية الدقيقة مثل `3.60` و`0.25`.\n" +
                        "   - للاختيارات: أعد قيمة الإجابة الفعلية فقط بدون رقم الاختيار (مثال: `60`).\n" +
                        "   - للإدخال اليدوي/الأكواد: أعد القيمة الكاملة الحساسة لحالة الأحرف وفواصل الأسطر في shortAnswer و copyValue.\n" +
                        "3. حدد userAnswerCheck بدقة: NONE أو CORRECT أو WRONG أو UNKNOWN (لا ترجع CORRECT دون تأكد)." +
                        WebFundamentalsKnowledge.SYSTEM_RULES
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = solveSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private fun createQuickDetectModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "مهمتك الوحيدة والفورية: قرر بسرعة فائقة إن كان هناك سؤال برمجة واضح ومكتمل على الشاشة " +
                        "(JS/HTML/CSS/كود/منطق برمجي) وهل لوحة المفاتيح مفتوحة. " +
                        "لا تستخرج النص ولا تحل السؤال."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = quickDetectSchema
                maxOutputTokens = 256
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    // Quick Detect: أسرع استجابة ممكنة لإظهار فقاعة «تم اكتشاف سؤال برمجة» فوراً
    private val primaryQuickDetectModel by lazy {
        createQuickDetectModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }
    private val fallbackQuickDetectModel by lazy {
        createQuickDetectModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    // Read Question Text: سريع ودقيق لاستخراج النص الكامل دون حل
    private val primaryDetectModel by lazy {
        createDetectModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }
    private val fallbackDetectModel by lazy {
        createDetectModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    // Solve: سريع ودقيق على النص فقط دون إعادة إرسال الصورة
    private val primarySolveModel by lazy {
        createSolveModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }
    private val fallbackSolveModel by lazy {
        createSolveModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.LOW)
    }

    internal fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    internal fun verifyUserAnswer(
        expectedAnswer: String,
        detectedUserInput: String,
        modelCheck: UserAnswerCheck
    ): UserAnswerCheck {
        val expected = expectedAnswer.trim()
        val actual = detectedUserInput.trim()
        if (expected.isEmpty() || actual.isEmpty()) {
            return modelCheck
        }
        if (actual == expected) {
            return UserAnswerCheck.CORRECT
        }
        val expectedNum = expected.toBigDecimalOrNull()
        val actualNum = actual.toBigDecimalOrNull()
        if (expectedNum != null && actualNum != null) {
            return if (expectedNum.compareTo(actualNum) == 0) {
                UserAnswerCheck.CORRECT
            } else {
                UserAnswerCheck.WRONG
            }
        }
        return UserAnswerCheck.WRONG
    }

    internal suspend fun <T> executeWithRetryAndFallback(
        maxPrimaryAttempts: Int = 2,
        baseRetryDelayMs: Long = 500L,
        primaryTimeoutMs: Long = SOLVE_PRIMARY_TIMEOUT_MS,
        fallbackTimeoutMs: Long = SOLVE_FALLBACK_TIMEOUT_MS,
        primaryCall: suspend () -> T,
        fallbackCall: suspend () -> T,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        isTransient: (Exception) -> Boolean = ::isTransientAiFailure
    ): T {
        val safeAttempts = maxPrimaryAttempts.coerceAtLeast(1)
        for (attempt in 0 until safeAttempts) {
            try {
                return withTimeout(primaryTimeoutMs) { primaryCall() }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Primary model timed out (attempt ${attempt + 1}/$safeAttempts)", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isTransient(e)) {
                    throw e
                }
                Log.w(TAG, "Primary model transient error (attempt ${attempt + 1}/$safeAttempts)", e)
            }
            if (attempt < safeAttempts - 1) {
                val backoffMs = baseRetryDelayMs * (1L shl attempt)
                delayFn(backoffMs)
            }
        }
        return withTimeout(fallbackTimeoutMs) { fallbackCall() }
    }

    /**
     * المرحلة 1 (منفصلة تماماً): اكتشاف سريع جداً لوجود سؤال برمجة فقط —
     * تُستدعى لإظهار فقاعة «تم اكتشاف سؤال برمجة» فورياً قبل بدء استخراج النص أو الحل.
     */
    suspend fun detectProgrammingQuestion(screenshot: Bitmap): QuickDetectionResult {
        val startedAtNs = System.nanoTime()
        val prompt = content {
            image(screenshot)
            text("هل يوجد سؤال برمجة واضح ومكتمل على الشاشة؟ وهل لوحة المفاتيح مفتوحة؟ أعد فقط hasProgrammingQuestion و isKeyboardOpen و questionId.")
        }

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 2,
            baseRetryDelayMs = 300L,
            primaryTimeoutMs = QUICK_DETECT_PRIMARY_TIMEOUT_MS,
            fallbackTimeoutMs = QUICK_DETECT_FALLBACK_TIMEOUT_MS,
            primaryCall = {
                val buf = StringBuilder()
                primaryQuickDetectModel.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { if (it.isNotEmpty()) buf.append(it) }
                }
                buf.toString()
            },
            fallbackCall = {
                val buf = StringBuilder()
                fallbackQuickDetectModel.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { if (it.isNotEmpty()) buf.append(it) }
                }
                buf.toString()
            }
        ).trim()

        val detectMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        val parsed = parseQuickDetectionResponse(rawResponse).copy(quickDetectDurationMs = detectMs)
        Log.d(
            TAG,
            "Stage1 QuickDetect: ms=$detectMs hasQ=${parsed.hasProgrammingQuestion} " +
                "kbd=${parsed.isKeyboardOpen} id=${parsed.questionId}"
        )
        return parsed
    }

    /**
     * المرحلة 2 (منفصلة): قراءة واستخراج نص السؤال البرمجي كاملاً بعد ظهور فقاعة الاكتشاف.
     */
    suspend fun readQuestionText(
        screenshot: Bitmap,
        knownQuestionId: String = ""
    ): QuestionDetectionResult {
        val startedAtNs = System.nanoTime()
        val prompt = content {
            image(screenshot)
            text(
                "استخرج نص كل سؤال برمجة ظاهر كاملاً بالترتيب مع الكود والاختيارات بدقة. " +
                    "لا تقم بحل السؤال."
            )
        }

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 2,
            baseRetryDelayMs = 400L,
            primaryTimeoutMs = DETECT_PRIMARY_TIMEOUT_MS,
            fallbackTimeoutMs = DETECT_FALLBACK_TIMEOUT_MS,
            primaryCall = {
                val buf = StringBuilder()
                primaryDetectModel.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { if (it.isNotEmpty()) buf.append(it) }
                }
                buf.toString()
            },
            fallbackCall = {
                val buf = StringBuilder()
                fallbackDetectModel.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { if (it.isNotEmpty()) buf.append(it) }
                }
                buf.toString()
            }
        ).trim()

        val readMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        val parsed = parseDetectionResponse(rawResponse)
        val mergedId = knownQuestionId.ifBlank { parsed.questionId }
        val result = parsed.copy(questionId = mergedId, detectDurationMs = readMs)
        Log.d(
            TAG,
            "Stage2 ReadText: ms=$readMs readOk=${result.readSucceeded} count=${result.questions.size} id=${result.questionId}"
        )
        return result
    }

    /**
     * دالة مساعدة متوافقة تجمع الاكتشاف والقراءة بالترتيب عند الحاجة.
     */
    suspend fun detectAndReadQuestion(screenshot: Bitmap): QuestionDetectionResult {
        val quick = detectProgrammingQuestion(screenshot)
        if (!quick.hasProgrammingQuestion || quick.isKeyboardOpen) {
            return QuestionDetectionResult(
                hasProgrammingQuestion = quick.hasProgrammingQuestion,
                readSucceeded = false,
                isKeyboardOpen = quick.isKeyboardOpen,
                questionId = quick.questionId,
                questions = emptyList(),
                detectDurationMs = quick.quickDetectDurationMs
            )
        }
        return readQuestionText(screenshot, quick.questionId)
    }

    /**
     * المرحلة 2: حل الأسئلة المستخرجة نصياً فقط (دون إعادة إرسال الصورة إلى Gemini).
     */
    suspend fun solveExtractedQuestions(
        detection: QuestionDetectionResult,
        activeQuestionHint: String? = null
    ): ScreenScanResult {
        if (!detection.readSucceeded || detection.questions.isEmpty()) {
            return ScreenScanResult(
                hasProgrammingQuestion = detection.hasProgrammingQuestion,
                isKeyboardOpen = detection.isKeyboardOpen,
                isCurrentQuestionAnswered = false,
                userAnswerCheck = UserAnswerCheck.UNKNOWN,
                detectedUserInput = "",
                answers = emptyList(),
                questionFingerprint = detection.questionId
            )
        }

        val formattedQuestions = detection.questions
            .sortedBy { it.number }
            .joinToString("\n\n") { q ->
                val mode = if (q.isManualInput) "إدخال يدوي/كود" else "اختيار من متعدد أو ناتج مباشر"
                "السؤال ${q.number} ($mode):\n${q.questionText}"
            }

        val hintText = if (!activeQuestionHint.isNullOrBlank()) {
            "\nتلميح السؤال النشط السابق: ($activeQuestionHint). " +
                "إذا ظهر اختيار/إدخال الطالب فتحقق منه (NONE/CORRECT/WRONG/UNKNOWN)."
        } else {
            ""
        }

        val startedAtNs = System.nanoTime()
        var firstTokenMs = 0L
        val promptText = "حل الأسئلة البرمجية التالية بدقة وأعد الناتج المنظم بالترتيب:\n\n$formattedQuestions$hintText"

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 2,
            baseRetryDelayMs = 500L,
            primaryTimeoutMs = SOLVE_PRIMARY_TIMEOUT_MS,
            fallbackTimeoutMs = SOLVE_FALLBACK_TIMEOUT_MS,
            primaryCall = {
                val buf = StringBuilder()
                primarySolveModel.generateContentStream(promptText).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        if (firstTokenMs == 0L) {
                            firstTokenMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                        }
                        buf.append(delta)
                    }
                }
                buf.toString()
            },
            fallbackCall = {
                val buf = StringBuilder()
                fallbackSolveModel.generateContentStream(promptText).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        if (firstTokenMs == 0L) {
                            firstTokenMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                        }
                        buf.append(delta)
                    }
                }
                buf.toString()
            }
        ).trim()

        val totalMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        Log.d(TAG, "Stage2 Solve (text-only): ms=${totalMs} ttft=${firstTokenMs} chars=${rawResponse.length}")

        val parsedResult = parseScreenScanResponse(rawResponse, fallbackQuestionId = detection.questionId)
        val verifiedCheck = if (!activeQuestionHint.isNullOrBlank()) {
            verifyUserAnswer(
                expectedAnswer = activeQuestionHint,
                detectedUserInput = parsedResult.detectedUserInput,
                modelCheck = parsedResult.userAnswerCheck
            )
        } else {
            parsedResult.userAnswerCheck
        }

        // عدم إخفاء الإجابة الصحيحة بسبب خطأ تصنيف hasProgrammingQuestion إن وُجدت إجابة مستخرجة فعلياً
        val resolvedHasQuestion = detection.hasProgrammingQuestion || parsedResult.answers.isNotEmpty()

        return parsedResult.copy(
            hasProgrammingQuestion = resolvedHasQuestion,
            userAnswerCheck = verifiedCheck,
            analysisDurationMs = totalMs,
            timeToFirstTokenMs = firstTokenMs
        )
    }

    /**
     * منسّق المراحل الثلاث الحقيقية (قابل للاختبار):
     * 1) Quick Detect -> إظهار «تم اكتشاف سؤال برمجة» **قبل** قراءة النص.
     * 2) Read Text -> إظهار «تمت قراءة السؤال بنجاح» فقط بعد نجاح استخراج النص، ثم «جارٍ تحليل السؤال وحله...».
     * 3) Solve (text-only بدون صورة) -> إظهار الحل النهائي الكامل.
     */
    internal suspend fun runThreeStagePipeline(
        quickDetection: QuickDetectionResult,
        readFn: suspend (QuickDetectionResult) -> QuestionDetectionResult,
        solveFn: suspend (QuestionDetectionResult) -> ScreenScanResult,
        onDetected: (questionId: String) -> Unit,
        onReadingSucceeded: (questionId: String) -> Unit,
        onSolving: (questionId: String) -> Unit,
        onAnswerReady: (questionId: String, result: ScreenScanResult) -> Unit,
        onError: (questionId: String, message: String) -> Unit,
        isCurrent: () -> Boolean
    ): ScreenScanResult? {
        if (!isCurrent()) return null

        if (quickDetection.isKeyboardOpen) {
            return ScreenScanResult(
                hasProgrammingQuestion = quickDetection.hasProgrammingQuestion,
                isKeyboardOpen = true,
                isCurrentQuestionAnswered = false,
                userAnswerCheck = UserAnswerCheck.NONE,
                detectedUserInput = "",
                answers = emptyList(),
                questionFingerprint = quickDetection.questionId,
                analysisDurationMs = quickDetection.quickDetectDurationMs
            )
        }

        if (!quickDetection.hasProgrammingQuestion) {
            return null
        }

        val qId = quickDetection.questionId.ifBlank { "q_${System.currentTimeMillis()}" }

        // المرحلة 1: تظهر فوراً قبل بدء قراءة النص وقبل الحل
        onDetected(qId)

        val detection = readFn(quickDetection.copy(questionId = qId))
        if (!isCurrent()) return null

        if (!detection.readSucceeded || detection.questions.isEmpty()) {
            onError(qId, detection.errorMessage ?: "تعذّر قراءة نص السؤال بوضوح")
            return null
        }

        // المرحلة 2: تأكيد نجاح القراءة ثم عرض جارٍ التحليل والحل
        onReadingSucceeded(qId)
        if (!isCurrent()) return null
        onSolving(qId)

        val solved = solveFn(detection.copy(questionId = qId))
        if (!isCurrent()) return null

        if (solved.answers.isEmpty()) {
            onError(qId, "تعذّر استخراج حل مؤكد لهذا السؤال")
            return solved
        }

        // المرحلة 3: عرض الحل النهائي الكامل
        onAnswerReady(qId, solved)
        return solved
    }

    internal suspend fun runTwoStagePipeline(
        detectFn: suspend () -> QuestionDetectionResult,
        solveFn: suspend (QuestionDetectionResult) -> ScreenScanResult,
        onDetected: (questionId: String) -> Unit,
        onReadingSucceeded: (questionId: String) -> Unit,
        onSolving: (questionId: String) -> Unit,
        onAnswerReady: (questionId: String, result: ScreenScanResult) -> Unit,
        onError: (questionId: String, message: String) -> Unit,
        isCurrent: () -> Boolean
    ): ScreenScanResult? {
        val detection = detectFn()
        if (!isCurrent()) return null
        val quick = QuickDetectionResult(
            hasProgrammingQuestion = detection.hasProgrammingQuestion,
            isKeyboardOpen = detection.isKeyboardOpen,
            questionId = detection.questionId,
            quickDetectDurationMs = detection.detectDurationMs
        )
        return runThreeStagePipeline(
            quickDetection = quick,
            readFn = { detection },
            solveFn = solveFn,
            onDetected = onDetected,
            onReadingSucceeded = onReadingSucceeded,
            onSolving = onSolving,
            onAnswerReady = onAnswerReady,
            onError = onError,
            isCurrent = isCurrent
        )
    }

    internal fun parseQuickDetectionResponse(rawResponse: String): QuickDetectionResult {
        val trimmed = rawResponse.trim()
        if (trimmed.isBlank()) {
            return QuickDetectionResult(false, false, "")
        }
        val json = try {
            JSONObject(extractJsonObject(trimmed))
        } catch (e: JSONException) {
            Log.w(TAG, "Invalid quick detection JSON", e)
            return QuickDetectionResult(false, false, "")
        }
        return QuickDetectionResult(
            hasProgrammingQuestion = json.optBoolean("hasProgrammingQuestion", false),
            isKeyboardOpen = json.optBoolean("isKeyboardOpen", false),
            questionId = json.optString("questionId", "").trim()
        )
    }

    internal fun parseDetectionResponse(rawResponse: String): QuestionDetectionResult {
        val trimmed = rawResponse.trim()
        if (trimmed.isBlank()) {
            return QuestionDetectionResult(
                hasProgrammingQuestion = false,
                readSucceeded = false,
                isKeyboardOpen = false,
                questionId = "",
                questions = emptyList(),
                errorMessage = "استجابة فارغة أثناء قراءة السؤال"
            )
        }

        val jsonString = extractJsonObject(trimmed)
        val json = try {
            JSONObject(jsonString)
        } catch (e: JSONException) {
            Log.w(TAG, "Invalid detection JSON", e)
            return QuestionDetectionResult(
                hasProgrammingQuestion = false,
                readSucceeded = false,
                isKeyboardOpen = false,
                questionId = "",
                questions = emptyList(),
                errorMessage = "تعذّر قراءة بنية السؤال"
            )
        }

        val isKeyboardOpen = json.optBoolean("isKeyboardOpen", false)
        val rawId = json.optString("questionId", "").trim()
        val array = json.optJSONArray("questions")
        val extracted = mutableListOf<ExtractedQuestion>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val number = item.optInt("number", i + 1)
                val text = item.optString("questionText", "").trim()
                val isManual = item.optBoolean("isManualInput", false)
                if (text.isNotEmpty()) {
                    extracted.add(ExtractedQuestion(number = number, questionText = text, isManualInput = isManual))
                }
            }
        }
        val sorted = extracted.sortedBy { it.number }
        val hasQ = json.optBoolean("hasProgrammingQuestion", false) || sorted.isNotEmpty()
        val readOk = sorted.isNotEmpty()
        val resolvedId = rawId.ifBlank {
            if (sorted.isNotEmpty()) sorted.joinToString("|") { "q${it.number}:${it.questionText.hashCode()}" } else ""
        }

        return QuestionDetectionResult(
            hasProgrammingQuestion = hasQ,
            readSucceeded = readOk,
            isKeyboardOpen = isKeyboardOpen,
            questionId = resolvedId,
            questions = sorted,
            errorMessage = if (hasQ && !readOk) "تعذّر قراءة نص السؤال بوضوح" else null
        )
    }

    internal fun parseScreenScanResponse(
        rawResponse: String,
        fallbackQuestionId: String = ""
    ): ScreenScanResult {
        val trimmed = rawResponse.trim()
        if (trimmed.isBlank()) {
            return ScreenScanResult(false, false, false, UserAnswerCheck.UNKNOWN, "", emptyList(), fallbackQuestionId)
        }

        val jsonString = extractJsonObject(trimmed)
        val json = try {
            JSONObject(jsonString)
        } catch (e: JSONException) {
            Log.w(TAG, "Invalid JSON from vision model — returning safe UNKNOWN result", e)
            return ScreenScanResult(
                hasProgrammingQuestion = false,
                isKeyboardOpen = false,
                isCurrentQuestionAnswered = false,
                userAnswerCheck = UserAnswerCheck.UNKNOWN,
                detectedUserInput = "",
                answers = emptyList(),
                questionFingerprint = fallbackQuestionId
            )
        }

        val isKeyboardOpen = json.optBoolean("isKeyboardOpen", false)
        val isAnswered = json.optBoolean("isCurrentQuestionAnswered", false)
        val rawCheck = json.optString("userAnswerCheck", "NONE").trim().uppercase()
        val answerCheck = when (rawCheck) {
            "CORRECT" -> UserAnswerCheck.CORRECT
            "WRONG" -> UserAnswerCheck.WRONG
            "UNKNOWN" -> UserAnswerCheck.UNKNOWN
            "NONE" -> if (isAnswered) UserAnswerCheck.UNKNOWN else UserAnswerCheck.NONE
            else -> if (isAnswered) UserAnswerCheck.UNKNOWN else UserAnswerCheck.NONE
        }
        val rawUserInput = if (json.isNull("detectedUserInput")) "" else json.optString("detectedUserInput", "").trim()
        val detectedUserInput = if (rawUserInput == "null") "" else rawUserInput
        val array = json.optJSONArray("answers")
        val fingerprint = json.optString("questionFingerprint", fallbackQuestionId).trim()

        val parsed = mutableListOf<OrderedBubbleAnswer>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val number = item.optInt("number", i + 1)
                val shortText = item.optString("shortAnswer", "").trim()
                val isManual = item.optBoolean("isManualInput", false)
                val rawCopy = if (item.isNull("copyValue")) null else item.optString("copyValue").trim()
                val copyValue = rawCopy?.takeIf { it.isNotEmpty() && it != "null" }
                if (shortText.isNotEmpty() || copyValue != null) {
                    parsed.add(
                        OrderedBubbleAnswer(
                            number = number,
                            shortText = shortText.ifEmpty { copyValue ?: "" },
                            codeSnippet = if (isManual) copyValue else null,
                            isManualInput = isManual,
                            copyValue = copyValue ?: shortText
                        )
                    )
                }
            }
        }

        val hasQuestion = json.optBoolean("hasProgrammingQuestion", false) || parsed.isNotEmpty()

        return ScreenScanResult(
            hasProgrammingQuestion = hasQuestion,
            isKeyboardOpen = isKeyboardOpen,
            isCurrentQuestionAnswered = isAnswered || answerCheck == UserAnswerCheck.CORRECT || answerCheck == UserAnswerCheck.WRONG,
            userAnswerCheck = answerCheck,
            detectedUserInput = detectedUserInput,
            answers = parsed.sortedBy { it.number },
            questionFingerprint = fingerprint
        )
    }

    private fun extractJsonObject(trimmed: String): String {
        return if (trimmed.startsWith("{")) {
            trimmed
        } else {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start in 0 until end) trimmed.substring(start, end + 1) else trimmed
        }
    }
}
