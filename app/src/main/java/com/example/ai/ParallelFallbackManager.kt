package com.example.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private const val PARALLEL_TAG = "ParallelFallbackMgr"

data class ParallelCandidate(
    val modelId: String,
    val providerKind: ProviderKind,
    val rawResponse: String,
    val parsedResult: ScreenScanResult,
    val latencyMs: Long,
    val usage: OpenRouterUsage
)

data class ParallelFallbackExecution(
    val hydrogenCandidate: ParallelCandidate?,
    val astraCandidate: ParallelCandidate?,
    val hydrogenError: AiProviderError?,
    val astraError: AiProviderError?
)

/**
 * مدير التشغيل المتوازي للموديلين الاحتياطيين عبر OpenRouter:
 * - google/gemini-4-hydrogen
 * - openai/gpt-6.3-astra
 * ينفذ الطلبين بالتزامن التام عبر async/await بحيث لا ينتظر الأول قبل تشغيل الثاني،
 * وإذا فشل أحدهما يستمر الآخر دون تعطيل.
 */
class ParallelFallbackManager(
    private val transport: OpenRouterTransport,
    private val usageTracker: AIUsageTracker,
    private val parseResultFn: (rawResponse: String, fallbackQuestionId: String) -> ScreenScanResult
) {
    suspend fun executeParallelSolve(
        detection: QuestionDetectionResult,
        promptText: String,
        primaryError: AiProviderError,
        timeoutMs: Long = 18_000L
    ): ParallelFallbackExecution {
        if (!usageTracker.isWithinCostBudget()) {
            val budgetErr = AiProviderError.InsufficientCredits("تم الوصول إلى حد التكلفة المسموح للجلسة")
            throw ParallelFallbackFailedException(
                hydrogenError = budgetErr,
                astraError = budgetErr,
                primaryError = primaryError,
                message = "Session cost limit reached"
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

        return coroutineScope {
            val hydrogenDeferred = async {
                runSingleModel(
                    modelId = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                    providerKind = ProviderKind.OPENROUTER_HYDROGEN,
                    fallbackQuestionId = detection.questionId,
                    messages = listOf(systemMsg, userMsg),
                    timeoutMs = timeoutMs
                )
            }
            val astraDeferred = async {
                runSingleModel(
                    modelId = OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA,
                    providerKind = ProviderKind.OPENROUTER_GPT_ASTRA,
                    fallbackQuestionId = detection.questionId,
                    messages = listOf(systemMsg, userMsg),
                    timeoutMs = timeoutMs
                )
            }

            val hydrogenOutcome = hydrogenDeferred.await()
            val astraOutcome = astraDeferred.await()

            val hydrogenCandidate = hydrogenOutcome.getOrNull()
            val astraCandidate = astraOutcome.getOrNull()
            val hydrogenErr = hydrogenOutcome.exceptionOrNull()?.let { AIErrorClassifier.classify(it) }
            val astraErr = astraOutcome.exceptionOrNull()?.let { AIErrorClassifier.classify(it) }

            if (hydrogenCandidate == null && astraCandidate == null) {
                throw ParallelFallbackFailedException(
                    hydrogenError = hydrogenErr ?: AiProviderError.UnknownError("Hydrogen failed"),
                    astraError = astraErr ?: AiProviderError.UnknownError("GPT-6.3 Astra failed"),
                    primaryError = primaryError,
                    message = "Both parallel OpenRouter models failed"
                )
            }

            ParallelFallbackExecution(
                hydrogenCandidate = hydrogenCandidate,
                astraCandidate = astraCandidate,
                hydrogenError = hydrogenErr,
                astraError = astraErr
            )
        }
    }

    private suspend fun runSingleModel(
        modelId: String,
        providerKind: ProviderKind,
        fallbackQuestionId: String,
        messages: List<OpenRouterMessage>,
        timeoutMs: Long
    ): Result<ParallelCandidate> {
        val startedNs = System.nanoTime()
        return try {
            val response = transport.chatCompletion(
                request = OpenRouterChatRequest(
                    model = modelId,
                    messages = messages,
                    stream = false,
                    maxTokens = 4096,
                    temperature = 0.1
                ),
                multimodalImageDataUrl = null,
                timeoutMs = timeoutMs
            )
            val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(response.latencyMs)
            val parsed = parseResultFn(response.content, fallbackQuestionId)
                .copy(
                    modelUsed = modelId,
                    analysisDurationMs = latencyMs,
                    usedFallback = true
                )
            val ok = parsed.answers.isNotEmpty()
            usageTracker.recordCall(providerKind, success = ok, latencyMs = latencyMs, usage = response.usage)
            if (!ok) {
                Result.failure(IllegalStateException("Model $modelId returned empty answers"))
            } else {
                Result.success(
                    ParallelCandidate(
                        modelId = modelId,
                        providerKind = providerKind,
                        rawResponse = response.content,
                        parsedResult = parsed,
                        latencyMs = latencyMs,
                        usage = response.usage
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            usageTracker.recordCall(providerKind, success = false, latencyMs = latencyMs)
            Log.w(PARALLEL_TAG, "Parallel model $modelId failed in ${latencyMs}ms: ${e.message}")
            Result.failure(e)
        }
    }
}
