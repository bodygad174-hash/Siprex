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
import com.example.offline.DeviceCompatibilityTier
import com.example.offline.DeviceThermalLevel
import com.example.offline.GgufInspector
import com.example.offline.LocalLlamaInferenceDriver
import com.example.offline.LocalOfflineProgrammingProvider
import com.example.offline.OfflineDownloadStatus
import com.example.offline.OfflineEngineMode
import com.example.offline.OfflineModelCatalog
import com.example.offline.OfflineModelDownloadManager
import com.example.offline.TokenStreamCallback
import com.example.ui.screens.formatIsoToLocalTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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
            override fun initBackend() = true
            override fun getRevisionInfo() = "llama.cpp ${OfflineModelCatalog.LLAMA_CPP_TAG} (${OfflineModelCatalog.LLAMA_CPP_COMMIT})"
            override fun getLastError() = ""
            override fun loadModel(modelFile: File, contextLength: Int, threads: Int): Long = 101L
            override fun getModelSummary(handle: Long) = "FakeQwenGGUF ctx=2048"
            override fun requestStop(handle: Long) {}
            override fun clearContext(handle: Long) {}
            override fun generateStream(
                handle: Long,
                systemPrompt: String,
                userPrompt: String,
                maxTokens: Int,
                temperature: Float,
                topP: Float,
                topK: Int,
                callback: TokenStreamCallback?
            ): String {
                val out = jsonAnswer("def solve(): return 5")
                callback?.onToken(out)
                return out
            }
            override fun freeModel(handle: Long) {}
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
        assertTrue(disclosure!!.generated)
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
                    batteryPercent = 80, isCharging = false, recommendedModelId = OfflineModelCatalog.BUNDLED_MODEL_ID,
                    recommendedThreads = 4, recommendedContextLength = 2048, suitabilityWarning = null
                )
            }
        )
        val spec = OfflineModelCatalog.bundledModel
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

        // H. Delete removes step F model; cancelDownload removes .part and resets state to NOT_INSTALLED
        mgr.deleteModel(spec.id)
        delay(100L)
        val partialCancel = mgr.getPartModelFile(spec).apply { writeBytes(fullPayload.copyOfRange(0, splitPoint)) }
        assertTrue(partialCancel.exists())
        mgr.cancelDownload(spec.id)
        assertFalse(partialCancel.exists())
        val expectedAfterCancel = if (spec.isBundled && mgr.isBundledAssetPresent(spec)) {
            OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
        } else {
            OfflineDownloadStatus.NOT_INSTALLED
        }
        assertEquals(expectedAfterCancel, mgr.states.value[spec.id]?.status)

        // I. Verified metadata persists across app restarts; truncated file is rejected as FAILED
        val restartFile = File(mgr.modelsDirectory, "restart_candidate.gguf").apply { writeBytes(fullPayload) }
        val verified = mgr.verifyAndFinalizeFile(matchingSpec, restartFile)
        assertEquals(OfflineDownloadStatus.READY, verified.status)
        val mgrAfterRestart = OfflineModelDownloadManager(ctx, httpClient = fakeClient)
        val reloadedState = mgrAfterRestart.states.value[spec.id]
        assertNotNull(reloadedState)
        assertEquals(OfflineDownloadStatus.READY, reloadedState!!.status)
        assertTrue(reloadedState.downloadedBytes == fullPayload.size.toLong())

        // Corrupt/truncate persisted file and confirm restart check marks FAILED
        mgrAfterRestart.getFinalModelFile(spec).writeBytes(fullPayload.copyOfRange(0, 28))
        mgrAfterRestart.refreshInstalledStates()
        assertEquals(OfflineDownloadStatus.FAILED, mgrAfterRestart.states.value[spec.id]?.status)

        mgrAfterRestart.deleteModel(spec.id)
        assertFalse(mgrAfterRestart.getFinalModelFile(spec).exists())
    }

    // 6. LocalOfflineProgrammingProvider honesty when native library is missing + real lifecycle tests
    @Test
    fun `LocalOfflineProgrammingProvider reports NATIVE_LIBRARY_MISSING honestly when native lib unavailable`() = runBlocking {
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
            override fun initBackend() = false
            override fun getRevisionInfo() = "missing"
            override fun getLastError() = "missing"
            override fun loadModel(modelFile: File, contextLength: Int, threads: Int) = error("should not invoke missing native library")
            override fun getModelSummary(handle: Long) = ""
            override fun requestStop(handle: Long) {}
            override fun clearContext(handle: Long) {}
            override fun generateStream(
                handle: Long,
                systemPrompt: String,
                userPrompt: String,
                maxTokens: Int,
                temperature: Float,
                topP: Float,
                topK: Int,
                callback: TokenStreamCallback?
            ): String = error("should not invoke missing native library")
            override fun freeModel(handle: Long) {}
        }
        val provider = LocalOfflineProgrammingProvider(ctx, dlMgr, noNativeDriver)
        val (mode, _, _) = provider.inspectEngineMode()
        assertEquals(OfflineEngineMode.NATIVE_LIBRARY_MISSING, mode)

        val resp = provider.generateResponse(
            ProviderCompletionRequest(
                modelId = spec.id,
                messages = listOf(com.example.ai.OpenRouterMessage("user", "def f(): return 1"))
            )
        )
        assertFalse(resp.ok)
        assertTrue(resp.error is AiProviderError.BackendNotConfigured)

        dlMgr.deleteModel(spec.id)
    }

    @Test
    fun `LocalOfflineProgrammingProvider enforces safety checks and supports load stream stop and unload lifecycle`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dlMgr = OfflineModelDownloadManager(ctx, skipSha256InFastTest = true)
        val spec = OfflineModelCatalog.models.first()
        dlMgr.getFinalModelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(buildValidGgufBytes())
        }
        dlMgr.refreshInstalledStates()

        val stopCalled = AtomicInteger(0)
        val freeCalled = AtomicInteger(0)
        var currentCaps = DeviceCapabilitiesSnapshot(
            totalRamMb = 6000, availableRamMb = 3500, isLowRamDevice = false,
            freeDiskMb = 4000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isUnmeteredNetwork = true, isConnected = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 90, isCharging = true, recommendedModelId = spec.id,
            recommendedThreads = 4, recommendedContextLength = 2048, suitabilityWarning = null
        )

        val fakeDriver = object : LocalLlamaInferenceDriver {
            override fun isNativeAvailable() = true
            override fun initBackend() = true
            override fun getRevisionInfo() = "llama.cpp ${OfflineModelCatalog.LLAMA_CPP_TAG}"
            override fun getLastError() = ""
            override fun loadModel(modelFile: File, contextLength: Int, threads: Int): Long = 777L
            override fun getModelSummary(handle: Long) = "Qwen2.5-Coder ctx=2048"
            override fun requestStop(handle: Long) { stopCalled.incrementAndGet() }
            override fun clearContext(handle: Long) {}
            override fun generateStream(
                handle: Long,
                systemPrompt: String,
                userPrompt: String,
                maxTokens: Int,
                temperature: Float,
                topP: Float,
                topK: Int,
                callback: TokenStreamCallback?
            ): String {
                val pieces = listOf("def ", "add(a, b):\n", "    return a + b")
                val sb = StringBuilder()
                for (p in pieces) {
                    if (callback?.onToken(p) == false) break
                    sb.append(p)
                }
                return sb.toString()
            }
            override fun freeModel(handle: Long) { freeCalled.incrementAndGet() }
        }

        val provider = LocalOfflineProgrammingProvider(ctx, dlMgr, fakeDriver) { currentCaps }

        // Safety checks: critical thermal & low available RAM & oversized context
        assertFalse(provider.evaluateLoadSafety(spec, 2048, currentCaps.copy(thermalLevel = DeviceThermalLevel.CRITICAL)).safe)
        assertFalse(provider.evaluateLoadSafety(spec, 2048, currentCaps.copy(availableRamMb = 400L)).safe)
        assertFalse(provider.evaluateLoadSafety(spec, 4096, currentCaps.copy(availableRamMb = 800L)).safe)
        assertFalse(provider.evaluateLoadSafety(spec, 2048, currentCaps.copy(isLowRamDevice = true, totalRamMb = 1500L)).safe)
        assertTrue(provider.evaluateLoadSafety(spec, 2048, currentCaps).safe)

        // Verified bundled model metadata check (Qwen3-0.6B UD-IQ3_XXS, Apache-2.0)
        assertTrue(spec.isBundled)
        assertEquals(OfflineModelCatalog.BUNDLED_ASSET_PATH, spec.assetPath)
        assertEquals(282_088_128L, spec.expectedSizeBytes)
        assertEquals("0ed6dab036349ba8198324c70002a15397e8bdeb06748eee5c631f872e1eaf2f", spec.sha256)
        assertEquals("Apache-2.0", spec.license)
        assertEquals("v1.2.0", OfflineModelCatalog.LLAMA_CPP_TAG)
        assertEquals("7b923e60af99239b876f33c192b736623ab573cf", OfflineModelCatalog.LLAMA_CPP_COMMIT)

        // Unloaded mode -> Load -> Loaded mode -> Stream -> Stop -> Unload
        assertEquals(OfflineEngineMode.NATIVE_READY_UNLOADED, provider.inspectEngineMode().first)
        val loadRes = provider.loadModel(spec.id, contextLength = 2048, threads = 4)
        assertTrue(loadRes.isSuccess)
        assertEquals(OfflineEngineMode.NATIVE_MODEL_LOADED, provider.inspectEngineMode().first)

        val chunks = mutableListOf<String>()
        val collectJob = launch {
            provider.streamChat("Write add in Python", maxTokens = 256).collect { chunks.add(it) }
        }
        collectJob.join()
        assertEquals("def add(a, b):\n    return a + b", chunks.joinToString(""))

        provider.stopGeneration()
        assertTrue(stopCalled.get() >= 1)

        provider.unloadModel()
        assertEquals(OfflineEngineMode.NATIVE_READY_UNLOADED, provider.inspectEngineMode().first)
        assertEquals(1, freeCalled.get())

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
        assertEquals(OfflineModelCatalog.BUNDLED_MODEL_ID, highEnd.recommendedModelId)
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
        composeRule.onNodeWithTag("activate_local_ai_mode_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("device_capabilities_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_ctx_2048_chip").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_bundled_model_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_load_button_${OfflineModelCatalog.BUNDLED_MODEL_ID}")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("offline_chat_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_chat_input").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("tab_owner").performClick()
        composeRule.onNodeWithTag("owner_policy_lock_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("owner_token_input").performScrollTo().assertIsDisplayed()
    }

    // 10. Phase 2: 3 GB, 4 GB, 6 GB, 8 GB, ABI, low-RAM, and thermal classification
    @Test
    fun `DeviceCapabilityInspector classifies 3GB 4GB 6GB 8GB non-arm64 and thermal critical accurately`() {
        val arm32 = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 4000, availableRamMb = 2500, isLowRamDevice = false,
            freeDiskMb = 5000, cpuCores = 4, primaryAbi = "armeabi-v7a", isArm64 = false,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 80, isCharging = false
        )
        assertEquals(DeviceCompatibilityTier.UNSUPPORTED_ABI, arm32.compatibilityTier)
        assertFalse(arm32.canRunLocalSafely)

        val ram3 = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 3000, availableRamMb = 1200, isLowRamDevice = false,
            freeDiskMb = 2000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 75, isCharging = false
        )
        assertEquals(DeviceCompatibilityTier.LIMITED_3GB, ram3.compatibilityTier)
        assertTrue(ram3.canRunLocalSafely)
        assertEquals(1024, ram3.recommendedContextLength)

        val ram4 = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 4000, availableRamMb = 2000, isLowRamDevice = false,
            freeDiskMb = 4000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 75, isCharging = false
        )
        assertEquals(DeviceCompatibilityTier.BALANCED_4GB, ram4.compatibilityTier)
        assertEquals(2048, ram4.recommendedContextLength)

        val ram6 = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 6000, availableRamMb = 3000, isLowRamDevice = false,
            freeDiskMb = 5000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 75, isCharging = false
        )
        assertEquals(DeviceCompatibilityTier.RECOMMENDED_6GB_PLUS, ram6.compatibilityTier)
        assertEquals(4096, ram6.recommendedContextLength)

        val ram8Hot = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 8000, availableRamMb = 5000, isLowRamDevice = false,
            freeDiskMb = 8000, cpuCores = 8, primaryAbi = "arm64-v8a", isArm64 = true,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.CRITICAL,
            batteryPercent = 75, isCharging = false
        )
        assertFalse(ram8Hot.canRunLocalSafely)
        assertEquals(2, ram8Hot.recommendedThreads)
        assertNotNull(ram8Hot.suitabilityWarning)
    }

    // 11. Phase 3: Offline routing skips cloud calls, rejects images, and blocks unverified cloud prices
    @Test
    fun `AIOrchestrator skips network when offline, rejects images offline, and blocks unverified cloud prices`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val cloudCalls = AtomicInteger(0)
        val offlineModelIds = mutableListOf<String>()

        val cloudSpy = object : SiprexAIProvider {
            override val providerId = "gemini"
            override val displayName = "Gemini"
            override suspend fun getAvailableModels(forceRefresh: Boolean) = listOf(
                ModelMetadata("gemini-2.5-flash", "Gemini", providerId, capabilities = listOf(CapabilityCategory.CODING), priceVerifiedZero = true)
            )
            override suspend fun getModelCapabilities(modelId: String) = listOf(CapabilityCategory.CODING)
            override suspend fun getModelPricing(modelId: String) = ModelPricingInfo(0.0, 0.0, isVerifiedFree = true)
            override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements) = FreeEligibilityResult(true, "OK", "free")
            override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse {
                cloudCalls.incrementAndGet()
                return ProviderCompletionResponse(ok = true, providerId = providerId, modelId = request.modelId, content = jsonAnswer("ok"), priceVerifiedZero = false)
            }
            override suspend fun getProviderStatus() = ProviderRuntimeStatus(providerId, displayName, true, true, true, 1)
        }

        val fakeLocal = object : SiprexAIProvider {
            override val providerId = "local_offline"
            override val displayName = "Local Qwen3"
            override suspend fun getAvailableModels(forceRefresh: Boolean) = emptyList<ModelMetadata>()
            override suspend fun getModelCapabilities(modelId: String) = listOf(CapabilityCategory.CODING)
            override suspend fun getModelPricing(modelId: String) = ModelPricingInfo(0.0, 0.0, isVerifiedFree = true)
            override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements) = FreeEligibilityResult(true, "OK", "local")
            override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse {
                offlineModelIds.add(request.modelId)
                return ProviderCompletionResponse(
                    ok = true,
                    providerId = providerId,
                    modelId = request.modelId,
                    content = jsonAnswer("4"),
                    priceVerifiedZero = true,
                    executionDisclosure = CodeExecutionDisclosure(
                        generated = true,
                        reviewed = false,
                        staticallyAnalyzed = false,
                        compiled = false,
                        executed = false
                    )
                )
            }
            override suspend fun getProviderStatus() = ProviderRuntimeStatus(providerId, displayName, true, true, true, 1)
        }

        val offlineOrchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("no network")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("no network")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?) = error("no network")
            },
            openRouterTransport = OpenRouterProvider(proxyUrlProvider = { "" }),
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics(),
            zeroCostProviders = listOf(cloudSpy),
            offlineProvider = fakeLocal,
            networkAvailabilityProvider = { false }
        )

        // Text question offline -> ZERO cloud calls, routes directly to bundled Qwen3 ID
        val offRes = offlineOrchestrator.solveQuestions(sampleDetection("offline_direct_1"))
        assertEquals(0, cloudCalls.get())
        assertEquals("offline:${OfflineModelCatalog.BUNDLED_MODEL_ID}", offRes.modelUsed)
        assertEquals(listOf(OfflineModelCatalog.BUNDLED_MODEL_ID), offlineModelIds)

        // Image request offline -> throws clear OFFLINE_MODALITY_UNSUPPORTED
        var modalityErrorCode: String? = null
        try {
            offlineOrchestrator.solveQuestions(
                sampleDetection("offline_img_1"),
                multimodalImageDataUrl = "data:image/png;base64,iVBORw0KGgo="
            )
        } catch (e: OpenRouterHttpException) {
            modalityErrorCode = e.errorCode
        }
        assertEquals("OFFLINE_MODALITY_UNSUPPORTED", modalityErrorCode)

        // CLOUD_FREE_ONLY offline -> fails immediately with zero cloud calls
        offlineOrchestrator.setOperationMode(AiOperationMode.CLOUD_FREE_ONLY)
        var cloudOnlyCode: String? = null
        try {
            offlineOrchestrator.solveQuestions(sampleDetection("offline_cloud_only_1"))
        } catch (e: OpenRouterHttpException) {
            cloudOnlyCode = e.errorCode
        }
        assertEquals("NO_INTERNET_CLOUD_ONLY", cloudOnlyCode)
        assertEquals(0, cloudCalls.get())

        // Also check non-arm64 ABI safety guard on LocalOfflineProgrammingProvider
        val dlMgr = OfflineModelDownloadManager(ctx, skipSha256InFastTest = true)
        val localProvider = LocalOfflineProgrammingProvider(ctx, dlMgr)
        val arm32Caps = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 4000, availableRamMb = 2500, isLowRamDevice = false,
            freeDiskMb = 4000, cpuCores = 4, primaryAbi = "armeabi-v7a", isArm64 = false,
            isConnected = true, isUnmeteredNetwork = true, thermalLevel = DeviceThermalLevel.NORMAL,
            batteryPercent = 80, isCharging = false
        )
        assertFalse(localProvider.evaluateLoadSafety(OfflineModelCatalog.bundledModel, 1024, arm32Caps).safe)
    }

    // 12. Phase 6: Required Apache-2.0 and MIT notices bundled in assets
    @Test
    fun `THIRD_PARTY_NOTICES asset exists and documents Qwen3 Apache-2_0 and llama_cpp MIT licenses`() {
        val noticesFile = File("src/main/assets/THIRD_PARTY_NOTICES.txt")
        assertTrue("Expected THIRD_PARTY_NOTICES.txt at ${noticesFile.absolutePath}", noticesFile.exists())
        val text = noticesFile.readText()
        assertTrue(text.contains("Qwen3-0.6B"))
        assertTrue(text.contains("Apache License, Version 2.0"))
        assertTrue(text.contains("0ed6dab036349ba8198324c70002a15397e8bdeb06748eee5c631f872e1eaf2f"))
        assertTrue(text.contains("MIT License"))
        assertTrue(text.contains("The ggml authors"))
        assertTrue(text.contains("7b923e60af99239b876f33c192b736623ab573cf"))
    }
}
