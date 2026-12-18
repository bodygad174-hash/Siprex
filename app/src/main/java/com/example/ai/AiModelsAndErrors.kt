package com.example.ai

import com.example.service.OrderedBubbleAnswer
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.SocketTimeoutException

enum class ProviderKind {
    GEMINI_PRIMARY,
    GEMINI_DEVELOPER_FREE,
    OPENROUTER_HYDROGEN,
    OPENROUTER_GPT_ASTRA,
    OPENROUTER_DYNAMIC_FREE,
    FUTURE_FREE_PROVIDER,
    LOCAL_OFFLINE,
    ZHIPU_DIRECT,
    OPENAI_DIRECT,
    CUSTOM_COMPATIBLE
}

enum class PrimaryHealthState {
    HEALTHY,
    COOLDOWN,
    PROBING
}

enum class OpenRouterHealthState {
    UNCONFIGURED,
    STANDBY,
    PARALLEL_ACTIVE,
    PARTIAL_SUCCESS,
    INSUFFICIENT_CREDITS,
    UNAUTHORIZED,
    FORBIDDEN,
    RATE_LIMITED,
    CONNECTION_ERROR,
    VERIFICATION_FAILED,
    FAILED
}

enum class ModelHealthStatus {
    UNKNOWN,
    WORKING,
    FAILED,
    NOT_CONFIGURED
}

sealed class AiProviderError {
    abstract val detail: String

    data class QuotaExceeded(override val detail: String = "") : AiProviderError()
    data class RateLimited(val retryAfterMs: Long? = null, override val detail: String = "") : AiProviderError()
    data class Timeout(override val detail: String = "") : AiProviderError()
    data class Unauthorized(override val detail: String = "") : AiProviderError()
    data class InsufficientCredits(override val detail: String = "") : AiProviderError()
    data class Forbidden(override val detail: String = "") : AiProviderError()
    data class ModelUnavailable(override val detail: String = "") : AiProviderError()
    data class BadRequest(override val detail: String = "") : AiProviderError()
    data class ServerError(val httpCode: Int = 500, override val detail: String = "") : AiProviderError()
    data class NetworkError(override val detail: String = "") : AiProviderError()
    data class BackendNotConfigured(override val detail: String = "") : AiProviderError()
    data class UnknownError(override val detail: String = "") : AiProviderError()
}

class OpenRouterHttpException(
    val statusCode: Int,
    val retryAfterMs: Long? = null,
    val errorCode: String? = null,
    message: String
) : RuntimeException(message)

data class ParallelModelExecutionLog(
    val requestId: String,
    val modelId: String,
    val shortModelName: String,
    val provider: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val httpStatus: Int,
    val success: Boolean,
    val responseTimeMs: Long,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val costUsd: Double = 0.0
)

data class ParallelBatchExecutionReport(
    val batchId: String,
    val batchStartMs: Long,
    val batchEndMs: Long,
    val hydrogenLog: ParallelModelExecutionLog?,
    val astraLog: ParallelModelExecutionLog?,
    val parallelExecution: Boolean,
    val usedParallelEndpoint: Boolean = false
) {
    fun formatProofBlock(): String {
        val hStatus = if (hydrogenLog?.success == true) "SUCCESS" else "FAILED"
        val aStatus = if (astraLog?.success == true) "SUCCESS" else "FAILED"
        return buildString {
            appendLine("gemini-4-hydrogen: $hStatus")
            appendLine("gpt-6.3-astra: $aStatus")
            append("parallel_execution: $parallelExecution")
        }
    }

    fun formatCompactTimingsLine(): String {
        fun fmt(label: String, log: ParallelModelExecutionLog?): String {
            if (log == null) return "$label:SKIPPED"
            return if (log.success) {
                "$label:OK(${log.responseTimeMs}ms,200)"
            } else {
                val codePart = log.errorCode?.takeIf { it.isNotBlank() } ?: "ERR"
                "$label:FAILED(${log.httpStatus},$codePart)"
            }
        }
        return "parallel=$parallelExecution | ${fmt("gemini-4-hydrogen", hydrogenLog)} | ${fmt("gpt-6.3-astra", astraLog)}"
    }
}

class ParallelFallbackFailedException(
    val hydrogenError: AiProviderError,
    val astraError: AiProviderError,
    val primaryError: AiProviderError,
    message: String,
    val executionReport: ParallelBatchExecutionReport? = null
) : RuntimeException(message)

data class OpenRouterMessage(
    val role: String,
    val content: String
)

data class OpenRouterChatRequest(
    val model: String,
    val messages: List<OpenRouterMessage>,
    val stream: Boolean = false,
    val maxTokens: Int = 1536,
    val temperature: Double = 0.1
)

data class OpenRouterUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val costUsd: Double = 0.0
)

data class OpenRouterChatResponse(
    val model: String,
    val content: String,
    val usage: OpenRouterUsage = OpenRouterUsage(),
    val latencyMs: Long = 0L,
    val requestId: String = "",
    val provider: String = "openrouter",
    val httpStatus: Int = 200
)

data class ProviderTelemetryEntry(
    val calls: Int = 0,
    val successes: Int = 0,
    val failures: Int = 0,
    val totalLatencyMs: Long = 0L,
    val totalTokens: Long = 0L,
    val estimatedCostUsd: Double = 0.0
)

data class OrchestratorStatus(
    val primaryHealthState: PrimaryHealthState = PrimaryHealthState.HEALTHY,
    val cooldownUntilMs: Long = 0L,
    val lastPrimaryError: AiProviderError? = null,
    val lastActiveProvider: ProviderKind = ProviderKind.GEMINI_PRIMARY,
    val sessionCostUsd: Double = 0.0,
    val primaryRecoveriesCount: Int = 0,
    val parallelFailoversCount: Int = 0,
    val openRouterConfigured: Boolean = false,
    val openRouterHealthState: OpenRouterHealthState = OpenRouterHealthState.UNCONFIGURED,
    val hydrogenHealth: ModelHealthStatus = ModelHealthStatus.UNKNOWN,
    val hydrogenLastHttpStatus: Int? = null,
    val hydrogenLastErrorCode: String? = null,
    val astraHealth: ModelHealthStatus = ModelHealthStatus.UNKNOWN,
    val astraLastHttpStatus: Int? = null,
    val astraLastErrorCode: String? = null,
    val lastParallelReport: ParallelBatchExecutionReport? = null,
    val lastVerificationError: String? = null,
    val lastConnectionError: String? = null,
    // Zero-Cost Platform fields
    val routingMode: RoutingMode = RoutingMode.ZERO_COST_SMART_SINGLE,
    val operationMode: AiOperationMode = AiOperationMode.AUTO_CLOUD_THEN_OFFLINE,
    val freeOnlyVerified: Boolean = true,
    val paidFallbackAllowed: Boolean = false,
    val billingEnabled: Boolean = false,
    val activeProviderId: String = "gemini",
    val activeModelId: String = "",
    val activeModelCapabilities: List<CapabilityCategory> = emptyList(),
    val quotaSnapshot: QuotaStatusSnapshot? = null,
    val cloudAvailable: Boolean = false,
    val offlineAvailable: Boolean = false,
    val offlineStatusSummary: String = "",
    val lastExecutionDisclosure: CodeExecutionDisclosure? = null,
    val providerStatuses: List<ProviderRuntimeStatus> = emptyList(),
    val verifiedFreeCatalog: List<ModelMetadata> = emptyList()
)

object AIErrorClassifier {
    private val HTTP_CODE_REGEX = Regex("\\b(?:http|status|code|error)?\\s*[:=]?\\s*(400|401|402|403|404|408|429|500|502|503|504)\\b", RegexOption.IGNORE_CASE)
    private val QUOTA_PHRASES = listOf(
        "quota",
        "resource_exhausted",
        "resource exhausted",
        "daily limit",
        "billing limit"
    )
    private val RATE_LIMIT_PHRASES = listOf(
        "rate limit",
        "too many requests"
    )
    private val MODEL_UNAVAILABLE_PHRASES = listOf(
        "not found",
        "model not found",
        "no longer available",
        "deprecated"
    )

    suspend fun classify(throwable: Throwable): AiProviderError {
        if (throwable is TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return AiProviderError.Timeout(throwable.message.orEmpty())
        }
        if (throwable is CancellationException) {
            throw throwable
        }
        return classifyBlocking(throwable)
    }

    fun classifyBlocking(throwable: Throwable): AiProviderError {
        if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
            throw throwable
        }
        var current: Throwable? = throwable
        val visited = HashSet<Throwable>()
        while (current != null && visited.add(current)) {
            when (current) {
                is TimeoutCancellationException,
                is RequestTimeoutException,
                is SocketTimeoutException -> return AiProviderError.Timeout(current.message.orEmpty())
                is QuotaExceededException -> {
                    val msg = current.message.orEmpty().lowercase()
                    return if (RATE_LIMIT_PHRASES.any { it in msg } && !QUOTA_PHRASES.any { it in msg }) {
                        AiProviderError.RateLimited(detail = current.message.orEmpty())
                    } else {
                        AiProviderError.QuotaExceeded(current.message.orEmpty())
                    }
                }
                is OpenRouterHttpException -> return classifyHttpStatus(
                    statusCode = current.statusCode,
                    retryAfterMs = current.retryAfterMs,
                    errorCode = current.errorCode,
                    detail = current.message.orEmpty()
                )
                is ServerException -> {
                    val msg = current.message.orEmpty()
                    val code = extractHttpStatusCode(msg) ?: 503
                    return classifyHttpStatus(code, null, null, msg)
                }
                is IOException -> return AiProviderError.NetworkError(current.message.orEmpty())
            }
            current = current.cause
        }

        val msg = throwable.message.orEmpty()
        val lower = msg.lowercase()
        val code = extractHttpStatusCode(msg)
        if (code != null) {
            return classifyHttpStatus(code, null, null, msg)
        }
        return when {
            "proxy_not_configured" in lower || "backend_not_configured" in lower ->
                AiProviderError.BackendNotConfigured(msg)
            QUOTA_PHRASES.any { it in lower } ->
                AiProviderError.QuotaExceeded(msg)
            RATE_LIMIT_PHRASES.any { it in lower } ->
                AiProviderError.RateLimited(detail = msg)
            "app check" in lower || "unauthorized" in lower ->
                AiProviderError.Forbidden(msg)
            MODEL_UNAVAILABLE_PHRASES.any { it in lower } ->
                AiProviderError.ModelUnavailable(msg)
            "timeout" in lower || "timed out" in lower || "deadline exceeded" in lower ->
                AiProviderError.Timeout(msg)
            "overloaded" in lower || "unavailable" in lower ->
                AiProviderError.ServerError(503, msg)
            else -> AiProviderError.UnknownError(msg)
        }
    }

    fun classifyHttpStatus(
        statusCode: Int,
        retryAfterMs: Long? = null,
        errorCode: String? = null,
        detail: String = ""
    ): AiProviderError {
        val lowerDetail = detail.lowercase()
        val lowerCode = errorCode.orEmpty().lowercase()
        return when (statusCode) {
            400 -> AiProviderError.BadRequest(detail)
            401 -> AiProviderError.Unauthorized(detail)
            402 -> AiProviderError.InsufficientCredits(detail)
            403 -> AiProviderError.Forbidden(detail)
            404 -> AiProviderError.ModelUnavailable(detail)
            408 -> AiProviderError.Timeout(detail)
            429 -> {
                if ("daily_budget" in lowerCode || "quota" in lowerCode || QUOTA_PHRASES.any { it in lowerDetail }) {
                    AiProviderError.QuotaExceeded(detail)
                } else {
                    AiProviderError.RateLimited(retryAfterMs = retryAfterMs, detail = detail)
                }
            }
            in 500..599 -> AiProviderError.ServerError(statusCode, detail)
            else -> AiProviderError.UnknownError(detail)
        }
    }

    private fun extractHttpStatusCode(message: String): Int? {
        val match = HTTP_CODE_REGEX.find(message) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    fun isEligibleForParallelFailover(error: AiProviderError): Boolean {
        return when (error) {
            is AiProviderError.QuotaExceeded,
            is AiProviderError.RateLimited,
            is AiProviderError.Timeout,
            is AiProviderError.ServerError,
            is AiProviderError.NetworkError,
            is AiProviderError.ModelUnavailable -> true
            is AiProviderError.BadRequest -> {
                val lower = error.detail.lowercase()
                "thinking" in lower || "not supported" in lower
            }
            else -> false
        }
    }

    fun isQuotaRelated(error: AiProviderError): Boolean {
        return error is AiProviderError.QuotaExceeded || error is AiProviderError.InsufficientCredits
    }

    fun diagnosticMessageArabic(error: AiProviderError): String {
        return when (error) {
            is AiProviderError.QuotaExceeded -> "تم استنفاد الحصة المؤقتة للذكاء الاصطناعي"
            is AiProviderError.RateLimited -> "تم تجاوز معدل الطلبات مؤقتاً (429)"
            is AiProviderError.InsufficientCredits -> {
                val lower = error.detail.lowercase()
                when {
                    "server_daily_budget" in lower || "daily spend protection" in lower ->
                        "تم بلوغ حد الإنفاق اليومي على الخادم (402)"
                    "key_limit" in lower || "key limit" in lower || "spending limit" in lower ->
                        "تم بلوغ حد الإنفاق لمفتاح OpenRouter (HTTP 402)"
                    else -> "HTTP 402 — الرصيد غير كافٍ لدى المزود الاحتياطي (يرجى شحن OpenRouter)"
                }
            }
            is AiProviderError.Unauthorized -> "فشلت مصادقة المزود الخلفي أو مفتاح OpenRouter غير صالح (401)"
            is AiProviderError.Forbidden -> "تم رفض الوصول أو بلوغ حد الإنفاق (403)"
            is AiProviderError.ModelUnavailable -> "النموذج غير متاح حالياً (404)"
            is AiProviderError.BadRequest -> "صيغة الطلب غير صالحة (400)"
            is AiProviderError.Timeout -> "انتهت مهلة الاستجابة من الخادم"
            is AiProviderError.ServerError -> "خطأ مؤقت في خادم الذكاء الاصطناعي (${error.httpCode})"
            is AiProviderError.NetworkError -> "انقطاع في الاتصال بالشبكة"
            is AiProviderError.BackendNotConfigured -> "النظام الاحتياطي الخلفي (OpenRouter Proxy) غير مُعدّ بعد"
            is AiProviderError.UnknownError -> "تعذّر إكمال المعالجة مؤقتاً"
        }
    }
}

/**
 * متتبع استهلاك وزمن وتكلفة المزودين بدون تخزين أي نصوص أسئلة أو مفاتيح.
 */
class AIUsageTracker(
    val maxSessionCostUsd: Double = 1.50
) {
    private val lock = Any()
    private val perProvider = mutableMapOf<ProviderKind, ProviderTelemetryEntry>()
    private var totalCostUsd: Double = 0.0

    fun recordCall(
        provider: ProviderKind,
        success: Boolean,
        latencyMs: Long,
        usage: OpenRouterUsage = OpenRouterUsage()
    ) {
        synchronized(lock) {
            val prev = perProvider[provider] ?: ProviderTelemetryEntry()
            val addedCost = usage.costUsd.coerceAtLeast(0.0)
            totalCostUsd += addedCost
            perProvider[provider] = prev.copy(
                calls = prev.calls + 1,
                successes = prev.successes + if (success) 1 else 0,
                failures = prev.failures + if (success) 0 else 1,
                totalLatencyMs = prev.totalLatencyMs + latencyMs.coerceAtLeast(0L),
                totalTokens = prev.totalTokens + usage.totalTokens.coerceAtLeast(0),
                estimatedCostUsd = prev.estimatedCostUsd + addedCost
            )
        }
    }

    fun isWithinCostBudget(): Boolean = synchronized(lock) {
        totalCostUsd < maxSessionCostUsd
    }

    fun currentSessionCostUsd(): Double = synchronized(lock) { totalCostUsd }

    fun snapshot(): Map<ProviderKind, ProviderTelemetryEntry> = synchronized(lock) {
        perProvider.toMap()
    }

    fun reset() {
        synchronized(lock) {
            perProvider.clear()
            totalCostUsd = 0.0
        }
    }
}

enum class QuestionLifecycleState {
    IDLE,
    COLLECTING_PARTS,
    AWAITING_MISSING_INFO,
    SOLVING,
    VERIFIED_READY,
    COMPLETED,
    FAILED
}

enum class SessionTransitionPolicy {
    CANCEL_SUPERSEDED,
    BLOCK_UNTIL_HANDLED
}

sealed class QuestionStateDecision {
    data object ProceedNewQuestion : QuestionStateDecision()
    data object ReprocessContentChanged : QuestionStateDecision()
    data class SkipDuplicateOrCompleted(val cachedResult: ScreenScanResult? = null) : QuestionStateDecision()
    data class AwaitMissingInformation(val reason: String) : QuestionStateDecision()
    data class BlockedByPreviousQuestion(val activeQuestionId: String) : QuestionStateDecision()
}

/**
 * مدير حالة الأسئلة والجلسة (Question State Manager):
 * - يمنع تكرار السؤال نفسه عبر Question ID + Content Fingerprint.
 * - يمنع خلط الأسئلة المختلفة أو عرض إجابة قديمة.
 * - يسمح بإعادة معالجة السؤال فقط إذا تغير محتواه فعلاً.
 * - يدعم سياسة الانتقال بين الأسئلة ومنع بدء حل جديد قبل التعامل مع السابق عند تفعيل الحماية.
 */
class QuestionSessionManager(
    private val maxCacheEntries: Int = 32,
    private val transitionPolicy: SessionTransitionPolicy = SessionTransitionPolicy.CANCEL_SUPERSEDED
) {
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, ScreenScanResult>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScreenScanResult>?): Boolean {
            return size > maxCacheEntries
        }
    }
    private val fingerprintsById = mutableMapOf<String, String>()
    private val completedFingerprints = mutableSetOf<String>()
    private var activeCanonicalId: String = ""
    private var activeFingerprint: String = ""
    private var activeState: QuestionLifecycleState = QuestionLifecycleState.IDLE

    fun startOrUpdateActiveQuestion(questionId: String) {
        if (questionId.isBlank()) return
        synchronized(lock) {
            activeCanonicalId = questionId
            if (activeState == QuestionLifecycleState.IDLE) {
                activeState = QuestionLifecycleState.SOLVING
            }
        }
    }

    fun evaluateIncomingQuestion(
        questionId: String,
        contentFingerprint: String,
        isComplete: Boolean,
        missingReason: String = ""
    ): QuestionStateDecision = synchronized(lock) {
        val effectiveId = questionId.ifBlank { contentFingerprint }
        val effectiveFp = contentFingerprint.ifBlank { effectiveId }

        if (effectiveFp.isNotBlank() && effectiveFp in completedFingerprints) {
            return QuestionStateDecision.SkipDuplicateOrCompleted(cache[effectiveFp] ?: cache[effectiveId])
        }

        if (activeCanonicalId.isNotBlank() &&
            effectiveId != activeCanonicalId &&
            transitionPolicy == SessionTransitionPolicy.BLOCK_UNTIL_HANDLED &&
            (activeState == QuestionLifecycleState.SOLVING || activeState == QuestionLifecycleState.COLLECTING_PARTS)
        ) {
            return QuestionStateDecision.BlockedByPreviousQuestion(activeCanonicalId)
        }

        if (!isComplete) {
            activeCanonicalId = effectiveId
            activeFingerprint = effectiveFp
            activeState = QuestionLifecycleState.AWAITING_MISSING_INFO
            return QuestionStateDecision.AwaitMissingInformation(
                missingReason.ifBlank { "معلومات السؤال غير مكتملة" }
            )
        }

        val previousFpForId = fingerprintsById[effectiveId]
        val isSameActive = effectiveId == activeCanonicalId && effectiveFp == activeFingerprint

        if (isSameActive && (activeState == QuestionLifecycleState.SOLVING || activeState == QuestionLifecycleState.VERIFIED_READY)) {
            return QuestionStateDecision.SkipDuplicateOrCompleted(cache[effectiveFp] ?: cache[effectiveId])
        }

        if (previousFpForId != null && previousFpForId == effectiveFp) {
            val cached = cache[effectiveFp] ?: cache[effectiveId]
            if (cached != null || activeState == QuestionLifecycleState.COMPLETED) {
                return QuestionStateDecision.SkipDuplicateOrCompleted(cached)
            }
        }

        val contentActuallyChanged = previousFpForId != null && previousFpForId != effectiveFp
        activeCanonicalId = effectiveId
        activeFingerprint = effectiveFp
        fingerprintsById[effectiveId] = effectiveFp
        activeState = QuestionLifecycleState.SOLVING

        return if (contentActuallyChanged) {
            QuestionStateDecision.ReprocessContentChanged
        } else {
            QuestionStateDecision.ProceedNewQuestion
        }
    }

    fun markCompleted(questionId: String, contentFingerprint: String = "") {
        synchronized(lock) {
            if (contentFingerprint.isNotBlank()) {
                completedFingerprints.add(contentFingerprint)
            }
            if (questionId.isNotBlank()) {
                fingerprintsById[questionId]?.let { completedFingerprints.add(it) }
                if (questionId.startsWith("cf_")) {
                    completedFingerprints.add(questionId)
                }
            }
            if (activeCanonicalId == questionId || questionId.isBlank()) {
                activeState = QuestionLifecycleState.COMPLETED
            }
        }
    }

    fun markFailed(questionId: String = "") {
        synchronized(lock) {
            if (questionId.isBlank() || activeCanonicalId == questionId) {
                activeState = QuestionLifecycleState.FAILED
            }
        }
    }

    fun currentLifecycleState(): QuestionLifecycleState = synchronized(lock) { activeState }

    fun activeQuestionId(): String = synchronized(lock) { activeCanonicalId }

    fun activeContentFingerprint(): String = synchronized(lock) { activeFingerprint }

    fun getCachedSolution(canonicalQuestionId: String): ScreenScanResult? {
        if (canonicalQuestionId.isBlank()) return null
        synchronized(lock) {
            return cache[canonicalQuestionId]
        }
    }

    fun cacheVerifiedSolution(canonicalQuestionId: String, result: ScreenScanResult) {
        if (canonicalQuestionId.isBlank() || result.answers.isEmpty()) return
        synchronized(lock) {
            cache[canonicalQuestionId] = result
            if (result.questionFingerprint.isNotBlank()) {
                cache[result.questionFingerprint] = result
            }
            if (activeCanonicalId == canonicalQuestionId || canonicalQuestionId == activeFingerprint) {
                activeState = QuestionLifecycleState.VERIFIED_READY
            }
        }
    }

    fun clearActiveQuestion() {
        synchronized(lock) {
            activeCanonicalId = ""
            activeFingerprint = ""
            activeState = QuestionLifecycleState.IDLE
        }
    }

    fun clearAll() {
        synchronized(lock) {
            cache.clear()
            fingerprintsById.clear()
            completedFingerprints.clear()
            activeCanonicalId = ""
            activeFingerprint = ""
            activeState = QuestionLifecycleState.IDLE
        }
    }
}

/**
 * نتيجة قرار موحدة تحتوي على إجابة نهائية واحدة فقط للمستخدم.
 */
sealed class DecisionOutcome {
    data class VerifiedSingleAnswer(
        val answers: List<OrderedBubbleAnswer>,
        val userAnswerCheck: UserAnswerCheck,
        val detectedUserInput: String,
        val isCurrentQuestionAnswered: Boolean,
        val explanation: String?,
        val agreed: Boolean,
        val confidenceLabel: String,
        val formattedSolution: FormattedProgrammingSolution? = null,
        val verificationReport: CodeVerificationReport? = null
    ) : DecisionOutcome()

    data class VerificationFailed(
        val reason: String
    ) : DecisionOutcome()
}
