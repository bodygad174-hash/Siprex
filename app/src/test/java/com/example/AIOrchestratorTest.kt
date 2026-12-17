package com.example

import android.graphics.Bitmap
import com.example.ai.AIErrorClassifier
import com.example.ai.AIOrchestrator
import com.example.ai.AIUsageTracker
import com.example.ai.AiProviderError
import com.example.ai.AnswerDecisionEngine
import com.example.ai.AnswerValidator
import com.example.ai.DecisionOutcome
import com.example.ai.ExtractedQuestion
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.IndependentVerifier
import com.example.ai.OpenRouterChatRequest
import com.example.ai.OpenRouterChatResponse
import com.example.ai.OpenRouterHttpException
import com.example.ai.OpenRouterProvider
import com.example.ai.OpenRouterTransport
import com.example.ai.OpenRouterUsage
import com.example.ai.ParallelFallbackExecution
import com.example.ai.ParallelFallbackFailedException
import com.example.ai.ParallelFallbackManager
import com.example.ai.PipelineMetrics
import com.example.ai.PrimaryHealthState
import com.example.ai.PrimaryVisionAndSolveClient
import com.example.ai.ProviderKind
import com.example.ai.QuestionCategory
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuestionSessionManager
import com.example.ai.QuickDetectionResult
import com.example.ai.ScreenScanResult
import com.example.ai.UserAnswerCheck
import com.example.service.FloatingBubbleService
import com.example.service.OrderedBubbleAnswer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AIOrchestratorTest {

    private val assistant = GeminiTrainingAssistant()

    private fun sampleDetection(
        id: String = "cf_1_test",
        qText: String = "What does console.log(2 + 3) print?",
        category: QuestionCategory = QuestionCategory.PROGRAMMING,
        manual: Boolean = false
    ) = QuestionDetectionResult(
        hasProgrammingQuestion = true,
        readSucceeded = true,
        isKeyboardOpen = false,
        questionId = id,
        questions = listOf(ExtractedQuestion(1, qText, isManualInput = manual, category = category)),
        primaryCategory = category
    )

    private fun jsonAnswer(
        answer: String,
        uncertain: Boolean = false,
        manual: Boolean = false,
        userCheck: String = "NONE"
    ): String {
        return """
            {
              "traceCheck": "verified step by step",
              "explanation": "checked output",
              "hasUncertainInfo": $uncertain,
              "userAnswerCheck": "$userCheck",
              "detectedUserInput": "",
              "isCurrentQuestionAnswered": false,
              "answers": [{"number": 1, "shortAnswer": "$answer", "isManualInput": $manual, "copyValue": "$answer"}]
            }
        """.trimIndent()
    }

    // 1. Gemini الأساسي يعمل بصورة طبيعية — لا يشغل النماذج الاحتياطية دون داعٍ
    @Test
    fun `1 primary Gemini healthy solves without invoking OpenRouter parallel models`() = runBlocking {
        val primaryCalls = AtomicInteger(0)
        val openRouterCalls = AtomicInteger(0)

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = QuickDetectionResult(true, false, "q_1")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = sampleDetection()
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    primaryCalls.incrementAndGet()
                    return ScreenScanResult(
                        hasProgrammingQuestion = true,
                        isKeyboardOpen = false,
                        isCurrentQuestionAnswered = false,
                        userAnswerCheck = UserAnswerCheck.NONE,
                        detectedUserInput = "",
                        answers = listOf(OrderedBubbleAnswer(1, "5")),
                        questionFingerprint = detection.questionId
                    )
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    openRouterCalls.incrementAndGet()
                    error("Should not call OpenRouter when primary succeeds")
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        assertEquals("5", result.answers.first().shortText)
        assertEquals(1, primaryCalls.get())
        assertEquals(0, openRouterCalls.get())
        assertEquals(PrimaryHealthState.HEALTHY, orchestrator.status.value.primaryHealthState)
    }

    // 2 + 7 + 8. نفاد حصة Gemini -> تشغيل الموديلين بالتوازي الفعلي + التحقق عند الاتفاق
    @Test
    fun `2_7_8 primary QuotaExceeded launches Hydrogen and GPT Astra truly in parallel and verifies agreement`() = runBlocking {
        val hydrogenStarted = CompletableDeferred<Unit>()
        val astraStarted = CompletableDeferred<Unit>()
        val modelsCalled = mutableListOf<String>()

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(429, null, "QUOTA_EXCEEDED", "Quota exhausted after 7 requests")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    synchronized(modelsCalled) { modelsCalled.add(request.model) }
                    when (request.model) {
                        OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN -> {
                            hydrogenStarted.complete(Unit)
                            astraStarted.await() // لن يكتمل إلا إذا بدأ الاثنان بالتزامن
                            return OpenRouterChatResponse(request.model, jsonAnswer("5"), OpenRouterUsage(10, 10, 20, 0.001), 120L)
                        }
                        OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA -> {
                            astraStarted.complete(Unit)
                            hydrogenStarted.await()
                            return OpenRouterChatResponse(request.model, jsonAnswer("5"), OpenRouterUsage(10, 10, 20, 0.002), 140L)
                        }
                        else -> error("Unexpected model ${request.model}")
                    }
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        assertEquals("5", result.answers.first().shortText)
        assertTrue(result.verified)
        assertTrue(result.usedFallback)
        assertEquals(2, modelsCalled.size)
        assertTrue(OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN in modelsCalled)
        assertTrue(OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA in modelsCalled)
        assertEquals(PrimaryHealthState.COOLDOWN, orchestrator.status.value.primaryHealthState)
        assertEquals(1, orchestrator.status.value.parallelFailoversCount)
    }

    // 3 + 4. Primary يرجع HTTP 429 أو ServerException/Timeout -> تحويل تلقائي + احترام Retry-After
    @Test
    fun `3_4 primary HTTP 429 and timeout enter cooldown with Retry-After and fail over`() = runBlocking {
        var nowMs = 1_000_000L
        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(statusCode = 429, retryAfterMs = 25_000L, errorCode = "RATE_LIMIT", message = "429")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    return OpenRouterChatResponse(request.model, jsonAnswer("42"), OpenRouterUsage(5, 5, 10, 0.001))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            nowMsFn = { nowMs }
        )

        val res = orchestrator.solveQuestions(sampleDetection())
        assertEquals("42", res.answers.first().shortText)
        assertEquals(PrimaryHealthState.COOLDOWN, orchestrator.status.value.primaryHealthState)
        assertEquals(nowMs + 25_000L, orchestrator.status.value.cooldownUntilMs)
        assertTrue(orchestrator.status.value.lastPrimaryError is AiProviderError.RateLimited)
    }

    // 5. Gemini Hydrogen يعمل وGPT Astra يفشل -> يستمر النظام بالإجابة المحققة من Hydrogen
    @Test
    fun `5 hydrogen succeeds while GPT Astra fails still yields verified single answer`() = runBlocking {
        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(503, null, "SERVER_OVERLOADED", "503 overloaded")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    if (request.model == OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA) {
                        throw OpenRouterHttpException(502, null, "UPSTREAM_ERROR", "Bad Gateway")
                    }
                    return OpenRouterChatResponse(request.model, jsonAnswer("true"))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val res = orchestrator.solveQuestions(sampleDetection())
        assertEquals("true", res.answers.first().shortText)
        assertTrue(res.verified)
    }

    // 6. GPT Astra يعمل وGemini Hydrogen يفشل -> يستمر النظام بالإجابة المحققة من GPT Astra
    @Test
    fun `6 GPT Astra succeeds while Hydrogen fails still yields verified single answer`() = runBlocking {
        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw java.net.SocketTimeoutException("timed out")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    if (request.model == OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN) {
                        throw OpenRouterHttpException(404, null, "MODEL_UNAVAILABLE", "Not found")
                    }
                    return OpenRouterChatResponse(request.model, jsonAnswer("99"))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val res = orchestrator.solveQuestions(sampleDetection())
        assertEquals("99", res.answers.first().shortText)
        assertTrue(res.verified)
    }

    // 8 (عدم التعمية بالاتفاق) + 9 (حل الاختلاف بالتحقق المستقل) + 10 (رفض الإجابة الخاطئة/الناقصة)
    @Test
    fun `8_9_10 AnswerDecisionEngine verifies agreement rejects invalid agreement and breaks ties cleanly`() = runBlocking {
        val validator = AnswerValidator()
        val questions = listOf(ExtractedQuestion(1, "Write valid JS expression returning 5", isManualInput = true, category = QuestionCategory.PROGRAMMING))

        // أ: اتفاق على كود غير متوازن الأقواس -> يُرفض ولا يُقبل أعمى!
        val badCode = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "(() => 5", isManualInput = true, copyValue = "(() => 5")), "cf_1")
        val blindAgreementEngine = AnswerDecisionEngine(validator = validator, independentVerifier = null)
        val rejectedOutcome = blindAgreementEngine.decide(
            questions,
            ParallelFallbackExecution(
                hydrogenCandidate = com.example.ai.ParallelCandidate(OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN, ProviderKind.OPENROUTER_HYDROGEN, "", badCode, 10L, OpenRouterUsage()),
                astraCandidate = com.example.ai.ParallelCandidate(OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA, ProviderKind.OPENROUTER_GPT_ASTRA, "", badCode, 10L, OpenRouterUsage()),
                hydrogenError = null,
                astraError = null
            )
        )
        assertTrue(rejectedOutcome is DecisionOutcome.VerificationFailed)

        // ب: اختلاف بين الموديلين -> استدعاء المحقق المستقل واختيار إجابة واحدة صحيحة
        var verifierCalled = false
        val tieBreakEngine = AnswerDecisionEngine(
            validator = validator,
            independentVerifier = IndependentVerifier { _, _, _ ->
                verifierCalled = true
                ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "(() => 5)()")), "cf_1")
            }
        )
        val goodA = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "(() => 5)()")), "cf_1")
        val altB = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "return 4;")), "cf_1")
        val tieOutcome = tieBreakEngine.decide(
            questions,
            ParallelFallbackExecution(
                hydrogenCandidate = com.example.ai.ParallelCandidate(OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN, ProviderKind.OPENROUTER_HYDROGEN, "", goodA, 10L, OpenRouterUsage()),
                astraCandidate = com.example.ai.ParallelCandidate(OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA, ProviderKind.OPENROUTER_GPT_ASTRA, "", altB, 10L, OpenRouterUsage()),
                hydrogenError = null,
                astraError = null
            )
        )
        assertTrue(verifierCalled)
        assertTrue(tieOutcome is DecisionOutcome.VerifiedSingleAnswer)
        assertEquals("(() => 5)()", (tieOutcome as DecisionOutcome.VerifiedSingleAnswer).answers.first().shortText)
    }

    // 11. كلا الموديلين يفشلان -> نرمي ParallelFallbackFailedException واضحة بدون تكرار لا نهائي
    @Test
    fun `11 both parallel models failing throws ParallelFallbackFailedException with accurate causes`() = runBlocking {
        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(429, null, "QUOTA_EXCEEDED", "Primary quota exhausted")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    if (request.model == OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN) {
                        throw OpenRouterHttpException(402, null, "INSUFFICIENT_CREDITS", "Out of credits")
                    }
                    throw OpenRouterHttpException(401, null, "INVALID_KEY", "Invalid API key")
                }
            },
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
        assertTrue(caught != null)
        assertTrue(caught!!.primaryError is AiProviderError.QuotaExceeded)
        assertTrue(caught.hydrogenError is AiProviderError.InsufficientCredits)
        assertTrue(caught.astraError is AiProviderError.Unauthorized)
    }

    // 12 + تصنيف الأخطاء: انقطاع الإنترنت وأكواد HTTP الحقيقية (400/401/402/403/404/429/502) لا تُسمّى خطأ حصة
    @Test
    fun `12 AIErrorClassifier maps exact HTTP status codes and IOException without mislabeling quota`() {
        val netErr = AIErrorClassifier.classifyBlocking(IOException("Unable to resolve host"))
        assertTrue(netErr is AiProviderError.NetworkError)
        assertFalse(AIErrorClassifier.isQuotaRelated(netErr))
        assertFalse(AIErrorClassifier.diagnosticMessageArabic(netErr).contains("الحصة"))

        assertTrue(AIErrorClassifier.classifyHttpStatus(400) is AiProviderError.BadRequest)
        assertTrue(AIErrorClassifier.classifyHttpStatus(401) is AiProviderError.Unauthorized)
        assertTrue(AIErrorClassifier.classifyHttpStatus(402) is AiProviderError.InsufficientCredits)
        assertTrue(AIErrorClassifier.classifyHttpStatus(403) is AiProviderError.Forbidden)
        assertTrue(AIErrorClassifier.classifyHttpStatus(404) is AiProviderError.ModelUnavailable)
        val rl = AIErrorClassifier.classifyHttpStatus(429, retryAfterMs = 15_000L)
        assertTrue(rl is AiProviderError.RateLimited)
        assertEquals(15_000L, (rl as AiProviderError.RateLimited).retryAfterMs)
        assertTrue(AIErrorClassifier.classifyHttpStatus(502) is AiProviderError.ServerError)
    }

    // 14. QuestionSessionManager LRU Cache + منع تصادم المعرّفات الموضوعية في completedQuestionIds
    @Test
    fun `14 QuestionSessionManager caches verified answers and isQuestionCompleted avoids generic Stage1 collisions`() = runBlocking {
        val mgr = QuestionSessionManager(maxCacheEntries = 2)
        val s1 = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "A1")), "cf_1_a")
        val s2 = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "A2")), "cf_1_b")
        val s3 = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "A3")), "cf_1_c")

        mgr.cacheVerifiedSolution("cf_1_a", s1)
        mgr.cacheVerifiedSolution("cf_1_b", s2)
        assertEquals("A1", mgr.getCachedSolution("cf_1_a")?.answers?.first()?.shortText) // touches cf_1_a
        mgr.cacheVerifiedSolution("cf_1_c", s3) // evicts cf_1_b
        assertEquals(null, mgr.getCachedSolution("cf_1_b"))
        assertEquals("A1", mgr.getCachedSolution("cf_1_a")?.answers?.first()?.shortText)

        // منع تجاهل سؤال برمجي جديد لو أعاد Stage 1 نفس اسم الموضوع q_js_loop
        val completed = setOf("cf_1_done", "q_99887766", "q_js_loop")
        assertTrue(FloatingBubbleService.isQuestionCompleted("cf_1_done", completed))
        assertTrue(FloatingBubbleService.isQuestionCompleted("q_99887766", completed))
        assertFalse(FloatingBubbleService.isQuestionCompleted("q_js_loop", completed))
    }

    // 15. Smart Recovery — العودة التلقائية إلى Gemini الأساسي بعد انتهاء فترة Cooldown
    @Test
    fun `15 Smart Recovery transitions COOLDOWN to PROBING and restores HEALTHY when Gemini recovers`() = runBlocking {
        var nowMs = 10_000L
        var primaryShouldFail = true
        val primaryCalls = AtomicInteger(0)
        val fallbackCalls = AtomicInteger(0)

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    primaryCalls.incrementAndGet()
                    if (primaryShouldFail) {
                        throw OpenRouterHttpException(429, null, "QUOTA_EXCEEDED", "429 quota exceeded")
                    }
                    return ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "RECOVERED")), detection.questionId)
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    fallbackCalls.incrementAndGet()
                    return OpenRouterChatResponse(request.model, jsonAnswer("FALLBACK_OK"))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            nowMsFn = { nowMs },
            baseCooldownMs = 30_000L
        )

        // الطلب 1: Primary يفشل -> يتحول إلى Cooldown + يشغّل OpenRouter بالتوازي
        val r1 = orchestrator.solveQuestions(sampleDetection("cf_q1"))
        assertEquals("FALLBACK_OK", r1.answers.first().shortText)
        assertEquals(PrimaryHealthState.COOLDOWN, orchestrator.status.value.primaryHealthState)
        assertEquals(1, primaryCalls.get())
        assertEquals(2, fallbackCalls.get())

        // الطلب 2 أثناء Cooldown (بعد 10 ثوانٍ فقط) -> يتخطى Primary ويعمل عبر OpenRouter مباشرة بدون انتظار
        nowMs += 10_000L
        val r2 = orchestrator.solveQuestions(sampleDetection("cf_q2"))
        assertEquals("FALLBACK_OK", r2.answers.first().shortText)
        assertEquals(1, primaryCalls.get()) // لم يستدع Primary أثناء التبريد
        assertEquals(4, fallbackCalls.get())

        // الطلب 3 بعد انتهاء Cooldown وشفاء Gemini -> يختبر Primary ويعود تلقائياً إلى HEALTHY!
        primaryShouldFail = false
        nowMs += 25_000L // المجموع +35s > 30s
        val r3 = orchestrator.solveQuestions(sampleDetection("cf_q3"))
        assertEquals("RECOVERED", r3.answers.first().shortText)
        assertEquals(2, primaryCalls.get())
        assertEquals(4, fallbackCalls.get())
        assertEquals(PrimaryHealthState.HEALTHY, orchestrator.status.value.primaryHealthState)
        assertEquals(1, orchestrator.status.value.primaryRecoveriesCount)
    }

    // OpenRouterProvider: تحليل JSON وبناء الطلب بدون تضمين أي مفتاح API داخل الطلب
    @Test
    fun `OpenRouterProvider builds exact chat completion JSON without embedding API keys and parses choices usage`() {
        val provider = OpenRouterProvider(proxyUrlProvider = { "https://example.run.app/api/v1/chat/completions" })
        assertTrue(provider.isConfigured())

        val reqJson = provider.buildRequestJson(
            OpenRouterChatRequest(
                model = OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA,
                messages = listOf(com.example.ai.OpenRouterMessage("user", "console.log(1)")),
                stream = false
            ),
            multimodalImageDataUrl = null
        )
        assertTrue(reqJson.contains("openai/gpt-6.3-astra"))
        assertTrue(reqJson.contains("\"stream\":false"))
        assertFalse(reqJson.contains("\"temperature\""))
        assertFalse(reqJson.contains("sk-or-"))

        val hydrogenJson = provider.buildRequestJson(
            OpenRouterChatRequest(
                model = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                messages = listOf(com.example.ai.OpenRouterMessage("user", "console.log(1)")),
                stream = false,
                temperature = 0.1
            ),
            multimodalImageDataUrl = null
        )
        assertTrue(hydrogenJson.contains("google/gemini-4-hydrogen"))
        assertTrue(hydrogenJson.contains("\"temperature\":0.1"))

        val parsed = provider.parseSuccessResponse(
            """
            {
              "model": "openai/gpt-6.3-astra",
              "choices": [{"message": {"role": "assistant", "content": "{\"answers\":[{\"number\":1,\"shortAnswer\":\"1\"}]}"}}],
              "usage": {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20, "cost": 0.0004}
            }
            """.trimIndent(),
            200
        )
        assertEquals("openai/gpt-6.3-astra", parsed.model)
        assertEquals(20, parsed.usage.totalTokens)
        assertEquals(0.0004, parsed.usage.costUsd, 1e-6)
        assertEquals(15_000L, OpenRouterProvider.parseRetryAfterMs("15"))

        val arrayParsed = provider.parseSuccessResponse(
            """{"model":"google/gemini-4-hydrogen","choices":[{"message":{"role":"assistant","content":[{"type":"text","text":"{\"answers\":[]}"}]}}]}""",
            200
        )
        assertEquals("{\"answers\":[]}", arrayParsed.content)

        val (errCode, errMsg) = OpenRouterProvider.extractErrorDetails(
            """{"error":{"code":402,"message":"Insufficient credits"}}""",
            402
        )
        assertEquals("402", errCode)
        assertEquals("Insufficient credits", errMsg)
    }

    // 13. وصول سؤال جديد أثناء حل سؤال سابق يُلغي النتيجة القديمة ويُظهر فقط نتيجة السؤال الجديد
    @Test
    fun `13 new question arriving mid-solve supersedes stale pipeline via isCurrent guard`() = runBlocking {
        val events = mutableListOf<String>()
        var activeGen = 1L

        val q1 = assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(true, false, "q_old"),
            readFn = { sampleDetection("cf_1_old", "print(1)") },
            solveFn = {
                // محاكاة وصول سؤال جديد أثناء حل السؤال الأول
                activeGen = 2L
                ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "OLD_STALE")), "cf_1_old")
            },
            onDetected = { events.add("detected:$it") },
            onReadingSucceeded = { events.add("read:$it") },
            onSolving = { events.add("solving:$it") },
            onAnswerReady = { qId, res -> events.add("ready:$qId:${res.answers.first().shortText}") },
            onError = { qId, _ -> events.add("error:$qId") },
            isCurrent = { activeGen == 1L }
        )
        assertEquals(null, q1)
        assertFalse(events.any { it.contains("OLD_STALE") })

        val q2 = assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(true, false, "q_new"),
            readFn = { sampleDetection("cf_2_new", "print(2)") },
            solveFn = {
                ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "NEW_FRESH")), "cf_2_new")
            },
            onDetected = { events.add("detected:$it") },
            onReadingSucceeded = { events.add("read:$it") },
            onSolving = { events.add("solving:$it") },
            onAnswerReady = { qId, res -> events.add("ready:$qId:${res.answers.first().shortText}") },
            onError = { qId, _ -> events.add("error:$qId") },
            isCurrent = { activeGen == 2L }
        )
        assertTrue(q2 != null)
        assertTrue(events.any { it == "ready:cf_2_new:NEW_FRESH" })
    }

    // 16. التحقق الأمني: حقول BuildConfig مطابقة للـ Secrets المطلوبة بدون Zhipu أو مفاتيح مكشوفة
    @Test
    fun `16 security check verifies BuildConfig contains exact requested fields`() {
        val buildConfigFields = BuildConfig::class.java.declaredFields.map { it.name }
        assertFalse(buildConfigFields.any { it.contains("ZHIPU", ignoreCase = true) })
        assertTrue(buildConfigFields.any { it == "OPENROUTER_PROXY_URL" })
        assertTrue(buildConfigFields.any { it == "OPENAI_API_KEY" })
        assertTrue(buildConfigFields.any { it == "OPENROUTER_GEMINI_HYDROGEN_API_KEY" })
    }

    // 17. اكتشاف مفاتيح OpenRouter من Secrets وتجاهل القيم الوهمية وإنتاج ملخص آمن للواجهة
    @Test
    fun `17 SecretProvidersRegistry and OpenRouterProvider resolve Secrets keys cleanly without exposing secrets`() {
        assertTrue(com.example.ai.SecretProvidersRegistry.discoverConfiguredDirectProviders().isEmpty())
        assertFalse(com.example.ai.SecretProvidersRegistry.isRealSecretValue("YOUR_OPENROUTER_GPT_ASTRA_KEY"))

        val provider = OpenRouterProvider(
            proxyUrlProvider = { "" },
            hydrogenApiKeyProvider = { "sk-or-v1-hydrogenSecret999" },
            astraApiKeyProvider = { "sk-or-v1-astraSecret888" }
        )
        assertTrue(provider.isConfigured())
        assertEquals(
            com.example.ai.SecretProvidersRegistry.URL_OPENROUTER_CHAT to "sk-or-v1-hydrogenSecret999",
            provider.resolveEndpointAndKey(OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN)
        )
        assertEquals(
            com.example.ai.SecretProvidersRegistry.URL_OPENROUTER_CHAT to "sk-or-v1-astraSecret888",
            provider.resolveEndpointAndKey(OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA)
        )

        val summary = com.example.ai.SecretProvidersRegistry.describeActiveProvidersSummaryArabic(
            openRouterProxyUrl = "",
            hydrogenApiKey = "sk-or-v1-hydrogenSecret999",
            openAiApiKey = "sk-or-v1-astraSecret888"
        )
        assertTrue(summary.contains("Gemini 4 Hydrogen"))
        assertTrue(summary.contains("GPT-6.3 Astra"))
        assertFalse(summary.contains("Secret999"))
        assertFalse(summary.contains("Secret888"))
    }

    // 18. عندما يضاف مفتاح OpenAI مباشر (ليس sk-or-) ويغيب OpenRouter، يعمل كاحتياطي تلقائي عند فشل Gemini
    @Test
    fun `18 orchestrator routes failover to direct OpenAI provider when OpenRouter is unset`() = runBlocking {
        val fakeDescriptor = com.example.ai.DirectProviderDescriptor(
            id = "openai_direct",
            displayNameArabic = "OpenAI",
            providerKind = ProviderKind.OPENAI_DIRECT,
            baseUrl = com.example.ai.SecretProvidersRegistry.URL_OPENAI_CHAT,
            apiKey = "sk-proj-fakeDirectOpenAiKey",
            visionModel = "gpt-4o-mini",
            textModel = "gpt-4o-mini"
        )
        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(429, null, "QUOTA_EXCEEDED", "Quota exhausted")
                }
            },
            openRouterTransport = OpenRouterProvider(
                proxyUrlProvider = { "" },
                hydrogenApiKeyProvider = { "" },
                astraApiKeyProvider = { "" }
            ),
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            directFallbackTransport = object : com.example.ai.DirectFallbackTransport {
                override suspend fun chatCompletion(
                    descriptor: com.example.ai.DirectProviderDescriptor,
                    request: OpenRouterChatRequest,
                    multimodalImageDataUrl: String?,
                    timeoutMs: Long
                ): OpenRouterChatResponse {
                    assertEquals("openai_direct", descriptor.id)
                    return OpenRouterChatResponse(descriptor.textModel, jsonAnswer("77"), OpenRouterUsage(8, 6, 14, 0.0), 95L)
                }
            },
            directProvidersProvider = { listOf(fakeDescriptor) }
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        assertEquals("77", result.answers.first().shortText)
        assertTrue(result.verified)
        assertTrue(result.usedFallback)
        assertEquals(ProviderKind.OPENAI_DIRECT, orchestrator.status.value.lastActiveProvider)
    }
}

