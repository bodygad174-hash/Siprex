package com.example.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val PARALLEL_TAG = "ParallelFallbackMgr"
private const val DEFAULT_PARALLEL_MAX_TOKENS = 1536
private const val MIN_AFFORDABLE_TOKENS_ADJUST = 512
private val AFFORDABLE_TOKENS_REGEX = Regex("can only afford\\s+(\\d+)", RegexOption.IGNORE_CASE)

data class ParallelCandidate(
    val modelId: String,
    val providerKind: ProviderKind,
    val rawResponse: String,
    val parsedResult: ScreenScanResult,
    val latencyMs: Long,
    val usage: OpenRouterUsage,
    val executionLog: ParallelModelExecutionLog? = null
)

data class ParallelFallbackExecution(
    val hydrogenCandidate: ParallelCandidate?,
    val astraCandidate: ParallelCandidate?,
    val hydrogenError: AiProviderError?,
    val astraError: AiProviderError?,
    val executionReport: ParallelBatchExecutionReport? = null
)

/**
 * مدير التشغيل المتوازي للموديلين الاحتياطيين عبر OpenRouter:
 * - google/gemini-4-hydrogen
 * - openai/gpt-6.3-astra
 *
 * ينفذ الطلبين بالتزامن التام عبر async/await (بدون أي انتظار تسلسلي)،
 * ويسجل مقاييس التنفيذ الحقيقية لكل طلب بالإضافة إلى إثبات التوازي (parallel_execution).
 */
class ParallelFallbackManager(
    private val transport: OpenRouterTransport,
    private val usageTracker: AIUsageTracker,
    private val parseResultFn: (rawResponse: String, fallbackQuestionId: String) -> ScreenScanResult,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
    private val logSink: (String) -> Unit = { line -> Log.i(PARALLEL_TAG, line) }
) {
    suspend fun executeParallelSolve(
        detection: QuestionDetectionResult,
        promptText: String,
        primaryError: AiProviderError,
        multimodalImageDataUrl: String? = null,
        timeoutMs: Long = 18_000L
    ): ParallelFallbackExecution {
        val batchId = UUID.randomUUID().toString()
        val batchStartMs = nowMsFn()

        if (!usageTracker.isWithinCostBudget()) {
            val budgetErr = AiProviderError.InsufficientCredits(
                "server_daily_budget_session_cap: تم الوصول إلى حد التكلفة المسموح للجلسة"
            )
            val emptyLogH = ParallelModelExecutionLog(
                requestId = "$batchId-h",
                modelId = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                shortModelName = "gemini-4-hydrogen",
                provider = "openrouter",
                startTimeMs = batchStartMs,
                endTimeMs = batchStartMs,
                httpStatus = 402,
                success = false,
                responseTimeMs = 0L,
                errorCode = "SESSION_BUDGET_CAP",
                errorMessage = budgetErr.detail
            )
            val emptyLogA = ParallelModelExecutionLog(
                requestId = "$batchId-a",
                modelId = OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA,
                shortModelName = "gpt-6.3-astra",
                provider = "openrouter",
                startTimeMs = batchStartMs,
                endTimeMs = batchStartMs,
                httpStatus = 402,
                success = false,
                responseTimeMs = 0L,
                errorCode = "SESSION_BUDGET_CAP",
                errorMessage = budgetErr.detail
            )
            val report = ParallelBatchExecutionReport(
                batchId = batchId,
                batchStartMs = batchStartMs,
                batchEndMs = batchStartMs,
                hydrogenLog = emptyLogH,
                astraLog = emptyLogA,
                parallelExecution = false
            )
            logSink(report.formatProofBlock())
            throw ParallelFallbackFailedException(
                hydrogenError = budgetErr,
                astraError = budgetErr,
                primaryError = primaryError,
                message = "Session cost limit reached",
                executionReport = report
            )
        }

        val systemMsg = OpenRouterMessage(
            role = "system",
            content = "أنت محرك حل برمجي وتعليمي دقيق لتطبيق Siprex يدعم جميع اللغات (C, C++, C#, Java, Python, JavaScript, TypeScript, Kotlin, Swift, PHP, Go, Rust). " +
                "تحقق من صحة Syntax وLogic وتوافق اللغة والقيود والحالات الطرفية قبل اعتماد الإجابة. " +
                "أعد JSON صالحاً فقط بالحقول: traceCheck, explanation, hasUncertainInfo, userAnswerCheck (NONE|CORRECT|WRONG|UNKNOWN), " +
                "detectedUserInput, isCurrentQuestionAnswered, approachIdea, briefExplanation, timeComplexity, spaceComplexity, language, " +
                "testExamples ([{input, output}]), answers (array of {number, shortAnswer, isManualInput, copyValue})."
        )
        val userMsg = OpenRouterMessage(role = "user", content = promptText)

        val activeConcurrentCalls = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)

        return coroutineScope {
            val hydrogenDeferred = async {
                runSingleModel(
                    batchId = batchId,
                    modelId = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                    shortModelName = "gemini-4-hydrogen",
                    providerKind = ProviderKind.OPENROUTER_HYDROGEN,
                    fallbackQuestionId = detection.questionId,
                    messages = listOf(systemMsg, userMsg),
                    multimodalImageDataUrl = multimodalImageDataUrl,
                    timeoutMs = timeoutMs,
                    activeConcurrentCalls = activeConcurrentCalls,
                    maxConcurrentCalls = maxConcurrentCalls
                )
            }
            val astraDeferred = async {
                runSingleModel(
                    batchId = batchId,
                    modelId = OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA,
                    shortModelName = "gpt-6.3-astra",
                    providerKind = ProviderKind.OPENROUTER_GPT_ASTRA,
                    fallbackQuestionId = detection.questionId,
                    messages = listOf(systemMsg, userMsg),
                    multimodalImageDataUrl = multimodalImageDataUrl,
                    timeoutMs = timeoutMs,
                    activeConcurrentCalls = activeConcurrentCalls,
                    maxConcurrentCalls = maxConcurrentCalls
                )
            }

            val hydrogenRun = hydrogenDeferred.await()
            val astraRun = astraDeferred.await()
            val batchEndMs = nowMsFn()

            val hLog = hydrogenRun.log
            val aLog = astraRun.log
            val timestampsOverlap = hLog.startTimeMs < aLog.endTimeMs && aLog.startTimeMs < hLog.endTimeMs
            val isParallelProven = maxConcurrentCalls.get() >= 2 || timestampsOverlap

            val batchReport = ParallelBatchExecutionReport(
                batchId = batchId,
                batchStartMs = batchStartMs,
                batchEndMs = batchEndMs,
                hydrogenLog = hLog,
                astraLog = aLog,
                parallelExecution = isParallelProven
            )

            // تسجيل الإثبات الحقيقي لنتائج التوازي بدون أي مفاتيح أو نصوص حساسة
            logSink(formatSingleRequestLogLine(hLog))
            logSink(formatSingleRequestLogLine(aLog))
            logSink(batchReport.formatProofBlock())

            val hydrogenCandidate = hydrogenRun.candidate
            val astraCandidate = astraRun.candidate
            val hydrogenErr = hydrogenRun.error?.let { AIErrorClassifier.classify(it) }
            val astraErr = astraRun.error?.let { AIErrorClassifier.classify(it) }

            if (hydrogenCandidate == null && astraCandidate == null) {
                throw ParallelFallbackFailedException(
                    hydrogenError = hydrogenErr ?: AiProviderError.UnknownError("Hydrogen failed"),
                    astraError = astraErr ?: AiProviderError.UnknownError("GPT-6.3 Astra failed"),
                    primaryError = primaryError,
                    message = "Both parallel OpenRouter models failed",
                    executionReport = batchReport
                )
            }

            ParallelFallbackExecution(
                hydrogenCandidate = hydrogenCandidate,
                astraCandidate = astraCandidate,
                hydrogenError = hydrogenErr,
                astraError = astraErr,
                executionReport = batchReport
            )
        }
    }

    private data class SingleModelOutcome(
        val candidate: ParallelCandidate?,
        val error: Throwable?,
        val log: ParallelModelExecutionLog
    )

    private suspend fun runSingleModel(
        batchId: String,
        modelId: String,
        shortModelName: String,
        providerKind: ProviderKind,
        fallbackQuestionId: String,
        messages: List<OpenRouterMessage>,
        multimodalImageDataUrl: String?,
        timeoutMs: Long,
        activeConcurrentCalls: AtomicInteger,
        maxConcurrentCalls: AtomicInteger
    ): SingleModelOutcome {
        val current = activeConcurrentCalls.incrementAndGet()
        maxConcurrentCalls.updateAndGet { prev -> maxOf(prev, current) }
        val requestId = "$batchId-${shortModelName}"
        val startMs = nowMsFn()
        val startedNs = System.nanoTime()

        try {
            val response = executeWithSafe402MaxTokensBound(
                modelId = modelId,
                messages = messages,
                multimodalImageDataUrl = multimodalImageDataUrl,
                timeoutMs = timeoutMs
            )
            val endMs = nowMsFn().coerceAtLeast(startMs)
            val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L)
                .coerceAtLeast(response.latencyMs)
                .coerceAtLeast(0L)
            val parsed = parseResultFn(response.content, fallbackQuestionId)
                .copy(
                    modelUsed = modelId,
                    analysisDurationMs = latencyMs,
                    usedFallback = true
                )
            val ok = parsed.answers.isNotEmpty()
            usageTracker.recordCall(providerKind, success = ok, latencyMs = latencyMs, usage = response.usage)

            val resolvedRequestId = response.requestId.ifBlank { requestId }
            val modelLog = ParallelModelExecutionLog(
                requestId = resolvedRequestId,
                modelId = modelId,
                shortModelName = shortModelName,
                provider = response.provider.ifBlank { "openrouter" },
                startTimeMs = startMs,
                endTimeMs = endMs,
                httpStatus = if (ok) response.httpStatus else 502,
                success = ok,
                responseTimeMs = latencyMs,
                errorCode = if (ok) null else "EMPTY_ANSWERS",
                errorMessage = if (ok) null else "Model $modelId returned empty answers",
                promptTokens = response.usage.promptTokens,
                completionTokens = response.usage.completionTokens,
                totalTokens = response.usage.totalTokens,
                costUsd = response.usage.costUsd
            )
            return if (!ok) {
                SingleModelOutcome(
                    candidate = null,
                    error = OpenRouterHttpException(502, null, "EMPTY_ANSWERS", "Model $modelId returned empty answers"),
                    log = modelLog
                )
            } else {
                SingleModelOutcome(
                    candidate = ParallelCandidate(
                        modelId = modelId,
                        providerKind = providerKind,
                        rawResponse = response.content,
                        parsedResult = parsed,
                        latencyMs = latencyMs,
                        usage = response.usage,
                        executionLog = modelLog
                    ),
                    error = null,
                    log = modelLog
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val endMs = nowMsFn().coerceAtLeast(startMs)
            val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            usageTracker.recordCall(providerKind, success = false, latencyMs = latencyMs)
            val httpStatus = extractHttpStatus(e)
            val errorCode = extractErrorCode(e)
            val safeErrorMessage = OpenRouterProvider.redactSecrets(e.message.orEmpty()).take(240)
            val modelLog = ParallelModelExecutionLog(
                requestId = requestId,
                modelId = modelId,
                shortModelName = shortModelName,
                provider = "openrouter",
                startTimeMs = startMs,
                endTimeMs = endMs,
                httpStatus = httpStatus,
                success = false,
                responseTimeMs = latencyMs,
                errorCode = errorCode,
                errorMessage = safeErrorMessage
            )
            return SingleModelOutcome(
                candidate = null,
                error = e,
                log = modelLog
            )
        } finally {
            activeConcurrentCalls.decrementAndGet()
        }
    }

    /**
     * يرسل max_tokens معتدلاً (1536) لتقليل الحجز المسبق غير الضروري لرصيد OpenRouter.
     * عند 402: لا يكرر الطلب بلا فائدة إذا نفد الرصيد؛ يخفض max_tokens مرة واحدة فقط
     * إذا صرّحت رسالة OpenRouter بإمكانية تغطية >= 512 توكن أقل من المطلوب.
     */
    private suspend fun executeWithSafe402MaxTokensBound(
        modelId: String,
        messages: List<OpenRouterMessage>,
        multimodalImageDataUrl: String?,
        timeoutMs: Long
    ): OpenRouterChatResponse {
        val initialRequest = OpenRouterChatRequest(
            model = modelId,
            messages = messages,
            stream = false,
            maxTokens = DEFAULT_PARALLEL_MAX_TOKENS,
            temperature = 0.1
        )
        return try {
            transport.chatCompletion(
                request = initialRequest,
                multimodalImageDataUrl = multimodalImageDataUrl,
                timeoutMs = timeoutMs
            )
        } catch (e: OpenRouterHttpException) {
            if (e.statusCode != 402) throw e
            val affordableTokens = extractAffordableTokensForRetry(e.message.orEmpty(), DEFAULT_PARALLEL_MAX_TOKENS)
                ?: throw e
            Log.w(PARALLEL_TAG, "HTTP 402 on $modelId allows up to $affordableTokens tokens; retrying once within affordable cap")
            transport.chatCompletion(
                request = initialRequest.copy(maxTokens = affordableTokens),
                multimodalImageDataUrl = multimodalImageDataUrl,
                timeoutMs = timeoutMs
            )
        }
    }

    companion object {
        internal fun extractAffordableTokensForRetry(message: String, currentMaxTokens: Int): Int? {
            val match = AFFORDABLE_TOKENS_REGEX.find(message) ?: return null
            val n = match.groupValues[1].toIntOrNull() ?: return null
            return if (n in MIN_AFFORDABLE_TOKENS_ADJUST until currentMaxTokens) n else null
        }

        private fun extractHttpStatus(error: Throwable): Int {
            var cur: Throwable? = error
            while (cur != null) {
                when (cur) {
                    is OpenRouterHttpException -> return cur.statusCode
                    is java.net.SocketTimeoutException,
                    is kotlinx.coroutines.TimeoutCancellationException -> return 408
                    is java.io.IOException -> return 0
                }
                cur = cur.cause
            }
            return 500
        }

        private fun extractErrorCode(error: Throwable): String {
            var cur: Throwable? = error
            while (cur != null) {
                when (cur) {
                    is OpenRouterHttpException -> return cur.errorCode ?: "HTTP_${cur.statusCode}"
                    is java.net.SocketTimeoutException,
                    is kotlinx.coroutines.TimeoutCancellationException -> return "TIMEOUT"
                    is java.io.IOException -> return "NETWORK_IO_ERROR"
                }
                cur = cur.cause
            }
            return error::class.simpleName ?: "UNKNOWN_ERROR"
        }

        fun formatSingleRequestLogLine(log: ParallelModelExecutionLog): String {
            return "reqId=${log.requestId} model=${log.modelId} provider=${log.provider} " +
                "startMs=${log.startTimeMs} endMs=${log.endTimeMs} http=${log.httpStatus} " +
                "status=${if (log.success) "SUCCESS" else "FAILED"} latencyMs=${log.responseTimeMs} " +
                "errCode=${log.errorCode ?: "NONE"} tokens=${log.totalTokens} costUsd=${log.costUsd}"
        }
    }
}
