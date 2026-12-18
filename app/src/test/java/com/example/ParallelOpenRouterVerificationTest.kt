package com.example

import android.graphics.Bitmap
import com.example.ai.AIErrorClassifier
import com.example.ai.AIOrchestrator
import com.example.ai.AIUsageTracker
import com.example.ai.AiProviderError
import com.example.ai.ExtractedQuestion
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.ModelHealthStatus
import com.example.ai.OpenRouterChatRequest
import com.example.ai.OpenRouterChatResponse
import com.example.ai.OpenRouterHealthState
import com.example.ai.OpenRouterHttpException
import com.example.ai.OpenRouterProvider
import com.example.ai.OpenRouterTransport
import com.example.ai.OpenRouterUsage
import com.example.ai.ParallelFallbackFailedException
import com.example.ai.ParallelFallbackManager
import com.example.ai.PipelineMetrics
import com.example.ai.PrimaryHealthState
import com.example.ai.PrimaryVisionAndSolveClient
import com.example.ai.QuestionCategory
import com.example.ai.QuestionDetectionResult
import com.example.ai.ScreenScanResult
import com.example.ai.SecretProvidersRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * التحقق الشامل من المتطلبات العشرة لتشغيل OpenRouter المتوازي ومعالجة HTTP 402/401/429/502/IO/Recovery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParallelOpenRouterVerificationTest {

    private val assistant = GeminiTrainingAssistant()

    private fun sampleDetection(qId: String = "cf_test_42", hasDiagram: Boolean = false): QuestionDetectionResult {
        return QuestionDetectionResult(
            hasProgrammingQuestion = true,
            readSucceeded = true,
            isKeyboardOpen = false,
            questionId = qId,
            primaryCategory = QuestionCategory.PROGRAMMING,
            questions = listOf(
                ExtractedQuestion(
                    number = 1,
                    questionText = "What does console.log(2 + 3) print?",
                    isManualInput = false,
                    category = QuestionCategory.PROGRAMMING,
                    hasDiagramOrTable = hasDiagram
                )
            )
        )
    }

    private fun jsonAnswer(ans: String): String = """
        {
          "traceCheck": "2 + 3 = 5",
          "explanation": "الجمع يساوي $ans",
          "hasUncertainInfo": false,
          "userAnswerCheck": "NONE",
          "detectedUserInput": "",
          "isCurrentQuestionAnswered": false,
          "answers": [{"number": 1, "shortAnswer": "$ans", "isManualInput": false, "copyValue": "$ans"}]
        }
    """.trimIndent()

    private fun quotaFailingPrimary(): PrimaryVisionAndSolveClient = object : PrimaryVisionAndSolveClient {
        override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
        override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
        override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
            throw OpenRouterHttpException(429, null, "QUOTA_EXCEEDED", "Primary quota exceeded")
        }
    }

    // 1. نجاح الموديلين معاً + إثبات التنفيذ المتوازي + اختيار إجابة واحدة مؤكدة + تحديث الحالة الحية
    @Test
    fun `01 both OpenRouter models succeed concurrently with proof logs and verified status`() = runBlocking {
        val activeCalls = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)
        val receivedImages = mutableListOf<String?>()

        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                val cur = activeCalls.incrementAndGet()
                maxConcurrency.updateAndGet { maxOf(it, cur) }
                synchronized(receivedImages) { receivedImages.add(multimodalImageDataUrl) }
                delay(60L)
                activeCalls.decrementAndGet()
                return OpenRouterChatResponse(
                    model = request.model,
                    content = jsonAnswer("5"),
                    usage = OpenRouterUsage(15, 10, 25, 0.0005),
                    latencyMs = 60L,
                    requestId = "req_${request.model}",
                    provider = "openrouter",
                    httpStatus = 200
                )
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val result = orchestrator.solveQuestions(
            sampleDetection(hasDiagram = true),
            multimodalImageDataUrl = "data:image/jpeg;base64,AAAA"
        )
        val status = orchestrator.status.value
        val report = status.lastParallelReport

        assertEquals(2, maxConcurrency.get())
        assertTrue(result.verified)
        assertEquals("5", result.answers.first().shortText)
        assertEquals(OpenRouterHealthState.PARALLEL_ACTIVE, status.openRouterHealthState)
        assertEquals(ModelHealthStatus.WORKING, status.hydrogenHealth)
        assertEquals(ModelHealthStatus.WORKING, status.astraHealth)
        assertNotNull(report)
        assertTrue(report!!.parallelExecution)
        assertEquals("gemini-4-hydrogen: SUCCESS\ngpt-6.3-astra: SUCCESS\nparallel_execution: true", report.formatProofBlock())
        assertTrue(receivedImages.all { it == "data:image/jpeg;base64,AAAA" })

        val uiText = SecretProvidersRegistry.describeActiveProvidersSummaryArabic(orchestratorStatus = status)
        assertTrue(uiText.contains("التشغيل المتوازي: نجح"))
    }

    // 2. فشل Gemini Hydrogen ونجاح GPT-6.3 Astra
    @Test
    fun `02 hydrogen fails while gpt-6_3-astra succeeds returns single verified answer and PARTIAL_SUCCESS`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(20L)
                if (request.model == OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN) {
                    throw OpenRouterHttpException(502, null, "UPSTREAM_502", "Bad Gateway")
                }
                return OpenRouterChatResponse(request.model, jsonAnswer("42"), OpenRouterUsage(10, 8, 18, 0.001), 20L)
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        val status = orchestrator.status.value
        assertTrue(result.verified)
        assertEquals("42", result.answers.first().shortText)
        assertEquals(OpenRouterHealthState.PARTIAL_SUCCESS, status.openRouterHealthState)
        assertEquals(ModelHealthStatus.FAILED, status.hydrogenHealth)
        assertEquals(ModelHealthStatus.WORKING, status.astraHealth)
        assertTrue(status.lastParallelReport!!.formatProofBlock().contains("gemini-4-hydrogen: FAILED"))
        assertTrue(status.lastParallelReport.formatProofBlock().contains("gpt-6.3-astra: SUCCESS"))
    }

    // 3. فشل GPT-6.3 Astra ونجاح Gemini Hydrogen
    @Test
    fun `03 gpt-6_3-astra fails while hydrogen succeeds returns single verified answer and PARTIAL_SUCCESS`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(20L)
                if (request.model == OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA) {
                    throw OpenRouterHttpException(402, null, "OPENROUTER_INSUFFICIENT_CREDITS", "Insufficient credits")
                }
                return OpenRouterChatResponse(request.model, jsonAnswer("18"), OpenRouterUsage(12, 8, 20, 0.0002), 20L)
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        val status = orchestrator.status.value
        assertTrue(result.verified)
        assertEquals("18", result.answers.first().shortText)
        assertEquals(OpenRouterHealthState.PARTIAL_SUCCESS, status.openRouterHealthState)
        assertEquals(ModelHealthStatus.WORKING, status.hydrogenHealth)
        assertEquals(ModelHealthStatus.FAILED, status.astraHealth)
        assertEquals(402, status.astraLastHttpStatus)
    }

    // 4. فشل الموديلين معاً -> إخفاق صريح وواضح وتحديث الحالة دون اختلاق إجابة
    @Test
    fun `04 both models failing throws ParallelFallbackFailedException with proof logs and FAILED status`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(15L)
                throw OpenRouterHttpException(500, null, "INTERNAL_ERROR", "Server down")
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        val status = orchestrator.status.value
        assertEquals(OpenRouterHealthState.FAILED, status.openRouterHealthState)
        assertEquals(ModelHealthStatus.FAILED, status.hydrogenHealth)
        assertEquals(ModelHealthStatus.FAILED, status.astraHealth)
        val execReport = caught!!.executionReport
        assertNotNull(execReport)
        assertTrue(execReport!!.parallelExecution)
        assertTrue(execReport.formatProofBlock().contains("gemini-4-hydrogen: FAILED"))
        assertTrue(execReport.formatProofBlock().contains("gpt-6.3-astra: FAILED"))
    }

    // 5. نقص رصيد OpenRouter (HTTP 402): لا يُخفى ولا يُكرر بلا فائدة، مع التضييق المحدود فقط عند can only afford
    @Test
    fun `05 openrouter HTTP 402 insufficient credits fails honestly without spam and reports clear Arabic status`() = runBlocking {
        val callCount = AtomicInteger(0)
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                callCount.incrementAndGet()
                delay(10L)
                throw OpenRouterHttpException(
                    statusCode = 402,
                    retryAfterMs = null,
                    errorCode = "OPENROUTER_INSUFFICIENT_CREDITS",
                    message = "OpenRouter HTTP 402: Insufficient credits. Add more credits."
                )
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        // استدعاء واحد فقط لكل موديل (إجمالي 2) بدون تكرار عبثي عند 402!
        assertEquals(2, callCount.get())
        assertTrue(caught!!.hydrogenError is AiProviderError.InsufficientCredits)
        assertEquals(OpenRouterHealthState.INSUFFICIENT_CREDITS, orchestrator.status.value.openRouterHealthState)

        val msg = AIErrorClassifier.diagnosticMessageArabic(caught.hydrogenError)
        assertTrue(msg.contains("402"))
        val uiText = SecretProvidersRegistry.describeActiveProvidersSummaryArabic(orchestratorStatus = orchestrator.status.value)
        assertTrue(uiText.contains("نقص الرصيد"))

        // التحقق أن تعديل max_tokens لمرة واحدة يعمل فقط إذا سمحت الرسالة بـ >= 512 توكن
        assertEquals(900, ParallelFallbackManager.extractAffordableTokensForRetry("You can only afford 900 tokens", 1536))
        assertEquals(null, ParallelFallbackManager.extractAffordableTokensForRetry("You can only afford 100 tokens", 1536))
    }

    // 6. مفتاح OpenRouter غير صالح (HTTP 401)
    @Test
    fun `06 invalid OpenRouter key HTTP 401 fails fast and updates UNAUTHORIZED status without exposing secrets`() = runBlocking {
        val calls = AtomicInteger(0)
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                calls.incrementAndGet()
                delay(10L)
                throw OpenRouterHttpException(401, null, "INVALID_API_KEY", "Invalid API key sk-or-v1-leaked999")
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        assertEquals(2, calls.get())
        assertTrue(caught!!.hydrogenError is AiProviderError.Unauthorized)
        assertEquals(OpenRouterHealthState.UNAUTHORIZED, orchestrator.status.value.openRouterHealthState)
        assertFalse(caught.executionReport!!.formatCompactTimingsLine().contains("sk-or-v1"))
        val uiText = SecretProvidersRegistry.describeActiveProvidersSummaryArabic(orchestratorStatus = orchestrator.status.value)
        assertTrue(uiText.contains("401"))
    }

    // 7. HTTP 429 مع Retry-After
    @Test
    fun `07 HTTP 429 with Retry-After classifies RateLimited accurately and updates RATE_LIMITED state`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(10L)
                throw OpenRouterHttpException(429, 21_000L, "RATE_LIMIT_EXCEEDED", "Too many requests")
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        assertTrue(caught!!.hydrogenError is AiProviderError.RateLimited)
        assertEquals(21_000L, (caught.hydrogenError as AiProviderError.RateLimited).retryAfterMs)
        assertEquals(OpenRouterHealthState.RATE_LIMITED, orchestrator.status.value.openRouterHealthState)
        assertEquals(21_000L, OpenRouterProvider.parseRetryAfterMs("21"))
    }

    // 8. HTTP 502 معطّل من المزود
    @Test
    fun `08 HTTP 502 is classified as ServerError and updates model HTTP status accurately`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(10L)
                throw OpenRouterHttpException(502, null, "UPSTREAM_502", "Bad Gateway from provider")
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        assertTrue(caught!!.hydrogenError is AiProviderError.ServerError)
        assertEquals(502, (caught.hydrogenError as AiProviderError.ServerError).httpCode)
        assertEquals(502, orchestrator.status.value.hydrogenLastHttpStatus)
        assertEquals(502, orchestrator.status.value.astraLastHttpStatus)
    }

    // 9. انقطاع الشبكة (IOException)
    @Test
    fun `09 network outage IOException sets CONNECTION_ERROR without mislabeling as quota`() = runBlocking {
        val transport = object : OpenRouterTransport {
            override suspend fun chatCompletion(
                request: OpenRouterChatRequest,
                multimodalImageDataUrl: String?,
                timeoutMs: Long
            ): OpenRouterChatResponse {
                delay(10L)
                throw IOException("Network unreachable")
            }
        }

        val orchestrator = AIOrchestrator(
            primaryClient = quotaFailingPrimary(),
            openRouterTransport = transport,
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        var caught: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(sampleDetection())
        } catch (e: ParallelFallbackFailedException) {
            caught = e
        }

        assertNotNull(caught)
        assertTrue(caught!!.hydrogenError is AiProviderError.NetworkError)
        assertFalse(AIErrorClassifier.isQuotaRelated(caught.hydrogenError))
        assertEquals(OpenRouterHealthState.CONNECTION_ERROR, orchestrator.status.value.openRouterHealthState)
        val uiText = SecretProvidersRegistry.describeActiveProvidersSummaryArabic(orchestratorStatus = orchestrator.status.value)
        assertTrue(uiText.contains("فشل الاتصال"))
    }

    // 10. تعافي Gemini الأساسي تلقائياً بعد انتهاء فترة الـ Cooldown دون قطع الطلبات
    @Test
    fun `10 primary Gemini automatically recovers from COOLDOWN to HEALTHY on subsequent request`() = runBlocking {
        var nowMs = 5_000L
        var failPrimary = true
        val primaryAttempts = AtomicInteger(0)

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    primaryAttempts.incrementAndGet()
                    if (failPrimary) throw OpenRouterHttpException(429, null, "QUOTA", "Quota exhausted")
                    return ScreenScanResult(
                        hasProgrammingQuestion = true,
                        isKeyboardOpen = false,
                        isCurrentQuestionAnswered = false,
                        userAnswerCheck = com.example.ai.UserAnswerCheck.NONE,
                        detectedUserInput = "",
                        answers = listOf(com.example.service.OrderedBubbleAnswer(1, "5")),
                        questionFingerprint = detection.questionId,
                        modelUsed = "gemini-4-hydrogen",
                        verified = true
                    )
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(
                    request: OpenRouterChatRequest,
                    multimodalImageDataUrl: String?,
                    timeoutMs: Long
                ): OpenRouterChatResponse {
                    delay(10L)
                    return OpenRouterChatResponse(request.model, jsonAnswer("5"))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            nowMsFn = { nowMs },
            baseCooldownMs = 20_000L
        )

        orchestrator.solveQuestions(sampleDetection("cf_1"))
        assertEquals(PrimaryHealthState.COOLDOWN, orchestrator.status.value.primaryHealthState)

        nowMs += 25_000L
        failPrimary = false
        val recovered = orchestrator.solveQuestions(sampleDetection("cf_2"))
        assertEquals("gemini-4-hydrogen", recovered.modelUsed)
        assertEquals(PrimaryHealthState.HEALTHY, orchestrator.status.value.primaryHealthState)
        assertEquals(1, orchestrator.status.value.primaryRecoveriesCount)
        assertEquals(2, primaryAttempts.get())
    }
}
