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
private const val QUICK_DETECT_PRIMARY_TIMEOUT_MS = 10_000L
private const val QUICK_DETECT_FALLBACK_TIMEOUT_MS = 12_000L
private const val DETECT_PRIMARY_TIMEOUT_MS = 9_500L
private const val DETECT_FALLBACK_TIMEOUT_MS = 11_000L
private const val SOLVE_PRIMARY_TIMEOUT_MS = 12_000L
private const val SOLVE_FALLBACK_TIMEOUT_MS = 15_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("(?:^|\\b(?:http|status|code|error)\\s*[:=]?\\s*|\\b)(?:408|429|503|504)(?:\\b|$)")
private val MODEL_NOT_FOUND_HTTP_REGEX = Regex("(?:^|\\b(?:http|status|code|error)\\s*[:=]?\\s*|\\b)404(?:\\b|$)")
private val AUTH_OR_PERM_HTTP_REGEX = Regex("(?:^|\\b(?:http|status|code|error)\\s*[:=]?\\s*|\\b)(?:401|403)(?:\\b|$)")
private val BAD_REQUEST_HTTP_REGEX = Regex("(?:^|\\b(?:http|status|code|error)\\s*[:=]?\\s*|\\b)400(?:\\b|$)")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
    "timed out",
    "timeout"
)
private val MODEL_UNAVAILABLE_PHRASES = listOf(
    "not found",
    "model not found",
    "is not found for api version",
    "no longer available",
    "deprecated"
)
private val MODEL_CONFIG_ERROR_PHRASES = listOf(
    "thinking",
    "not supported",
    "unsupported"
)

internal enum class AiFailureAction {
    RETRY_THEN_FALLBACK,
    IMMEDIATE_FALLBACK,
    FAIL_FAST
}

enum class UserAnswerCheck {
    NONE,
    CORRECT,
    WRONG,
    UNKNOWN
}

data class ExtractedQuestion(
    val number: Int,
    val questionText: String,
    val isManualInput: Boolean = false,
    val category: QuestionCategory = QuestionCategory.UNKNOWN,
    val hasDiagramOrTable: Boolean = false,
    val isMultiStep: Boolean = false,
    val unreadableReason: String? = null
)

data class QuickDetectionResult(
    val hasProgrammingQuestion: Boolean,
    val isKeyboardOpen: Boolean,
    val questionId: String,
    val quickDetectDurationMs: Long = 0L,
    val modelUsed: String = "",
    val hasQuestionPrompt: Boolean = hasProgrammingQuestion,
    val hasAnswerAreaOrChoices: Boolean = hasProgrammingQuestion,
    val isChatOrMessagingOrFeed: Boolean = false
)

data class QuestionDetectionResult(
    val hasProgrammingQuestion: Boolean,
    val readSucceeded: Boolean,
    val isKeyboardOpen: Boolean,
    val questionId: String,
    val questions: List<ExtractedQuestion>,
    val detectDurationMs: Long = 0L,
    val errorMessage: String? = null,
    val primaryCategory: QuestionCategory = QuestionCategory.UNKNOWN,
    val needsBetterCapture: Boolean = false,
    val modelUsed: String = ""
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
    val timeToFirstTokenMs: Long = 0L,
    val category: QuestionCategory = QuestionCategory.UNKNOWN,
    val explanation: String? = null,
    val hasUncertainInfo: Boolean = false,
    val modelUsed: String = "",
    val escalated: Boolean = false,
    val verified: Boolean = false,
    val usedFallback: Boolean = false
)

/**
 * محلل الشاشة متعدد المراحل عبر Firebase AI Logic (Gemini) مع ModelRouter وPipelineMetrics:
 * 1) Quick Detect (خفيف وسريع): إظهار فقاعة الاكتشاف فوراً.
 * 2) Direct Multimodal Extract (gemini-4-hydrogen): قراءة كاملة لجميع أنواع الأسئلة دون OCR ضعيف.
 * 3) Adaptive Solve + Conditional Escalation (نص فقط، بدون إعادة إرسال الصورة): حل سريع ومُتحقق منه ضمن < 30 ثانية.
 */
class GeminiTrainingAssistant(
    internal val modelRouter: ModelRouter = ModelRouter(),
    internal val metrics: PipelineMetrics = PipelineMetrics(),
    internal val openRouterProvider: OpenRouterProvider = OpenRouterProvider(),
    internal val usageTracker: AIUsageTracker = AIUsageTracker(),
    internal val questionSessionManager: QuestionSessionManager = QuestionSessionManager(),
    internal val answerValidator: AnswerValidator = AnswerValidator()
) {

    // ---------- المرحلة 1: Quick Detect صارم (يرفض المحادثات والكود المعزول) ----------
    private val quickDetectSchema = Schema.obj(
        properties = mapOf(
            "hasProgrammingQuestion" to Schema.boolean(
                description = "true فقط إذا ظهر سؤال برمجة أو تدريب تعليمي حقيقي ومكتمل بسياق واضح، وليس محادثة أو كوداً معزولاً أو منشوراً عادياً."
            ),
            "isKeyboardOpen" to Schema.boolean(
                description = "true إذا كانت لوحة المفاتيح مفتوحة حالياً."
            ),
            "questionId" to Schema.string(
                description = "معرّف نصي قصير يصف محتوى السؤال المحدد (مثل q_js_slice_alex) وليس رقماً عاماً مثل q1."
            ),
            "hasQuestionPrompt" to Schema.boolean(
                description = "true فقط إذا وجد نص سؤال صريح أو طلب حل/حساب/اختيار/تصحيح واضح (شرط إلزامي لقبول السؤال)."
            ),
            "hasAnswerAreaOrChoices" to Schema.boolean(
                description = "true إذا وجدت اختيارات متعددة أو حقل إدخال إجابة أو زر تحقق/إرسال (إشارة داعمة إضافية)."
            ),
            "isChatOrMessagingOrFeed" to Schema.boolean(
                description = "true إذا كانت الشاشة محادثة/رسائل، خلاصة اجتماعية، إشعارات، إعدادات أو تطبيقاً عادياً ليس صفحة سؤال."
            )
        )
    )

    // ---------- المرحلة 2: Direct Multimodal Question Extraction ----------
    private val detectSchema = Schema.obj(
        properties = mapOf(
            "hasProgrammingQuestion" to Schema.boolean(
                description = "true إذا ظهر سؤال تدريبي أو تعليمي واضح ومكتمل على الشاشة (برمجة، رياضيات، جبر، هندسة، فيزياء، كيمياء، أحياء، عربي، إنجليزي، اختيار من متعدد، مخطط أو جدول)."
            ),
            "isKeyboardOpen" to Schema.boolean(
                description = "true إذا كانت لوحة المفاتيح على الشاشة مفتوحة حالياً."
            ),
            "questionId" to Schema.string(
                description = "معرّف نصي قصير وثابت للسؤال الظاهر حالياً (مثل q_js_slice_alex أو q_math_linear_1)."
            ),
            "primaryCategory" to Schema.string(
                description = "تصنيف السؤال الرئيسي: MATHEMATICS أو ALGEBRA_GEOMETRY أو PHYSICS أو CHEMISTRY أو BIOLOGY_SCIENCE أو ARABIC_LANGUAGE أو ENGLISH_LANGUAGE أو THEORY أو MULTIPLE_CHOICE أو PROGRAMMING أو CODE_DEBUGGING أو SCREENSHOT_BASED أو DIAGRAM_IMAGE.",
                nullable = true
            ),
            "needsBetterCapture" to Schema.boolean(
                description = "true فقط إذا كان جزء أساسي من السؤال مقصوصاً أو غير مقروء ولا يمكن استخراجه بدون تخمين."
            ),
            "questions" to Schema.array(
                description = "جميع الأسئلة الظاهرة كاملة ومرتبة من 1 إلى N مع نص السؤال والكود والرموز الرياضية والجداول والمخططات وجميع الاختيارات.",
                items = Schema.obj(
                    properties = mapOf(
                        "number" to Schema.integer(description = "رقم السؤال على الشاشة (1، 2، 3...)."),
                        "questionText" to Schema.string(
                            description = "نص السؤال كاملاً مع الكود/المعادلات/الوحدات/الاختيارات/إجابة الطالب إن وجدت، دون حل أو تخمين."
                        ),
                        "isManualInput" to Schema.boolean(
                            description = "true فقط إذا كان السؤال يتطلب كتابة نص أو كود أو قيمة رقمية داخل حقل إدخال."
                        ),
                        "category" to Schema.string(
                            description = "فئة السؤال الفرعية إن أمكن.",
                            nullable = true
                        ),
                        "hasDiagramOrTable" to Schema.boolean(
                            description = "true إذا احتوى السؤال على رسم بياني أو شكل أو جدول."
                        ),
                        "isMultiStep" to Schema.boolean(
                            description = "true إذا تطلب السؤال أكثر من خطوة حسابية أو تتبّع برمجي مركّب."
                        )
                    ),
                    optionalProperties = listOf("category")
                )
            )
        ),
        optionalProperties = listOf("primaryCategory")
    )

    // ---------- المرحلة 3: Adaptive Solve + Verification (نص فقط بدون إعادة إرسال الصورة) ----------
    private val solveSchema = Schema.obj(
        properties = mapOf(
            "traceCheck" to Schema.string(
                description = "تتبّع وتحقق داخلي دقيق (لا يُعرض): احسب كل خطوة بالترتيب — الرياضيات (الأقواس، الإشارات، الوحدات، التقريب)، البرمجة (المتغيرات، slice 0-based، الأنواع، الحالات الحدية)، الاختيارات (مقارنة كل خيار بالسؤال كاملاً)."
            ),
            "explanation" to Schema.string(
                description = "شرح مختصر ومفيد (جملة واحدة قصيرة فقط) لسبب صحة الإجابة، يُستخدم عند الحاجة في تنبيه الخطأ.",
                nullable = true
            ),
            "hasUncertainInfo" to Schema.boolean(
                description = "true إذا كان هناك غموض أو معلومة مفقودة أو احتمال عدم يقين في الحل."
            ),
            "userAnswerCheck" to Schema.string(
                description = "حالة اختيار أو إدخال الطالب مقارنة بالإجابة الصحيحة: NONE أو CORRECT أو WRONG أو UNKNOWN."
            ),
            "detectedUserInput" to Schema.string(
                description = "النص أو الاختيار الذي اختاره أو كتبه الطالب حالياً (فارغ إذا لم يرسل أو يختر بعد).",
                nullable = true
            ),
            "isCurrentQuestionAnswered" to Schema.boolean(
                description = "true إذا كان الطالب قد اختار أو أرسل إجابة واضحة للسؤال النشط."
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
        ),
        optionalProperties = listOf("explanation")
    )

    private fun createDetectModel(spec: ModelSpec): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = spec.modelId,
            systemInstruction = content {
                text(
                    "مهمتك الوحيدة هي اكتشاف وقراءة الأسئلة التعليمية والبرمجية من الصورة بدقة تامة، **ولا تقم بحلها**.\n" +
                        "1. تحقق إن كانت لوحة المفاتيح مفتوحة (isKeyboardOpen).\n" +
                        "2. اعتبر hasProgrammingQuestion = true إذا ظهر سؤال واضح ومكتمل (برمجة، رياضيات، جبر، هندسة، فيزياء، كيمياء، أحياء، عربي، إنجليزي، اختيار من متعدد، مخططات أو جداول).\n" +
                        "3. استخرج نص كل سؤال كاملاً بالترتيب (1، 2، 3...) بما يشمل المعادلات والرموز والوحدات والجداول والأكواد وجميع الاختيارات وإجابة الطالب المحددة أو المكتوبة إن وجدت.\n" +
                        "4. إذا كان جزء أساسي مقصوصاً أو غير مقروء فاضبط needsBetterCapture = true ولا تخمّن المفقود.\n" +
                        "5. أعطِ questionId ثابتاً وقصيراً يعتمد على محتوى السؤال."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = detectSchema
                maxOutputTokens = spec.maxOutputTokens
                thinkingConfig = thinkingConfig {
                    thinkingLevel = modelRouter.safeThinkingLevel(spec.modelId, spec.thinkingLevel)
                }
            }
        )

    private fun createSolveModel(spec: ModelSpec): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = spec.modelId,
            systemInstruction = content {
                text(
                    "أنت محرك حل وتحقق تعليمي وبرمجي فائق الدقة لتطبيق Siprex (مساعد توفاس وسبريكس).\n" +
                        "1. تستقبل نص السؤال المستخرج بالفعل — احسب الإجابة الدقيقة لكل سؤال بالترتيب (1 ثم 2...).\n" +
                        "2. في traceCheck تحقق خطوة بخطوة قبل اعتماد النتيجة:\n" +
                        "   - البرمجة: تتبّع المتغيرات وslice (0-based) والأنواع والحالات الحدية ودمج النصوص كاملاً (`Alex_9`).\n" +
                        "   - الرياضيات/الفيزياء/الكيمياء: تحقق من الإشارات والأقواس والوحدات والأعداد العشرية الدقيقة (`3.60`).\n" +
                        "   - اللغة/النظري/الاختيارات: قارن جميع الخيارات بالسؤال كاملاً وأعد قيمة الإجابة الفعلية فقط بدون رقم الاختيار.\n" +
                        "   - الإدخال اليدوي/الأكواد: أعد القيمة الكاملة الحساسة لحالة الأحرف وفواصل الأسطر في shortAnswer و copyValue.\n" +
                        "3. إذا كانت هناك معلومة ناقصة أو عدم يقين فاضبط hasUncertainInfo = true ولا تختلق إجابة.\n" +
                        "4. حدد userAnswerCheck بدقة: NONE أو CORRECT أو WRONG أو UNKNOWN (لا ترجع CORRECT دون تأكد)." +
                        WebFundamentalsKnowledge.SYSTEM_RULES
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = solveSchema
                maxOutputTokens = spec.maxOutputTokens
                thinkingConfig = thinkingConfig {
                    thinkingLevel = modelRouter.safeThinkingLevel(spec.modelId, spec.thinkingLevel)
                }
            }
        )

    private fun createQuickDetectModel(spec: ModelSpec): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = spec.modelId,
            systemInstruction = content {
                text(
                    "مهمتك الوحيدة والفورية: تحقّق إن كانت الشاشة تعرض سؤالاً برمجياً أو تعليمياً أو تدريبياً من أي نوع.\n" +
                        "- أعد hasProgrammingQuestion = true و hasQuestionPrompt = true فوراً عند وجود أي سؤال برمجة، تتبّع كود، استخراج ناتج، تصحيح خطأ، إكمال كود، اختبار برمجي/تعليمي على منصة ويب أو تطبيق (مثل Tofas وSprix وغيرها)، اختيار من متعدد، رياضيات، أو مهمة برمجية مع خيارات أو حقل إدخال أو زر تحقق/إرسال.\n" +
                        "- اعتبر وجود عنوان تمرين أو نص مشكلة برمجية أو مقطع كود مصحوباً بسؤال أو خيارات أو حقل كتابة/إجابة سؤالاً مكتملاً وصالحاً (hasQuestionPrompt = true) حتى لو لم ينتهِ بعلامة استفهام.\n" +
                        "- اضبط hasAnswerAreaOrChoices = true عند وجود اختيارات أو حقل إدخال أو زر إرسال/تحقق.\n" +
                        "- أعد hasProgrammingQuestion = false و isChatOrMessagingOrFeed = true فقط إذا كانت الشاشة بوضوح تطبيق مراسلة/دردشة، منشوراً اجتماعياً، إشعارات، إعدادات الهاتف، أو شاشة لا تحتوي على أي سؤال أو تمرين.\n" +
                        "- لا تستخرج النص ولا تحل السؤال."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = quickDetectSchema
                maxOutputTokens = spec.maxOutputTokens
                thinkingConfig = thinkingConfig {
                    thinkingLevel = modelRouter.safeThinkingLevel(spec.modelId, spec.thinkingLevel)
                }
            }
        )

    // Quick Detect (LIGHTWEIGHT): أسرع استجابة لإظهار فقاعة الاكتشاف فوراً
    private val quickDetectDecision by lazy { modelRouter.selectForQuickDetection() }
    private val primaryQuickDetectModel by lazy { createQuickDetectModel(quickDetectDecision.primary) }
    private val fallbackQuickDetectModel by lazy { createQuickDetectModel(quickDetectDecision.fallback) }

    // Direct Multimodal Extract (PRIMARY_MULTIMODAL): إرسال الصورة مباشرة إلى النموذج القوي
    private val extractDecision by lazy { modelRouter.selectForExtraction() }
    private val primaryDetectModel by lazy { createDetectModel(extractDecision.primary) }
    private val fallbackDetectModel by lazy { createDetectModel(extractDecision.fallback) }

    // Solve Models (مُعدة عبر ModelRouter مع تخزين كسول لإعادة الاستخدام وتقليل زمن التهيئة)
    private val standardSolveDecision by lazy { modelRouter.selectForSolving(QuestionCategory.PROGRAMMING) }
    private val advancedSolveDecision by lazy { modelRouter.selectForSolving(QuestionCategory.CODE_DEBUGGING) }
    private val primarySolveModel by lazy { createSolveModel(standardSolveDecision.primary) }
    private val fallbackSolveModel by lazy { createSolveModel(standardSolveDecision.fallback) }
    private val advancedSolveModel by lazy { createSolveModel(advancedSolveDecision.primary) }

    internal val orchestrator: AIOrchestrator by lazy {
        AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap): QuickDetectionResult =
                    detectProgrammingQuestionPrimary(screenshot)

                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String): QuestionDetectionResult =
                    readQuestionTextPrimary(screenshot, knownQuestionId)

                override suspend fun solveQuestions(
                    detection: QuestionDetectionResult,
                    activeQuestionHint: String?
                ): ScreenScanResult = solveExtractedQuestionsPrimary(detection, activeQuestionHint)
            },
            openRouterTransport = openRouterProvider,
            parseQuickFn = ::parseQuickDetectionResponse,
            parseDetectFn = ::parseDetectionResponse,
            parseSolveFn = ::parseScreenScanResponse,
            metrics = metrics,
            usageTracker = usageTracker,
            validator = answerValidator
        )
    }

    internal fun classifyAiFailure(e: Exception): AiFailureAction {
        if (e is CancellationException) {
            throw e
        }
        if (e is RequestTimeoutException || e is QuotaExceededException || e is java.io.IOException) {
            return AiFailureAction.RETRY_THEN_FALLBACK
        }
        val cause = e.cause
        if (cause is RequestTimeoutException || cause is QuotaExceededException || cause is java.io.IOException) {
            return AiFailureAction.RETRY_THEN_FALLBACK
        }
        val message = e.message.orEmpty().lowercase()
        if ("app check" in message || AUTH_OR_PERM_HTTP_REGEX.containsMatchIn(message)) {
            return AiFailureAction.FAIL_FAST
        }
        if (MODEL_NOT_FOUND_HTTP_REGEX.containsMatchIn(message) ||
            MODEL_UNAVAILABLE_PHRASES.any { phrase -> phrase in message }
        ) {
            return AiFailureAction.IMMEDIATE_FALLBACK
        }
        if (BAD_REQUEST_HTTP_REGEX.containsMatchIn(message)) {
            return if (MODEL_CONFIG_ERROR_PHRASES.any { phrase -> phrase in message }) {
                AiFailureAction.IMMEDIATE_FALLBACK
            } else {
                AiFailureAction.FAIL_FAST
            }
        }
        if (e is ServerException ||
            cause is ServerException ||
            TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
            TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        ) {
            return AiFailureAction.RETRY_THEN_FALLBACK
        }
        return AiFailureAction.FAIL_FAST
    }

    internal fun isTransientAiFailure(e: Exception): Boolean {
        return classifyAiFailure(e) == AiFailureAction.RETRY_THEN_FALLBACK
    }

    internal fun verifyUserAnswer(
        expectedAnswer: String,
        detectedUserInput: String,
        modelCheck: UserAnswerCheck,
        isManualCodeInput: Boolean = false
    ): UserAnswerCheck {
        val expected = expectedAnswer.trim()
        val actual = detectedUserInput.trim()
        if (expected.isEmpty() || actual.isEmpty()) {
            return modelCheck
        }
        if (actual == expected) {
            return UserAnswerCheck.CORRECT
        }
        // تكافؤ رقمي دقيق (مثل 3.60 == 3.6 أو 0.50 == 0.5)
        val expectedNum = expected.toBigDecimalOrNull()
        val actualNum = actual.toBigDecimalOrNull()
        if (expectedNum != null && actualNum != null) {
            return if (expectedNum.compareTo(actualNum) == 0) {
                UserAnswerCheck.CORRECT
            } else {
                UserAnswerCheck.WRONG
            }
        }
        // للإدخال اليدوي/الكود: الحفاظ على حساسية حالة الأحرف (مثل Alex_9 ≠ alex_9)
        if (!isManualCodeInput) {
            val normalizedExpected = expected.replace(Regex("\\s+"), " ").lowercase()
            val normalizedActual = actual.replace(Regex("\\s+"), " ").lowercase()
            if (normalizedExpected == normalizedActual) {
                return UserAnswerCheck.CORRECT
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
        isTransient: ((Exception) -> Boolean)? = null,
        classifyFailure: (Exception) -> AiFailureAction = ::classifyAiFailure,
        totalDeadlineMs: Long = (primaryTimeoutMs * maxPrimaryAttempts.coerceAtLeast(1)) + fallbackTimeoutMs + 2_000L
    ): T {
        val safeAttempts = maxPrimaryAttempts.coerceAtLeast(1)
        val startedAtNs = System.nanoTime()
        for (attempt in 0 until safeAttempts) {
            val elapsedMs = ((System.nanoTime() - startedAtNs) / 1_000_000L).coerceAtLeast(0L)
            val remainingBudgetMs = totalDeadlineMs - elapsedMs
            if (remainingBudgetMs <= 0L) {
                Log.w(TAG, "Total AI deadline exceeded before attempt ${attempt + 1} — trying fallback")
                break
            }
            val attemptTimeoutMs = primaryTimeoutMs.coerceAtMost(remainingBudgetMs)
            try {
                return withTimeout(attemptTimeoutMs) { primaryCall() }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Primary model timed out (attempt ${attempt + 1}/$safeAttempts)", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val action = if (isTransient != null) {
                    if (isTransient(e)) AiFailureAction.RETRY_THEN_FALLBACK else AiFailureAction.FAIL_FAST
                } else {
                    classifyFailure(e)
                }
                when (action) {
                    AiFailureAction.FAIL_FAST -> throw e
                    AiFailureAction.IMMEDIATE_FALLBACK -> {
                        Log.w(TAG, "Primary model unavailable/incompatible — switching immediately to fallback", e)
                        break
                    }
                    AiFailureAction.RETRY_THEN_FALLBACK -> {
                        Log.w(TAG, "Primary model transient error (attempt ${attempt + 1}/$safeAttempts)", e)
                    }
                }
            }
            if (attempt < safeAttempts - 1) {
                val backoffMs = (baseRetryDelayMs * (1L shl attempt)).coerceAtMost(2_000L)
                delayFn(backoffMs)
            }
        }
        val elapsedBeforeFallback = ((System.nanoTime() - startedAtNs) / 1_000_000L).coerceAtLeast(0L)
        val effectiveFallbackTimeout = (totalDeadlineMs - elapsedBeforeFallback)
            .coerceIn(1L, fallbackTimeoutMs.coerceAtLeast(1L))
        return withTimeout(effectiveFallbackTimeout) { fallbackCall() }
    }

    /**
     * المرحلة 1: اكتشاف سريع عبر AIOrchestrator (Gemini الأساسي أولاً ثم التبديل التلقائي عند تعذر الحصة/المعدل).
     */
    suspend fun detectProgrammingQuestion(screenshot: Bitmap): QuickDetectionResult {
        return orchestrator.detectQuestion(screenshot)
    }

    internal suspend fun detectProgrammingQuestionPrimary(screenshot: Bitmap): QuickDetectionResult {
        val startedAtNs = System.nanoTime()
        val prompt = content {
            image(screenshot)
            text(
                "هل يوجد سؤال برمجة أو تدريب تعليمي أو تمرين كود على الشاشة (بما في ذلك منصات الويب والمحررات)؟ " +
                    "وهل لوحة المفاتيح مفتوحة؟ أعد جميع الحقول المطلوبة: " +
                    "hasProgrammingQuestion و hasQuestionPrompt و hasAnswerAreaOrChoices و isChatOrMessagingOrFeed و isKeyboardOpen و questionId."
            )
        }

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 1,
            baseRetryDelayMs = 250L,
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
                "hasPrompt=${parsed.hasQuestionPrompt} hasChoices=${parsed.hasAnswerAreaOrChoices} " +
                "isChat=${parsed.isChatOrMessagingOrFeed} kbd=${parsed.isKeyboardOpen} id=${parsed.questionId}"
        )
        return parsed
    }

    /**
     * المرحلة 2 (منفصلة): قراءة واستخراج نص السؤال عبر AIOrchestrator مع دعم التحويل الاحتياطي.
     */
    suspend fun readQuestionText(
        screenshot: Bitmap,
        knownQuestionId: String = ""
    ): QuestionDetectionResult {
        return orchestrator.readQuestions(screenshot, knownQuestionId)
    }

    internal suspend fun readQuestionTextPrimary(
        screenshot: Bitmap,
        knownQuestionId: String = ""
    ): QuestionDetectionResult {
        val startedAtNs = System.nanoTime()
        val prompt = content {
            image(screenshot)
            text(
                "استخرج نص كل سؤال برمجة أو تدريب ظاهر كاملاً بالترتيب مع الكود والاختيارات بدقة. " +
                    "لا تقم بحل السؤال."
            )
        }

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 1,
            baseRetryDelayMs = 300L,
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
     * المرحلة 3: حل الأسئلة عبر AIOrchestrator مع ذاكرة مؤقتة للأسئلة المتكررة والتحويل المتوازي عند تعذّر Gemini الأساسي.
     */
    suspend fun solveExtractedQuestions(
        detection: QuestionDetectionResult,
        activeQuestionHint: String? = null
    ): ScreenScanResult {
        if (activeQuestionHint.isNullOrBlank() && detection.questionId.startsWith("cf_")) {
            questionSessionManager.getCachedSolution(detection.questionId)?.let { cached ->
                Log.d(TAG, "Cache hit for verified solution ${detection.questionId}")
                return cached
            }
        }
        val solved = orchestrator.solveQuestions(detection, activeQuestionHint)
        if (activeQuestionHint.isNullOrBlank() &&
            solved.answers.isNotEmpty() &&
            !solved.hasUncertainInfo &&
            detection.questionId.startsWith("cf_")
        ) {
            questionSessionManager.cacheVerifiedSolution(detection.questionId, solved)
        }
        return solved
    }

    internal suspend fun solveExtractedQuestionsPrimary(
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

        val firstQuestion = detection.questions.firstOrNull()
        val category = if (detection.primaryCategory != QuestionCategory.UNKNOWN) {
            detection.primaryCategory
        } else {
            firstQuestion?.category ?: QuestionCategory.UNKNOWN
        }
        val isMultiStep = detection.questions.any { it.isMultiStep }
        val hasDiagramOrTable = detection.questions.any { it.hasDiagramOrTable }
        val decision = modelRouter.selectForSolving(
            category = category,
            isMultiStep = isMultiStep,
            hasDiagramOrTable = hasDiagramOrTable
        )

        val startedAtNs = System.nanoTime()
        var firstTokenMs = 0L
        var usedFallback = false
        var activeModelId = decision.primary.modelId
        val promptText = "حل الأسئلة التالية بدقة وتحقق من الناتج قبل إعادته بالترتيب:\n\n$formattedQuestions$hintText"

        suspend fun streamFrom(model: GenerativeModel): String {
            val buf = StringBuilder()
            model.generateContentStream(promptText).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    if (firstTokenMs == 0L) {
                        firstTokenMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                    }
                    buf.append(delta)
                }
            }
            return buf.toString()
        }

        val initialPrimary = if (decision.tier == ModelTier.ADVANCED_REASONING) {
            advancedSolveModel
        } else {
            primarySolveModel
        }

        val rawResponse = executeWithRetryAndFallback(
            maxPrimaryAttempts = 1,
            baseRetryDelayMs = 300L,
            primaryTimeoutMs = decision.primary.timeoutMs,
            fallbackTimeoutMs = decision.fallback.timeoutMs,
            primaryCall = {
                activeModelId = decision.primary.modelId
                streamFrom(initialPrimary)
            },
            fallbackCall = {
                usedFallback = true
                activeModelId = decision.fallback.modelId
                streamFrom(fallbackSolveModel)
            }
        ).trim()

        var parsedResult = parseScreenScanResponse(rawResponse, fallbackQuestionId = detection.questionId)
            .copy(
                category = category,
                modelUsed = activeModelId,
                usedFallback = usedFallback
            )
        var escalated = false

        // تصعيد حتمي لمرة واحدة فقط عند الحاجة الفعلية (نقص/عدم يقين/إجابة UNKNOWN)
        if (decision.tier != ModelTier.ADVANCED_REASONING &&
            modelRouter.shouldEscalate(parsedResult, category, parsedResult.hasUncertainInfo)
        ) {
            currentCoroutineContext().ensureActive()
            val escDecision = modelRouter.selectForSolving(
                category = category,
                isMultiStep = true,
                hasDiagramOrTable = hasDiagramOrTable,
                previousVerificationFailed = true
            )
            try {
                val escRaw = withTimeout(escDecision.primary.timeoutMs) {
                    streamFrom(advancedSolveModel)
                }.trim()
                val escParsed = parseScreenScanResponse(escRaw, fallbackQuestionId = detection.questionId)
                if (escParsed.answers.isNotEmpty()) {
                    parsedResult = escParsed.copy(
                        category = category,
                        modelUsed = escDecision.primary.modelId,
                        escalated = true,
                        verified = !escParsed.hasUncertainInfo,
                        usedFallback = usedFallback
                    )
                    escalated = true
                } else {
                    metrics.recordVerificationFailure()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Advanced reasoning escalation skipped due to error", e)
                metrics.recordVerificationFailure()
            }
        }

        val totalMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        Log.d(TAG, "Stage3 Solve: model=${parsedResult.modelUsed} cat=$category ms=${totalMs} ttft=${firstTokenMs} esc=$escalated fb=$usedFallback")

        val isManual = detection.questions.any { it.isManualInput } || parsedResult.answers.any { it.isManualInput }
        val verifiedCheck = if (!activeQuestionHint.isNullOrBlank()) {
            verifyUserAnswer(
                expectedAnswer = activeQuestionHint,
                detectedUserInput = parsedResult.detectedUserInput,
                modelCheck = parsedResult.userAnswerCheck,
                isManualCodeInput = isManual
            )
        } else {
            parsedResult.userAnswerCheck
        }

        val resolvedHasQuestion = detection.hasProgrammingQuestion || parsedResult.answers.isNotEmpty()
        metrics.recordSample(
            PipelineTimingSample(
                totalDurationMs = totalMs,
                modelUsed = parsedResult.modelUsed,
                usedFallback = usedFallback
            )
        )

        return parsedResult.copy(
            hasProgrammingQuestion = resolvedHasQuestion,
            userAnswerCheck = verifiedCheck,
            analysisDurationMs = totalMs,
            timeToFirstTokenMs = firstTokenMs,
            verified = parsedResult.answers.isNotEmpty() && !parsedResult.hasUncertainInfo,
            escalated = escalated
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
        isCurrent: () -> Boolean,
        onQuestionIdResolved: (provisionalId: String, canonicalId: String) -> Unit = { _, _ -> }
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

        if (!isValidDetectedQuestion(quickDetection)) {
            return null
        }

        val provisionalId = quickDetection.questionId.ifBlank { "q_${System.currentTimeMillis()}" }

        // المرحلة 1: تظهر فوراً قبل بدء قراءة النص وقبل الحل
        onDetected(provisionalId)

        val detection = readFn(quickDetection.copy(questionId = provisionalId))
        if (!isCurrent()) return null

        if (!detection.readSucceeded || detection.questions.isEmpty()) {
            onError(provisionalId, detection.errorMessage ?: "تعذّر قراءة نص السؤال بوضوح")
            return null
        }

        // ترقية المعرّف المؤقت (بصمة الإطار) إلى بصمة المحتوى الدلالية الحقيقية (cf_...) إن وُجدت
        val canonicalId = detection.questionId.ifBlank { provisionalId }
        if (canonicalId != provisionalId) {
            onQuestionIdResolved(provisionalId, canonicalId)
        }

        // المرحلة 2: تأكيد نجاح القراءة ثم إخفاء الفقاعة تماماً أثناء التحليل والحل
        onReadingSucceeded(canonicalId)
        if (!isCurrent()) return null
        onSolving(canonicalId)

        val solved = solveFn(detection.copy(questionId = canonicalId))
        if (!isCurrent()) return null

        if (solved.answers.isEmpty()) {
            onError(canonicalId, "تعذّر استخراج حل مؤكد لهذا السؤال")
            return solved
        }

        // المرحلة 3: عرض الحل النهائي الكامل
        onAnswerReady(canonicalId, solved)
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

    /**
     * السياسة الموحّدة للتحقق من وجود سؤال تعليمي/برمجي حقيقي:
     * - يرفض الشاشات غير السؤال، لوحة المفاتيح المفتوحة، المحادثات/المنشورات/الرسائل.
     * - يشترط وجود نص سؤال أو مهمة تعليمية صريحة (hasQuestionPrompt == true).
     * - حقل الإجابة/الاختيارات (hasAnswerAreaOrChoices) داعم وليس بديلاً عن نص السؤال، ولا يمنع الأسئلة المفتوحة المشروعة.
     */
    internal fun isValidDetectedQuestion(quick: QuickDetectionResult): Boolean {
        if (!quick.hasProgrammingQuestion) return false
        if (quick.isKeyboardOpen) return false
        if (quick.isChatOrMessagingOrFeed) return false
        if (!quick.hasQuestionPrompt) return false
        return true
    }

    /**
     * بصمة محتوى ثابتة ومستقلة عن المعرّفات العامة التي قد يعيدها النموذج (مثل "q1").
     */
    internal fun buildContentFingerprint(questions: List<ExtractedQuestion>): String {
        if (questions.isEmpty()) return ""
        val normalized = questions
            .sortedBy { it.number }
            .joinToString("|") { q ->
                val cleanText = q.questionText.lowercase().replace(Regex("\\s+"), " ").trim()
                "${q.number}:$cleanText"
            }
        val hash = normalized.fold(1125899906842597L) { acc, ch -> acc * 31L + ch.code }
        return "cf_${questions.size}_${java.lang.Long.toUnsignedString(hash, 36)}"
    }

    internal fun parseQuickDetectionResponse(rawResponse: String): QuickDetectionResult {
        val trimmed = rawResponse.trim()
        if (trimmed.isBlank()) {
            return QuickDetectionResult(false, false, "")
        }
        val json = try {
            JSONObject(extractJsonObject(trimmed))
        } catch (e: JSONException) {
            Log.w(TAG, "Invalid quick detection JSON (len=${trimmed.length}): ${trimmed.take(180)}", e)
            return QuickDetectionResult(false, false, "")
        }
        val rawHasQ = json.optBoolean("hasProgrammingQuestion", false)
        val isKeyboardOpen = json.optBoolean("isKeyboardOpen", false)
        val isChat = json.optBoolean("isChatOrMessagingOrFeed", false)
        val hasPrompt = if (json.has("hasQuestionPrompt")) json.optBoolean("hasQuestionPrompt", false) else rawHasQ
        val hasChoices = if (json.has("hasAnswerAreaOrChoices")) json.optBoolean("hasAnswerAreaOrChoices", false) else rawHasQ
        val parsed = QuickDetectionResult(
            hasProgrammingQuestion = rawHasQ,
            isKeyboardOpen = isKeyboardOpen,
            questionId = json.optString("questionId", "").trim(),
            hasQuestionPrompt = hasPrompt,
            hasAnswerAreaOrChoices = hasChoices,
            isChatOrMessagingOrFeed = isChat
        )
        return parsed.copy(hasProgrammingQuestion = isValidDetectedQuestion(parsed))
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
        val needsBetterCapture = json.optBoolean("needsBetterCapture", false)
        val primaryCategory = QuestionCategory.fromRaw(
            if (json.isNull("primaryCategory")) null else json.optString("primaryCategory", "")
        )
        val rawId = json.optString("questionId", "").trim()
        val array = json.optJSONArray("questions")
        val extracted = mutableListOf<ExtractedQuestion>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val number = item.optInt("number", i + 1)
                val text = item.optString("questionText", "").trim()
                val isManual = item.optBoolean("isManualInput", false)
                val itemCategory = QuestionCategory.fromRaw(
                    if (item.isNull("category")) null else item.optString("category", "")
                ).let { if (it == QuestionCategory.UNKNOWN) primaryCategory else it }
                val hasDiagramOrTable = item.optBoolean("hasDiagramOrTable", false)
                val isMultiStep = item.optBoolean("isMultiStep", false)
                if (text.isNotEmpty()) {
                    extracted.add(
                        ExtractedQuestion(
                            number = number,
                            questionText = text,
                            isManualInput = isManual,
                            category = itemCategory,
                            hasDiagramOrTable = hasDiagramOrTable,
                            isMultiStep = isMultiStep
                        )
                    )
                }
            }
        }
        val sorted = extracted.sortedBy { it.number }
        val hasQ = json.optBoolean("hasProgrammingQuestion", false) || sorted.isNotEmpty()
        val readOk = sorted.isNotEmpty() && !needsBetterCapture
        val contentFingerprint = buildContentFingerprint(sorted)
        val resolvedId = contentFingerprint.ifBlank { rawId }

        val errMsg = when {
            needsBetterCapture -> "جزء من السؤال غير واضح — يرجى تقريب الشاشة وإعادة الالتقاط"
            hasQ && !readOk -> "تعذّر قراءة نص السؤال بوضوح"
            else -> null
        }
        if (hasQ && !readOk) {
            metrics.recordExtractionFailure()
        }

        return QuestionDetectionResult(
            hasProgrammingQuestion = hasQ,
            readSucceeded = readOk,
            isKeyboardOpen = isKeyboardOpen,
            questionId = resolvedId,
            questions = sorted,
            errorMessage = errMsg,
            primaryCategory = primaryCategory,
            needsBetterCapture = needsBetterCapture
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

        val rawExplanation = if (json.isNull("explanation")) null else json.optString("explanation", "").trim()
        val explanation = rawExplanation?.takeIf { it.isNotEmpty() && it != "null" }
        val hasUncertainInfo = json.optBoolean("hasUncertainInfo", false)
        val hasQuestion = json.optBoolean("hasProgrammingQuestion", false) || parsed.isNotEmpty()

        return ScreenScanResult(
            hasProgrammingQuestion = hasQuestion,
            isKeyboardOpen = isKeyboardOpen,
            isCurrentQuestionAnswered = isAnswered || answerCheck == UserAnswerCheck.CORRECT || answerCheck == UserAnswerCheck.WRONG,
            userAnswerCheck = answerCheck,
            detectedUserInput = detectedUserInput,
            answers = parsed.sortedBy { it.number },
            questionFingerprint = fingerprint,
            explanation = explanation,
            hasUncertainInfo = hasUncertainInfo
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
