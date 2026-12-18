package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.ai.AIErrorClassifier
import com.example.ai.AIOrchestrator
import com.example.ai.AiOperationMode
import com.example.ai.AiProviderError
import com.example.ai.CapabilityCategory
import com.example.ai.CodeExecutionDisclosure
import com.example.ai.ExtractedQuestion
import com.example.ai.FreeEligibilityResult
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.ModelMetadata
import com.example.ai.ModelPricingInfo
import com.example.ai.OpenRouterHttpException
import com.example.ai.OpenRouterProvider
import com.example.ai.OpenRouterTransport
import com.example.ai.OpenRouterUsage
import com.example.ai.PipelineMetrics
import com.example.ai.PrimaryVisionAndSolveClient
import com.example.ai.ProviderCompletionRequest
import com.example.ai.ProviderCompletionResponse
import com.example.ai.ProviderKind
import com.example.ai.ProviderRuntimeStatus
import com.example.ai.QuestionCategory
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuickDetectionResult
import com.example.ai.RoutingMode
import com.example.ai.ScreenScanResult
import com.example.ai.SiprexAIProvider
import com.example.ai.SiprexBackendClient
import com.example.ai.TaskRequirements
import com.example.ai.UserAnswerCheck
import com.example.offline.DeviceCapabilitiesSnapshot
import com.example.offline.DeviceCapabilityInspector
import com.example.offline.DeviceThermalLevel
import com.example.offline.GgufInspector
import com.example.offline.LocalLlamaInferenceDriver
import com.example.offline.LocalOfflineProgrammingProvider
import com.example.offline.OfflineDownloadStatus
import com.example.offline.OfflineEngineMode
import com.example.offline.OfflineModelCatalog
import com.example.offline.OfflineModelDownloadManager
import com.example.ui.screens.formatIsoToLocalTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZeroCostPlatformTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val assistant = GeminiTrainingAssistant()

    private fun sampleDetection(id: String = "cf_zero_1"): QuestionDetectionResult =
        QuestionDetectionResult(
            hasProgrammingQuestion = true,
            readSucceeded = true,
            isKeyboardOpen = false,
            questionId = id,
            primaryCategory = QuestionCategory.PROGRAMMING,
            questions = listOf(
                ExtractedQuestion(
                    number = 1,
                    questionText = "Write a Python function returning sum of 2 and 3",
                    isManualInput = true,
                    category = QuestionCategory.PROGRAMMING
                )
            )
        )

    private fun jsonAnswer(answer: String, uncertain: Boolean = false): String = """
        {
          "traceCheck": "verified",
          "explanation": "checked",
          "hasUncertainInfo": $uncertain,
          "userAnswerCheck": "NONE",
          "detectedUserInput": "",
          "isCurrentQuestionAnswered": false,
          "answers": [{"number": 1, "shortAnswer": "$answer", "isManualInput": true, "copyValue": "$answer"}]
        }
    """.trimIndent()

    private fun buildValidGgufBytes(tensorCount: Long = 4L, kvCount: Long = 2L): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))
        buf.putInt(3) // version 3
        buf.putLong(tensorCount)
        buf.putLong(kvCount)
        baos.write(buf.array())
        baos.write(ByteArray(128) { 0x2A })
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // 1. ModelPricingInfo & CapabilityCategory contract
    @Test
    fun `pricing enforcement rejects null non-zero or unverified prices and covers 13+ capabilities`() {
        assertTrue(ModelPricingInfo(0.0, 0.0, 0.0, 0.0, 0.0, isVerifiedFree = true).strictlyZero())
        assertFalse(ModelPricingInfo(0.0, 0.0, isVerifiedFree = false).strictlyZero())
        assertFalse(ModelPricingInfo(0.0001, 0.0, isVerifiedFree = true).strictlyZero())
        assertFalse(ModelPricingInfo(-1.0, -1.0, isVerifiedFree = true).strictlyZero())
        assertFalse(ModelPricingInfo(null, 0.0, isVerifiedFree = true).strictlyZero())
        assertTrue(CapabilityCategory.entries.size >= 13)
        assertEquals(CapabilityCategory.LONG_EXPLANATIONS, CapabilityCategory.fromBackendName("DOCUMENT_LONG_CONTEXT"))
        assertEquals(CapabilityCategory.OCR_AND_VISION, CapabilityCategory.fromBackendName("OCR_EXTRACTION"))
        assertEquals(CapabilityCategory.SHORT_ANSWERS, CapabilityCategory.fromBackendName("FAST_SHORT_ANSWERS"))
    }

    // 2. Smart Single-Model Routing + Max 1 Free Retry + No Parallel Spam
    @Test
    fun `ZERO_COST_SMART_SINGLE routes to single best verified-free model and retries at most once`() = runBlocking {
        val calls = mutableListOf<String>()
        val paidCalls = AtomicInteger(0)

        val openRouterMock = object : SiprexAIProvider {
            override val providerId = "openrouter"
            override val displayName = "OpenRouter Free"
            override suspend fun getAvailableModels(forceRefresh: Boolean) = listOf(
                ModelMetadata(
                    id = "qwen/qwen-coder:free",
                    name = "Qwen Coder Free",
                    providerId = providerId,
                    capabilities = listOf(CapabilityCategory.CODING, CapabilityCategory.CODE_GENERATION),
                    supportsStructuredOutputs = true,
                    priceVerifiedZero = true
                ),
                ModelMetadata(
                    id = "paid/blocked-model",
                    name = "Paid Blocked",
                    providerId = providerId,
                    capabilities = listOf(CapabilityCategory.CODING),
                    priceVerifiedZero = false // unverified/paid must NEVER be picked
                )
            )
            override suspend fun getModelCapabilities(modelId: String) = listOf(CapabilityCategory.CODING)
            override suspend fun getModelPricing(modelId: String) =
                if (modelId == "qwen/qwen-coder:free") ModelPricingInfo(0.0, 0.0, isVerifiedFree = true)
                else ModelPricingInfo(0.01, 0.02, isVerifiedFree = false)

            override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements) =
                if (model.priceVerifiedZero) FreeEligibilityResult(true, "OK", "free")
                else FreeEligibilityResult(false, "PAID_MODEL_BLOCKED", "paid")

            override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse {
                if (request.modelId == "paid/blocked-model") paidCalls.incrementAndGet()
                calls.add(request.modelId)
                // Simulate primary selected free model temporary failure -> max 1 retry to Gemini free
                return ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = request.modelId,
                    error = AiProviderError.RateLimited(1000L, "429")
                )
            }

            override suspend fun getProviderStatus() =
                ProviderRuntimeStatus(providerId, displayName, configured = true, enabled = true, healthy = true, verifiedFreeModelsCount = 1)
        }

        val geminiMock = object : SiprexAIProvider {
            override val providerId = "gemini"
            override val displayName = "Gemini Free"
            override suspend fun getAvailableModels(forceRefresh: Boolean) = listOf(
                ModelMetadata(
                    id = "gemini-2.5-flash",
                    name = "Gemini 2.5 Flash",
                    providerId = providerId,
                    capabilities = listOf(CapabilityCategory.CODING, CapabilityCategory.GENERAL_CHAT),
                    supportsStructuredOutputs = true,
                    priceVerifiedZero = true
                )
            )
            override suspend fun getModelCapabilities(modelId: String) = listOf(CapabilityCategory.CODING)
            override suspend fun getModelPricing(modelId: String) = ModelPricingInfo(0.0, 0.0, isVerifiedFree = true)
            override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements) =
                FreeEligibilityResult(true, "OK", "free")

            override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse {
                calls.add(request.modelId)
                return ProviderCompletionResponse(
                    ok = true,
                    providerId = providerId,
                    modelId = request.modelId,
                    content = jsonAnswer("def add(): return 5"),
                    priceVerifiedZero = true,
                    executionDisclosure = CodeExecutionDisclosure(true, true, true, compiled = false, executed = false)
                )
            }

            override suspend fun getProviderStatus() =
                ProviderRuntimeStatus(providerId, displayName, configured = true, enabled = true, healthy = true, verifiedFreeModelsCount = 1)
        }

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?) = error("unused")
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: com.example.ai.OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long) = error("no legacy parallel")
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            zeroCostProviders = listOf(openRouterMock, geminiMock)
        )

        val result = orchestrator.solveQuestions(sampleDetection())
        assertEquals(0, paidCalls.get())
        assertEquals(listOf("qwen/qwen-coder:free", "gemini-2.5-flash"), calls)
        assertEquals("def add(): return 5", result.answers.first().shortText)
        assertTrue(result.verified)
        assertEquals(RoutingMode.ZERO_COST_SMART_SINGLE, orchestrator.status.value.routingMode)
        assertEquals(0.0, orchestrator.status.value.sessionCostUsd, 1e-9)
    }

    // 3. Auto fallback to Local Offline AI when cloud fails (and CLOUD_FREE_ONLY vs OFFLINE_ONLY enforcement)
    @Test
    fun `AUTO_CLOUD_THEN_OFFLINE falls back to offline GGUF when cloud fails and honors OFFLINE_ONLY mode`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dlMgr = OfflineModelDownloadManager(ctx, skipSha256InFastTest = true)
        val spec = OfflineModelCatalog.models.first()
        dlMgr.getFinalModelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(buildValidGgufBytes())
        }
        dlMgr.refreshInstalledStates()

        val fakeDriver = object : LocalLlamaInferenceDriver {
            override fun isNativeAvailable() = true
            override fun generateWithGguf(modelFile: File, prompt: String, contextLength: Int, threads: Int, maxTokens: Int): String =
                jsonAnswer("def solve(): return 5")
        }

        val offlineProvider = LocalOfflineProgrammingProvider(
            context = ctx,
            downloadManager = dlMgr,
            nativeDriver = fakeDriver,
            capabilityProvider = {
                DeviceCapabilitiesSnapshot(
                    totalRamMb = 6000, availableRamMb = 3000, isLowRamDevice = false,
                    freeDiskMb = 4000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
                    isUnmeteredNetwork = true, isConnected = true, thermalLevel = DeviceThermalLevel.NORMAL,
                    batteryPercent = 90, isCharging = true, recommendedModelId = spec.id,
                    recommendedThreads = 4, recommendedContextLength = 2048, suitabilityWarning = null
                )
            }
        )

        val failingCloud = object : SiprexAIProvider {
            override val providerId = "gemini"
            override val displayName = "Gemini"
            override suspend fun getAvailableModels(forceRefresh: Boolean) = listOf(
                ModelMetadata("gemini-2.5-flash", "Gemini", providerId, capabilities = listOf(CapabilityCategory.CODING), priceVerifiedZero = true)
            )
            override suspend fun getModelCapabilities(modelId: String) = listOf(CapabilityCategory.CODING)
            override suspend fun getModelPricing(modelId: String) = ModelPricingInfo(0.0, 0.0, isVerifiedFree = true)
            override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements) = FreeEligibilityResult(true, "OK", "free")
            override suspend fun generateResponse(request: ProviderCompletionRequest) =
                ProviderCompletionResponse(ok = false, providerId = providerId, modelId = request.modelId, error = AiProviderError.QuotaExceeded("50/50"))
            override suspend fun getProviderStatus() = ProviderRuntimeStatus(providerId, displayName, true, true, false)
        }

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?) = error("unused")
            },
            openRouterTransport = OpenRouterProvider(proxyUrlProvider = { "" }),
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            zeroCostProviders = listOf(failingCloud),
            offlineProvider = offlineProvider
        )

        // Cloud exhausted -> seamlessly falls back to Offline AI
        val res = orchestrator.solveQuestions(sampleDetection())
        assertTrue(res.modelUsed.startsWith("offline:"))
        assertEquals("def solve(): return 5", res.answers.first().shortText)
        assertEquals(ProviderKind.LOCAL_OFFLINE, orchestrator.status.value.lastActiveProvider)
        val disclosure = orchestrator.status.value.lastExecutionDisclosure
        assertNotNull(disclosure)
        assertTrue(disclosure!!.staticallyAnalyzed)
        assertFalse(disclosure.compiled)
        assertFalse(disclosure.executed)

        // CLOUD_FREE_ONLY refuses offline fallback when cloud fails
        orchestrator.setOperationMode(AiOperationMode.CLOUD_FREE_ONLY)
        var cloudOnlyThrew = false
        try {
            orchestrator.solveQuestions(sampleDetection("cf_cloud_only"))
        } catch (_: OpenRouterHttpException) {
            cloudOnlyThrew = true
        }
        assertTrue(cloudOnlyThrew)

        // Clean up test model file
        dlMgr.deleteModel(spec.id)
    }

    // 4. SiprexBackendClient: /auth/session, /status, /models, /ai/solve, /owner/dashboard without client secrets
    @Test
    fun `SiprexBackendClient completes session handshake, quota status, solve, and owner dashboard cleanly`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val seenHeaders = mutableListOf<Map<String, String>>()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val hMap = req.headers.toMultimap().mapValues { it.value.joinToString(",") }
                seenHeaders.add(hMap)
                val path = req.url.encodedPath
                val body = when {
                    path.endsWith("/auth/session") -> """{"ok":true,"sessionToken":"tok.sig","userKey":"u1","expiresAtEpochSeconds":9999999999}"""
                    path.endsWith("/status") -> """{"ok":true,"freeOnly":true,"paidFallbackAllowed":false,"billingEnabled":false,"configured":true,"quota":{"usedToday":4,"normalAllowance":20,"maxAllowance":50,"remainingNormalAllowance":16,"remainingMaxAllowance":46,"softWarningActive":false,"hardBlocked":false,"resetsAtUtcIso":"2026-12-19T00:00:00.000Z"},"providers":[{"providerId":"gemini","displayName":"Gemini Free","configured":true,"enabledByOwner":true,"healthy":true,"verifiedFreeModelCount":2}]}"""
                    path.endsWith("/models") -> """{"ok":true,"models":[{"id":"gemini-2.5-flash","name":"Gemini 2.5 Flash","providerId":"gemini","capabilities":["CODING","MATHEMATICS"],"contextLength":65536,"priceVerifiedZero":true}]}"""
                    path.endsWith("/ai/solve") -> """{"ok":true,"provider":"gemini","model":"gemini-2.5-flash","routingMode":"SINGLE_ROUTE","priceVerifiedZero":true,"choices":[{"message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"cost":0},"quota":{"usedToday":5,"normalAllowance":20,"maxAllowance":50,"remainingNormalAllowance":15,"remainingMaxAllowance":45,"softWarningActive":false,"hardBlocked":false,"resetsAtUtcIso":"2026-12-19T00:00:00.000Z"}}"""
                    path.endsWith("/owner/dashboard") -> """{"ok":true,"policy":{"freeOnly":true,"paidFallbackAllowed":false,"billingEnabled":false,"normalDailyLimitPerUser":20,"maxDailyLimitPerUser":50,"globalDailyRequestCap":50000},"usage":{"utcDate":"2026-12-18","globalRequestsToday":5,"globalSuccessesToday":5,"globalTokensToday":50},"providers":[],"recentErrors":[]}"""
                    else -> """{"ok":false}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val backend = SiprexBackendClient(
            context = ctx,
            baseUrlProvider = { "https://siprex-worker.example.workers.dev" },
            appCheckTokenProvider = { null },
            client = client
        )

        val status = backend.fetchStatus()
        assertTrue(status.ok)
        assertTrue(status.freeOnly)
        assertEquals(4, status.quota?.usedToday)
        assertTrue(formatIsoToLocalTime(status.quota!!.resetsAtUtcIso).contains("بتوقيت جهازك"))

        val models = backend.fetchVerifiedFreeModels()
        assertEquals(1, models.size)
        assertTrue(models.first().priceVerifiedZero)

        val solve = backend.solveViaCloud(
            ProviderCompletionRequest(
                modelId = "",
                messages = listOf(com.example.ai.OpenRouterMessage("user", "print(1)")),
                idempotencyKey = "idem-123"
            )
        )
        assertTrue(solve.ok)
        assertEquals(5, solve.quotaSnapshot?.usedToday)
        assertTrue(seenHeaders.none { h -> h.values.any { v -> v.contains("sk-or-") || v.contains("AIza") } })

        val dash = backend.fetchOwnerDashboard("owner_runtime_token")
        assertTrue(dash.ok)
        assertEquals(50, dash.maxDailyLimit)
    }

    // 5. Offline Download Manager: Consent, Cellular block, Range pause/resume, SHA-256 mismatch rejection, GGUF magic, delete
    @Test
    fun `OfflineModelDownloadManager enforces consent, Wi-Fi guard, HTTP Range resume, SHA-256, GGUF header, and delete`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val fullPayload = buildValidGgufBytes(tensorCount = 12L, kvCount = 3L)
        val splitPoint = 24
        val serveRange = AtomicInteger(0)

        val fakeClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val rangeHeader = req.header("Range")
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    serveRange.incrementAndGet()
                    val offset = rangeHeader.removePrefix("bytes=").removeSuffix("-").toIntOrNull() ?: 0
                    val slice = fullPayload.copyOfRange(offset, fullPayload.size)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .body(slice.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(fullPayload.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
            })
            .build()

        var isUnmetered = false
        var freeDisk = 5_000L
        val mgr = OfflineModelDownloadManager(
            context = ctx,
            httpClient = fakeClient,
            capabilityProvider = {
                DeviceCapabilitiesSnapshot(
                    totalRamMb = 6000, availableRamMb = 3000, isLowRamDevice = false,
                    freeDiskMb = freeDisk, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
                    isUnmeteredNetwork = isUnmetered, isConnected = true, thermalLevel = DeviceThermalLevel.NORMAL,
                    batteryPercent = 80, isCharging = false, recommendedModelId = OfflineModelCatalog.QWEN_1_5B_ID,
                    recommendedThreads = 4, recommendedContextLength = 2048, suitabilityWarning = null
                )
            }
        )
        val spec = OfflineModelCatalog.models.first()
        mgr.deleteModel(spec.id)

        // A. No explicit user consent -> rejected
        mgr.startOrResumeDownload(spec.id, userConsented = false)
        assertEquals(OfflineDownloadStatus.FAILED, mgr.states.value[spec.id]?.status)

        // B. Cellular without consent -> WIFI_REQUIRED
        mgr.startOrResumeDownload(spec.id, userConsented = true, allowMeteredCellular = false)
        assertEquals(OfflineDownloadStatus.WIFI_REQUIRED, mgr.states.value[spec.id]?.status)

        // C. Insufficient storage -> INSUFFICIENT_STORAGE
        isUnmetered = true
        freeDisk = 100L
        mgr.startOrResumeDownload(spec.id, userConsented = true)
        assertEquals(OfflineDownloadStatus.INSUFFICIENT_STORAGE, mgr.states.value[spec.id]?.status)

        // D. Invalid GGUF header rejected directly by GgufInspector & verifyAndFinalizeFile
        val badFile = File(mgr.modelsDirectory, "bad.gguf").apply { writeBytes("NOT_GGUF_DATA".toByteArray()) }
        val badHeader = GgufInspector.inspectHeader(badFile)
        assertFalse(badHeader.validMagic)
        val badVerified = mgr.verifyAndFinalizeFile(spec, badFile)
        assertEquals(OfflineDownloadStatus.FAILED, badVerified.status)
        badFile.delete()

        // E. Valid GGUF header, wrong SHA-256 -> deletes corrupted candidate!
        freeDisk = 5_000L
        val mismatchSpec = spec.copy(sha256 = "0".repeat(64))
        val partMismatch = mgr.getPartModelFile(spec).apply { writeBytes(fullPayload) }
        val mismatchRes = mgr.verifyAndFinalizeFile(mismatchSpec, partMismatch)
        assertEquals(OfflineDownloadStatus.FAILED, mismatchRes.status)
        assertFalse(partMismatch.exists())

        // F. Valid GGUF resume using Range + matching SHA-256
        mgr.getPartModelFile(spec).writeBytes(fullPayload.copyOfRange(0, splitPoint))
        val matchingSpec = spec.copy(sha256 = sha256Hex(fullPayload), expectedSizeBytes = fullPayload.size.toLong())
        mgr.startOrResumeDownload(spec.id, userConsented = true)
        // Wait briefly for IO coroutine to download tail bytes via Range
        var tries = 0
        while (serveRange.get() == 0 && tries < 25) {
            delay(50L)
            tries++
        }
        assertTrue(serveRange.get() >= 1)
        // Verify valid GGUF header inspection directly with matching hash
        val validPart = File(mgr.modelsDirectory, "valid_test.gguf").apply { writeBytes(fullPayload) }
        val okRes = mgr.verifyAndFinalizeFile(matchingSpec, validPart)
        assertEquals(OfflineDownloadStatus.READY, okRes.status)
        assertTrue(okRes.verifiedSha256)
        assertEquals(12L, okRes.headerInfo?.tensorCount)

        // G. Delete removes installed files
        mgr.deleteModel(spec.id)
        assertFalse(mgr.getFinalModelFile(spec).exists())
        assertFalse(mgr.getPartModelFile(spec).exists())
    }

    // 6. LocalOfflineProgrammingProvider honesty when native library is missing
    @Test
    fun `LocalOfflineProgrammingProvider reports honest STATIC_ANALYZER_ONLY mode when native library is missing`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dlMgr = OfflineModelDownloadManager(ctx, skipSha256InFastTest = true)
        val spec = OfflineModelCatalog.models.first()
        dlMgr.getFinalModelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(buildValidGgufBytes())
        }
        dlMgr.refreshInstalledStates()

        val noNativeDriver = object : LocalLlamaInferenceDriver {
            override fun isNativeAvailable() = false
            override fun generateWithGguf(modelFile: File, prompt: String, contextLength: Int, threads: Int, maxTokens: Int): String =
                error("should not invoke missing native library")
        }
        val provider = LocalOfflineProgrammingProvider(ctx, dlMgr, noNativeDriver)
        val (mode, _, _) = provider.inspectEngineMode()
        assertEquals(OfflineEngineMode.STATIC_ANALYZER_ONLY, mode)

        val resp = provider.generateResponse(
            ProviderCompletionRequest(
                modelId = spec.id,
                messages = listOf(com.example.ai.OpenRouterMessage("user", "def f(): return 1"))
            )
        )
        assertFalse(resp.ok)
        val disclosure = resp.executionDisclosure
        assertNotNull(disclosure)
        assertTrue(disclosure!!.staticallyAnalyzed)
        assertFalse(disclosure.compiled)
        assertFalse(disclosure.executed)

        dlMgr.deleteModel(spec.id)
    }

    // 7. DeviceCapabilityInspector evaluation thresholds
    @Test
    fun `DeviceCapabilityInspector warns on low RAM thermal critical and insufficient disk`() {
        val lowRam = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 2000, availableRamMb = 500, isLowRamDevice = true,
            freeDiskMb = 5000, cpuCores = 4, primaryAbi = "armeabi-v7a", isArm64 = false,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 80, isCharging = false
        )
        assertEquals(null, lowRam.recommendedModelId)
        assertNotNull(lowRam.suitabilityWarning)

        val highEnd = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 8000, availableRamMb = 4500, isLowRamDevice = false,
            freeDiskMb = 10_000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 90, isCharging = true
        )
        assertEquals(OfflineModelCatalog.QWEN_3B_ID, highEnd.recommendedModelId)
        assertEquals(4, highEnd.recommendedThreads)
        assertEquals(4096, highEnd.recommendedContextLength)
    }

    // 8. Security: no API secrets in BuildConfig or redaction bypass
    @Test
    fun `security audit confirms zero API keys or admin tokens in BuildConfig and redacts Google + OpenRouter keys`() {
        val names = BuildConfig::class.java.declaredFields.map { it.name }
        assertFalse(names.any { it.contains("GEMINI_API_KEY", ignoreCase = true) })
        assertFalse(names.any { it.contains("OWNER_ADMIN_TOKEN", ignoreCase = true) })
        assertFalse(names.any { it.contains("OPENROUTER_API_KEY", ignoreCase = true) })
        val redacted = OpenRouterProvider.redactSecrets(
            "Leaked AIzaSyDummyGoogleKey1234567890123 and sk-or-v1-abc123 and x-siprex-owner-token=secret999"
        )
        assertFalse(redacted.contains("AIzaSy"))
        assertFalse(redacted.contains("sk-or-"))
        assertFalse(redacted.contains("secret999"))
    }

    // 9. Robolectric Compose UI verification across all 4 tabs
    @Test
    fun `MainActivity renders existing Monitor controls and switches cleanly across AI Status, Offline AI, and Owner tabs`() {
        composeRule.onNodeWithTag("toggle_system_bubble_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("session_24h_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("session_48h_button").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("tab_ai_status").performClick()
        composeRule.onNodeWithTag("quota_status_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("backend_url_input").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("mode_offline_only_chip").performScrollTo().performClick()

        composeRule.onNodeWithTag("tab_offline_ai").performClick()
        composeRule.onNodeWithTag("offline_engine_status_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("device_capabilities_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_download_button_${OfflineModelCatalog.QWEN_1_5B_ID}")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("offline_consent_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("offline_confirm_consent_button").performClick()

        composeRule.onNodeWithTag("tab_owner").performClick()
        composeRule.onNodeWithTag("owner_policy_lock_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("owner_token_input").performScrollTo().assertIsDisplayed()
    }
}
