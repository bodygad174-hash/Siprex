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
private const val PRIMARY_TIMEOUT_MS = 45_000L
private const val FALLBACK_TIMEOUT_MS = 45_000L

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

data class ScreenScanResult(
    val hasProgrammingQuestion: Boolean,
    val isKeyboardOpen: Boolean,
    val isCurrentQuestionAnswered: Boolean,
    val userAnswerCheck: UserAnswerCheck,
    val detectedUserInput: String,
    val answers: List<OrderedBubbleAnswer>,
    val questionFingerprint: String
)

/**
 * محلل الشاشة متعدد الوسائط (Vision) عبر Firebase AI Logic (Gemini):
 * - يكتشف لوحة المفاتيح (IME) لتجنب التداخل أو القراءة أثناء الكتابة.
 * - يتحقق من إجابة الطالب (صحيحة = صمت تام وإخفاء، خاطئة = تنبيه مدمج بالإجابة الصحيحة).
 */
class GeminiTrainingAssistant {

    private val screenSchema = Schema.obj(
        properties = mapOf(
            "hasProgrammingQuestion" to Schema.boolean(
                description = "true فقط إذا كان هناك سؤال برمجي كامل وواضح ومقروء بالكامل على الشاشة (وليس مقطوعاً أثناء التمرير)."
            ),
            "isKeyboardOpen" to Schema.boolean(
                description = "true إذا كانت لوحة المفاتيح على الشاشة (soft keyboard / IME) مفتوحة حالياً."
            ),
            "traceCheck" to Schema.string(
                description = "تحقق داخلي دقيق (لا يُعرض): تتبّع كل سطر ومتغير وحلقة ودالة slice/substring/push/pop وحالة الأحرف وكل عملية حسابية أو منطقية خطوة بخطوة ثم ادمج النتيجة النهائية كاملة بدون اختصار (مثال: \"Alex\" + \"_\" + (15-6) = \"Alex_9\")."
            ),
            "userAnswerCheck" to Schema.string(
                description = "حالة اختيار أو إدخال الطالب مقارنة بالإجابة الصحيحة للسؤال النشط: NONE إذا لم يختر/يكتب بعد، CORRECT إذا طابقت الإجابة الصحيحة، WRONG إذا اختار/كتب إجابة خاطئة."
            ),
            "detectedUserInput" to Schema.string(
                description = "النص أو الاختيار الذي اختاره أو كتبه الطالب حالياً (فارغ إذا لم يختر بعد).",
                nullable = true
            ),
            "isCurrentQuestionAnswered" to Schema.boolean(
                description = "true إذا كان الطالب قد اختار أو كتب إجابة للسؤال النشط."
            ),
            "questionFingerprint" to Schema.string(
                description = "معرّف نصي ثابت وقصير للسؤال الظاهر حالياً لقفله ومنع إعادة الوميض."
            ),
            "answers" to Schema.array(
                description = "جميع الإجابات الدقيقة لكل الأسئلة الكاملة الظاهرة (بما في ذلك الأسئلة المتجاورة جنباً إلى جنب)، مرتبة (1 ثم 2 ثم 3...).",
                items = Schema.obj(
                    properties = mapOf(
                        "number" to Schema.integer(description = "رقم السؤال على الشاشة (1، 2، 3...)"),
                        "shortAnswer" to Schema.string(
                            description = "الناتج النهائي الكامل والنظيف فقط بدون رقم الاختيار أو نقطة دمج: مثال \"60\" أو \"Alex_9\" أو \"Cairo_7\" أو \"true\"."
                        ),
                        "isManualInput" to Schema.boolean(
                            description = "true فقط إذا كان السؤال يتطلب كتابة نص أو كود في حقل إدخال."
                        ),
                        "copyValue" to Schema.string(
                            description = "القيمة النهائية الكاملة الدقيقة الحساسة لحالة الأحرف الجاهزة للنسخ إن كان isManualInput = true (مثال: \"Alex_9\").",
                            nullable = true
                        )
                    ),
                    optionalProperties = listOf("copyValue")
                )
            )
        )
    )

    private fun createVisionModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "أنت محرك حل وتحقق برمجي عالي الدقة لتطبيق مساعد توفاس.\n" +
                        "1. تحقق أولاً إن كانت لوحة المفاتيح مفتوحة (isKeyboardOpen = true).\n" +
                        "2. اقرأ فقط الأسئلة البرمجية الكاملة والمقروءة (تجاهل الإطارات المقطوعة أثناء التمرير). إذا ظهر سؤالان متجاوران، احسبهما معاً وأعدهما بالترتيب (number = 1 ثم 2) في نفس الاستجابة دون خلط نصوصهما.\n" +
                        "3. في حقل traceCheck نفّذ الكود خطوة بخطوة ولا تتوقف عند أول جزء:\n" +
                        "   - عند وجود دمج نصوص (+) مثل `str.slice(0, 4) + \"_\" + (15 - 6)`، احسب **كل جزء كاملاً** (تقطيع النص 0-based، النصوص الحرفية مثل \"_\"، وكل عملية حسابية/منطقية) ثم ادمج الناتج الكامل (`Alex_9` وليس `Alex` أبداً!).\n" +
                        "   - انتبه بدقة لحالة الأحرف (`toUpperCase`/`toLowerCase`)، دوال المصفوفات (`.length`, `.push()`, `.pop()`, `.slice()`)، والمعاملات (`+`, `-`, `*`, `/`, `%`, `%=`, `===`, `!==`, `!`, `&&`, `||`).\n" +
                        "4. تنسيق الإجابة الدقيق (ممنوع دمج رقم الاختيار مع الإجابة بنقطة مثل \"3.60\"):\n" +
                        "   - للاختيارات: أعد **قيمة الإجابة الفعلية الكاملة فقط** بدون رقم الاختيار (مثال: \"60\") مع isManualInput = false.\n" +
                        "   - للإدخال الحر/النصي: أعد الناتج **الكامل الحساس لحالة الأحرف بالضبط** بدون مسافات زائدة (مثل \"Alex_9\", \"Cairo_7\", \"GAD_5\", \"true\", \"10\") في shortAnswer و copyValue مع isManualInput = true.\n" +
                        "5. إذا أُرسل activeQuestionHint وكان **نفس** السؤال ما زال ظاهراً، تحقق من إجابة الطالب الحالية: NONE أو CORRECT (صمت تام وإخفاء) أو WRONG (تنبيه بالصواب مع detectedUserInput). أما إذا تغيّر السؤال أو ظهر سؤال جديد فتجاهل التلميح السابق فوراً وحل السؤال الجديد وأعد إجابته كاملة." +
                        WebFundamentalsKnowledge.SYSTEM_RULES
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = screenSchema
                maxOutputTokens = 8192
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryVisionModel by lazy {
        // gemini-4-hydrogen (MEDIUM): تفكير أعمق لتحقيق أعلى دقة ممكنة في تتبّع الكود والأسئلة المتجاورة
        createVisionModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.MEDIUM)
    }

    private val fallbackVisionModel by lazy {
        // gemini-3.5-flash-lite (LOW): احتياطي سريع مع الحفاظ على دقة التتبع
        createVisionModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.LOW)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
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

    internal suspend fun <T> executeWithRetryAndFallback(
        maxPrimaryAttempts: Int = 2,
        baseRetryDelayMs: Long = 800L,
        primaryCall: suspend () -> T,
        fallbackCall: suspend () -> T,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        isTransient: (Exception) -> Boolean = ::isTransientAiFailure
    ): T {
        for (attempt in 0 until maxPrimaryAttempts) {
            try {
                return withTimeout(PRIMARY_TIMEOUT_MS) { primaryCall() }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Primary vision model timed out (attempt ${attempt + 1}/$maxPrimaryAttempts)", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isTransient(e)) {
                    throw e
                }
                Log.w(TAG, "Primary vision model transient error (attempt ${attempt + 1}/$maxPrimaryAttempts)", e)
            }
            if (attempt < maxPrimaryAttempts - 1) {
                val backoffMs = baseRetryDelayMs * (1L shl attempt)
                delayFn(backoffMs)
            }
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { fallbackCall() }
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T = executeWithRetryAndFallback(
        primaryCall = { block(primaryVisionModel) },
        fallbackCall = { block(fallbackVisionModel) }
    )

    suspend fun analyzeScreen(
        screenshot: Bitmap,
        activeQuestionHint: String? = null
    ): ScreenScanResult {
        val hintText = if (!activeQuestionHint.isNullOrBlank()) {
            "\nتلميح السؤال السابق: ($activeQuestionHint). إذا كان نفس السؤال ما زال ظاهراً فتحقق من اختيار/إدخال الطالب (NONE/CORRECT/WRONG). أما إذا ظهر سؤال جديد أو مختلف، فتجاهل التلميح وحل السؤال الجديد فوراً وأعد إجابته الكاملة."
        } else {
            ""
        }
        val prompt = content {
            image(screenshot)
            text(
                "افحص الشاشة بدقة: هل لوحة المفاتيح مفتوحة؟ وهل يوجد سؤال برمجي أو اختيارات أو إدخال يدوي؟ " +
                    "تأكد من حساب كل خطوة في traceCheck ثم أعد النتيجة الصافية الكاملة بالترتيب (1 ثم 2...).$hintText"
            )
        }

        val rawResponse = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }.trim()

        return parseScreenScanResponse(rawResponse)
    }

    internal fun parseScreenScanResponse(rawResponse: String): ScreenScanResult {
        val trimmed = rawResponse.trim()
        if (trimmed.isBlank()) {
            return ScreenScanResult(false, false, false, UserAnswerCheck.UNKNOWN, "", emptyList(), "")
        }

        val jsonString = if (trimmed.startsWith("{")) {
            trimmed
        } else {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start in 0 until end) trimmed.substring(start, end + 1) else trimmed
        }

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
                questionFingerprint = ""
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
        val hasQuestion = json.optBoolean("hasProgrammingQuestion", false) ||
            (array != null && array.length() > 0)
        val fingerprint = json.optString("questionFingerprint", "").trim()

        if (isKeyboardOpen) {
            return ScreenScanResult(
                hasProgrammingQuestion = hasQuestion,
                isKeyboardOpen = true,
                isCurrentQuestionAnswered = isAnswered,
                userAnswerCheck = answerCheck,
                detectedUserInput = detectedUserInput,
                answers = emptyList(),
                questionFingerprint = fingerprint
            )
        }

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

        return ScreenScanResult(
            hasProgrammingQuestion = hasQuestion && (parsed.isNotEmpty() || answerCheck == UserAnswerCheck.CORRECT || answerCheck == UserAnswerCheck.WRONG),
            isKeyboardOpen = false,
            isCurrentQuestionAnswered = isAnswered || answerCheck == UserAnswerCheck.CORRECT || answerCheck == UserAnswerCheck.WRONG,
            userAnswerCheck = answerCheck,
            detectedUserInput = detectedUserInput,
            answers = parsed.sortedBy { it.number },
            questionFingerprint = fingerprint
        )
    }
}
