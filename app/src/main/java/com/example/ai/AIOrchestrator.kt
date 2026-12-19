package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.TimeUnit

private const val ORCH_TAG = "AIOrchestrator"

interface PrimaryVisionAndSolveClient {
    suspend fun quickDetect(screenshot: Bitmap): QuickDetectionResult
    suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String): QuestionDetectionResult
    suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult
}

/**
 * منسّق الذكاء الاصطناعي المركزي (AIOrchestrator):
 * 1. يعمل مع Gemini الأساسي أولاً عند استقراره دون استدعاء النماذج الاحتياطية.
 * 2. عند نفاد حصة Gemini أو تجاوز المعدل أو المهلة أو أخطاء الخادم المؤهلة:
 *    يتحول فوراً إلى التشغيل المتوازي لـ (google/gemini-4-hydrogen + openai/gpt-6.3-astra)
 *    ثم يقارن ويختار إجابة نهائية واحدة مؤكدة عبر AnswerDecisionEngine.
 * 3. Smart Recovery: يضبط فترة Cooldown دون إيقاف العمل؛ ويختبر عودة Gemini الأساسي تلقائياً
 *    بعد انتهاء المهلة، ويعود إليه فور نجاحه دون قطع أي طلب جارٍ.
 */
class AIOrchestrator(
    private val primaryClient: PrimaryVisionAndSolveClient,
    private val openRouterTransport: OpenRouterTransport,
    private val parseQuickFn: (String) -> QuickDetectionResult,
    private val parseDetectFn: (String) -> QuestionDetectionResult,
    private val parseSolveFn: (String, String) -> ScreenScanResult,
    private val metrics: PipelineMetrics,
    internal val usageTracker: AIUsageTracker = AIUsageTracker(),
    private val validator: AnswerValidator = AnswerValidator(),
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
    private val baseCooldownMs: Long = TimeUnit.SECONDS.toMillis(60),
    private val maxCooldownMs: Long = TimeUnit.MINUTES.toMillis(5),
    private val directFallbackTransport: DirectFallbackTransport = DirectOpenAICompatibleClient(),
    private val directProvidersProvider: () -> List<DirectProviderDescriptor> = {
        SecretProvidersRegistry.discoverConfiguredDirectProviders()
    },
    private val zeroCostProviders: List<SiprexAIProvider>? = null,
    private val offlineProvider: SiprexAIProvider? = null,
    private val backendClient: SiprexBackendClient? = null,
    initialOperationMode: AiOperationMode = AiOperationMode.AUTO_CLOUD_THEN_OFFLINE,
    private val routingMode: RoutingMode = if (zeroCostProviders != null || offlineProvider != null || backendClient != null) {
        RoutingMode.ZERO_COST_SMART_SINGLE
    } else {
        RoutingMode.LEGACY_PARALLEL
    },
    private val networkAvailabilityProvider: () -> Boolean = { true }
) {
    private val healthLock = Any()
    private var currentHealthState: PrimaryHealthState = PrimaryHealthState.HEALTHY
    private var cooldownUntilMs: Long = 0L
    private var consecutivePrimaryFailures: Int = 0
    private var parallelFailoversCount: Int = 0
    private var primaryRecoveriesCount: Int = 0

    private val _status = MutableStateFlow(
        OrchestratorStatus(
            openRouterConfigured = isOpenRouterAvailable(),
            openRouterHealthState = if (isOpenRouterAvailable()) {
                OpenRouterHealthState.STANDBY
            } else {
                OpenRouterHealthState.UNCONFIGURED
            },
            routingMode = routingMode,
            operationMode = initialOperationMode,
            freeOnlyVerified = true,
            paidFallbackAllowed = false,
            billingEnabled = false,
            cloudAvailable = backendClient?.isConfigured() == true || isOpenRouterAvailable(),
            offlineAvailable = offlineProvider != null
        )
    )
    val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

    fun setOperationMode(mode: AiOperationMode) {
        _status.update { it.copy(operationMode = mode) }
    }

    suspend fun refreshZeroCostStatus(forceCatalogRefresh: Boolean = false) {
        val offlineRuntime = runCatching { offlineProvider?.getProviderStatus() }.getOrNull()
        val backendStatus = runCatching { backendClient?.fetchStatus() }.getOrNull()
        val client = backendClient
        val catalog = if (client != null && client.isConfigured()) {
            runCatching { client.fetchVerifiedFreeModels(forceCatalogRefresh) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val combinedProviders = buildList {
            if (backendStatus != null && backendStatus.providers.isNotEmpty()) {
                addAll(backendStatus.providers)
            } else if (!zeroCostProviders.isNullOrEmpty()) {
                zeroCostProviders.forEach { p ->
                    runCatching { p.getProviderStatus() }.getOrNull()?.let { add(it) }
                }
            }
            offlineRuntime?.let { add(it) }
        }
        _status.update {
            it.copy(
                routingMode = routingMode,
                freeOnlyVerified = true,
                paidFallbackAllowed = false,
                billingEnabled = false,
                quotaSnapshot = backendStatus?.quota ?: it.quotaSnapshot,
                cloudAvailable = backendStatus?.ok == true || combinedProviders.any { p -> p.providerId != "local_offline" && p.configured && p.enabled },
                offlineAvailable = offlineRuntime?.healthy == true || offlineRuntime?.configured == true,
                offlineStatusSummary = offlineRuntime?.statusMessage ?: it.offlineStatusSummary,
                providerStatuses = if (combinedProviders.isNotEmpty()) combinedProviders else it.providerStatuses,
                verifiedFreeCatalog = if (catalog.isNotEmpty()) catalog else it.verifiedFreeCatalog,
                lastConnectionError = backendStatus?.errorMessage
            )
        }
    }

    private val independentVerifier = IndependentVerifier { questions, candA, candB ->
        runIndependentVerification(questions, candA, candB)
    }
    private val decisionEngine = AnswerDecisionEngine(
        validator = validator,
        independentVerifier = independentVerifier
    )
    private val parallelFallbackManager = ParallelFallbackManager(
        transport = openRouterTransport,
        usageTracker = usageTracker,
        parseResultFn = parseSolveFn,
        nowMsFn = nowMsFn
    )

    private fun beginRequestRoute(): PrimaryHealthState = synchronized(healthLock) {
        val now = nowMsFn()
        when (currentHealthState) {
            PrimaryHealthState.HEALTHY -> PrimaryHealthState.HEALTHY
            PrimaryHealthState.COOLDOWN -> {
                if (now >= cooldownUntilMs) {
                    currentHealthState = PrimaryHealthState.PROBING
                    _status.update { it.copy(primaryHealthState = PrimaryHealthState.PROBING) }
                    PrimaryHealthState.PROBING
                } else {
                    PrimaryHealthState.COOLDOWN
                }
            }
            PrimaryHealthState.PROBING -> PrimaryHealthState.PROBING
        }
    }

    private fun markPrimarySucceeded(wasProbing: Boolean) {
        synchronized(healthLock) {
            currentHealthState = PrimaryHealthState.HEALTHY
            cooldownUntilMs = 0L
            consecutivePrimaryFailures = 0
            if (wasProbing) {
                primaryRecoveriesCount++
                Log.i(ORCH_TAG, "Smart Recovery: Primary Gemini recovered cleanly")
            }
            _status.update {
                val configured = isOpenRouterAvailable()
                it.copy(
                    primaryHealthState = PrimaryHealthState.HEALTHY,
                    cooldownUntilMs = 0L,
                    lastPrimaryError = null,
                    lastActiveProvider = ProviderKind.GEMINI_PRIMARY,
                    primaryRecoveriesCount = primaryRecoveriesCount,
                    sessionCostUsd = usageTracker.currentSessionCostUsd(),
                    openRouterConfigured = configured,
                    lastConnectionError = null,
                    lastVerificationError = null
                )
            }
        }
    }

    private fun markPrimaryFailed(error: AiProviderError) {
        synchronized(healthLock) {
            consecutivePrimaryFailures++
            val backoffMultiplier = 1L shl (consecutivePrimaryFailures - 1).coerceAtMost(3)
            val computedCooldown = when (error) {
                is AiProviderError.RateLimited -> error.retryAfterMs ?: (30_000L * backoffMultiplier)
                is AiProviderError.QuotaExceeded -> baseCooldownMs * backoffMultiplier
                else -> 20_000L * backoffMultiplier
            }.coerceIn(10_000L, maxCooldownMs)

            cooldownUntilMs = nowMsFn() + computedCooldown
            currentHealthState = PrimaryHealthState.COOLDOWN
            parallelFailoversCount++
            _status.update {
                it.copy(
                    primaryHealthState = PrimaryHealthState.COOLDOWN,
                    cooldownUntilMs = cooldownUntilMs,
                    lastPrimaryError = error,
                    parallelFailoversCount = parallelFailoversCount,
                    sessionCostUsd = usageTracker.currentSessionCostUsd()
                )
            }
        }
    }

    suspend fun detectQuestion(screenshot: Bitmap): QuickDetectionResult {
        if (routingMode == RoutingMode.ZERO_COST_SMART_SINGLE && _status.value.operationMode == AiOperationMode.OFFLINE_ONLY) {
            return QuickDetectionResult(hasProgrammingQuestion = false, isKeyboardOpen = false, questionId = "offline_mode")
        }
        if (routingMode == RoutingMode.ZERO_COST_SMART_SINGLE && backendClient != null && backendClient.isConfigured()) {
            return detectQuestionViaZeroCostBackend(screenshot)
        }
        val route = beginRequestRoute()
        if (route != PrimaryHealthState.COOLDOWN) {
            val startedNs = System.nanoTime()
            try {
                val res = primaryClient.quickDetect(screenshot)
                usageTracker.recordCall(
                    ProviderKind.GEMINI_PRIMARY,
                    success = true,
                    latencyMs = (System.nanoTime() - startedNs) / 1_000_000L
                )
                markPrimarySucceeded(route == PrimaryHealthState.PROBING)
                return res
            } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    val err = AIErrorClassifier.classify(e)
                    usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                    markPrimaryFailed(err)
                    return detectQuestionViaOpenRouter(screenshot, err)
                }
                throw e
            } catch (e: Exception) {
                val err = AIErrorClassifier.classify(e)
                usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                if (!AIErrorClassifier.isEligibleForParallelFailover(err)) {
                    throw e
                }
                markPrimaryFailed(err)
                return detectQuestionViaOpenRouter(screenshot, err)
            }
        }

        // Primary في فترة التبريد -> فحص سريع عبر OpenRouter بدون تعطيل
        return detectQuestionViaOpenRouter(
            screenshot,
            _status.value.lastPrimaryError ?: AiProviderError.QuotaExceeded("cooldown")
        )
    }

    suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String): QuestionDetectionResult {
        if (routingMode == RoutingMode.ZERO_COST_SMART_SINGLE && _status.value.operationMode == AiOperationMode.OFFLINE_ONLY) {
            return QuestionDetectionResult(
                hasProgrammingQuestion = false,
                readSucceeded = false,
                isKeyboardOpen = false,
                questionId = knownQuestionId,
                questions = emptyList(),
                errorMessage = "الوضع المحلي مفعّل — يرجى إدخال أو نسخ نص السؤال للتحليل المحلي"
            )
        }
        if (routingMode == RoutingMode.ZERO_COST_SMART_SINGLE && backendClient != null && backendClient.isConfigured()) {
            return readQuestionsViaZeroCostBackend(screenshot, knownQuestionId)
        }
        val route = beginRequestRoute()
        if (route != PrimaryHealthState.COOLDOWN) {
            val startedNs = System.nanoTime()
            try {
                val res = primaryClient.readQuestions(screenshot, knownQuestionId)
                usageTracker.recordCall(
                    ProviderKind.GEMINI_PRIMARY,
                    success = res.readSucceeded,
                    latencyMs = (System.nanoTime() - startedNs) / 1_000_000L
                )
                markPrimarySucceeded(route == PrimaryHealthState.PROBING)
                return res
            } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    val err = AIErrorClassifier.classify(e)
                    usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                    markPrimaryFailed(err)
                    return readQuestionsViaOpenRouter(screenshot, knownQuestionId, err)
                }
                throw e
            } catch (e: Exception) {
                val err = AIErrorClassifier.classify(e)
                usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                if (!AIErrorClassifier.isEligibleForParallelFailover(err)) {
                    throw e
                }
                markPrimaryFailed(err)
                return readQuestionsViaOpenRouter(screenshot, knownQuestionId, err)
            }
        }
        return readQuestionsViaOpenRouter(
            screenshot,
            knownQuestionId,
            _status.value.lastPrimaryError ?: AiProviderError.QuotaExceeded("cooldown")
        )
    }

    suspend fun solveQuestions(
        detection: QuestionDetectionResult,
        activeQuestionHint: String? = null,
        multimodalImageDataUrl: String? = null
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

        if (routingMode == RoutingMode.ZERO_COST_SMART_SINGLE) {
            return solveZeroCostSmartSingle(detection, activeQuestionHint, multimodalImageDataUrl)
        }

        val route = beginRequestRoute()
        if (route != PrimaryHealthState.COOLDOWN) {
            val startedNs = System.nanoTime()
            try {
                val primaryResult = primaryClient.solveQuestions(detection, activeQuestionHint)
                val latency = (System.nanoTime() - startedNs) / 1_000_000L
                val (primaryReport, codeReport) = validator.verifyProgrammingCandidate(detection.questions, primaryResult)
                if (primaryResult.answers.isNotEmpty() && primaryReport.isValid) {
                    usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = true, latencyMs = latency)
                    markPrimarySucceeded(route == PrimaryHealthState.PROBING)
                    val updatedFormatted = primaryResult.formattedSolution?.copy(
                        verificationReport = codeReport ?: primaryResult.formattedSolution.verificationReport
                    )
                    return primaryResult.copy(
                        formattedSolution = updatedFormatted,
                        verificationReport = codeReport ?: primaryResult.verificationReport,
                        verified = true
                    )
                }
                // إذا أعاد Gemini إجابة ناقصة أو لم تجتز فحص الكود (دون خطأ شبكة)، نشغل التحقق المتوازي لضمان إجابة دقيقة
                Log.w(ORCH_TAG, "Primary result failed local validation (${primaryReport.issues}); escalating to parallel verification")
                return solveWithParallelOpenRouter(
                    detection = detection,
                    activeQuestionHint = activeQuestionHint,
                    primaryError = AiProviderError.UnknownError("primary_validation_incomplete"),
                    multimodalImageDataUrl = multimodalImageDataUrl
                )
            } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    val err = AIErrorClassifier.classify(e)
                    usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                    markPrimaryFailed(err)
                    return solveWithParallelOpenRouter(detection, activeQuestionHint, err, multimodalImageDataUrl)
                }
                throw e
            } catch (e: Exception) {
                val err = AIErrorClassifier.classify(e)
                usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                if (!AIErrorClassifier.isEligibleForParallelFailover(err)) {
                    throw e
                }
                Log.w(ORCH_TAG, "Primary Gemini failed (${err::class.simpleName}) -> switching to OpenRouter parallel models")
                markPrimaryFailed(err)
                return solveWithParallelOpenRouter(detection, activeQuestionHint, err, multimodalImageDataUrl)
            }
        }

        // Primary في فترة التبريد -> حل مباشر عبر الموديلين الاحتياطيين بالتوازي
        val cooldownErr = _status.value.lastPrimaryError ?: AiProviderError.QuotaExceeded("cooldown")
        return solveWithParallelOpenRouter(detection, activeQuestionHint, cooldownErr, multimodalImageDataUrl)
    }

    private suspend fun solveWithParallelOpenRouter(
        detection: QuestionDetectionResult,
        activeQuestionHint: String?,
        primaryError: AiProviderError,
        multimodalImageDataUrl: String? = null
    ): ScreenScanResult {
        val startedNs = System.nanoTime()
        val prompt = buildSolvePromptText(detection, activeQuestionHint)
        val directProviders = directProvidersProvider()
        val canUseOpenRouter = isOpenRouterAvailable()

        if (!canUseOpenRouter && directProviders.isNotEmpty()) {
            return solveWithDirectSecretProviders(
                detection = detection,
                promptText = prompt,
                providers = directProviders,
                primaryError = primaryError,
                startedNs = startedNs
            )
        }

        val execution = try {
            parallelFallbackManager.executeParallelSolve(
                detection = detection,
                promptText = prompt,
                primaryError = primaryError,
                multimodalImageDataUrl = multimodalImageDataUrl
            )
        } catch (e: ParallelFallbackFailedException) {
            recordParallelFailureStatus(e)
            if (directProviders.isNotEmpty()) {
                Log.w(ORCH_TAG, "OpenRouter fallback failed (${e.message}); trying Secrets-configured direct provider(s)")
                return solveWithDirectSecretProviders(
                    detection = detection,
                    promptText = prompt,
                    providers = directProviders,
                    primaryError = primaryError,
                    startedNs = startedNs
                )
            }
            throw e
        }

        val outcome = decisionEngine.decide(detection.questions, execution)
        val totalMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        val report = execution.executionReport
        val hLog = report?.hydrogenLog
        val aLog = report?.astraLog
        val hStatus = when {
            execution.hydrogenCandidate != null -> ModelHealthStatus.WORKING
            hLog != null -> ModelHealthStatus.FAILED
            else -> ModelHealthStatus.UNKNOWN
        }
        val aStatus = when {
            execution.astraCandidate != null -> ModelHealthStatus.WORKING
            aLog != null -> ModelHealthStatus.FAILED
            else -> ModelHealthStatus.UNKNOWN
        }

        return when (outcome) {
            is DecisionOutcome.VerifiedSingleAnswer -> {
                val usedKind = if (execution.hydrogenCandidate != null) {
                    ProviderKind.OPENROUTER_HYDROGEN
                } else {
                    ProviderKind.OPENROUTER_GPT_ASTRA
                }
                val openRouterState = if (execution.hydrogenCandidate != null && execution.astraCandidate != null) {
                    OpenRouterHealthState.PARALLEL_ACTIVE
                } else {
                    OpenRouterHealthState.PARTIAL_SUCCESS
                }
                _status.update {
                    it.copy(
                        lastActiveProvider = usedKind,
                        sessionCostUsd = usageTracker.currentSessionCostUsd(),
                        openRouterConfigured = canUseOpenRouter,
                        openRouterHealthState = openRouterState,
                        hydrogenHealth = hStatus,
                        hydrogenLastHttpStatus = hLog?.httpStatus,
                        hydrogenLastErrorCode = hLog?.errorCode,
                        astraHealth = aStatus,
                        astraLastHttpStatus = aLog?.httpStatus,
                        astraLastErrorCode = aLog?.errorCode,
                        lastParallelReport = report,
                        lastVerificationError = null,
                        lastConnectionError = null
                    )
                }
                metrics.recordSample(
                    PipelineTimingSample(
                        totalDurationMs = totalMs,
                        modelUsed = report?.formatCompactTimingsLine() ?: "parallel_openrouter_verified",
                        usedFallback = true
                    )
                )
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = detection.isKeyboardOpen,
                    isCurrentQuestionAnswered = outcome.isCurrentQuestionAnswered,
                    userAnswerCheck = outcome.userAnswerCheck,
                    detectedUserInput = outcome.detectedUserInput,
                    answers = outcome.answers,
                    questionFingerprint = detection.questionId,
                    analysisDurationMs = totalMs,
                    category = detection.primaryCategory,
                    explanation = outcome.explanation,
                    hasUncertainInfo = false,
                    modelUsed = if (execution.hydrogenCandidate != null && execution.astraCandidate != null) {
                        "parallel(gemini-4-hydrogen+gpt-6.3-astra)"
                    } else if (execution.hydrogenCandidate != null) {
                        OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN
                    } else {
                        OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA
                    },
                    escalated = true,
                    verified = true,
                    usedFallback = true,
                    formattedSolution = outcome.formattedSolution,
                    verificationReport = outcome.verificationReport
                )
            }
            is DecisionOutcome.VerificationFailed -> {
                metrics.recordVerificationFailure()
                _status.update {
                    it.copy(
                        sessionCostUsd = usageTracker.currentSessionCostUsd(),
                        openRouterConfigured = canUseOpenRouter,
                        openRouterHealthState = OpenRouterHealthState.VERIFICATION_FAILED,
                        hydrogenHealth = hStatus,
                        hydrogenLastHttpStatus = hLog?.httpStatus,
                        hydrogenLastErrorCode = hLog?.errorCode,
                        astraHealth = aStatus,
                        astraLastHttpStatus = aLog?.httpStatus,
                        astraLastErrorCode = aLog?.errorCode,
                        lastParallelReport = report,
                        lastVerificationError = outcome.reason,
                        lastConnectionError = null
                    )
                }
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = detection.isKeyboardOpen,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.UNKNOWN,
                    detectedUserInput = "",
                    answers = emptyList(),
                    questionFingerprint = detection.questionId,
                    analysisDurationMs = totalMs,
                    category = detection.primaryCategory,
                    explanation = outcome.reason,
                    hasUncertainInfo = true,
                    modelUsed = "parallel_unverified",
                    escalated = true,
                    verified = false,
                    usedFallback = true
                )
            }
        }
    }

    private fun recordParallelFailureStatus(e: ParallelFallbackFailedException) {
        val hLog = e.executionReport?.hydrogenLog
        val aLog = e.executionReport?.astraLog
        val configured = isOpenRouterAvailable()
        val combinedErrors = listOf(e.hydrogenError, e.astraError)
        val openRouterState = when {
            !configured || combinedErrors.any { it is AiProviderError.BackendNotConfigured } ->
                OpenRouterHealthState.UNCONFIGURED
            combinedErrors.any { it is AiProviderError.InsufficientCredits } ->
                OpenRouterHealthState.INSUFFICIENT_CREDITS
            combinedErrors.any { it is AiProviderError.Unauthorized } ->
                OpenRouterHealthState.UNAUTHORIZED
            combinedErrors.any { it is AiProviderError.Forbidden } ->
                OpenRouterHealthState.FORBIDDEN
            combinedErrors.any { it is AiProviderError.RateLimited } ->
                OpenRouterHealthState.RATE_LIMITED
            combinedErrors.any { it is AiProviderError.NetworkError || it is AiProviderError.Timeout } ->
                OpenRouterHealthState.CONNECTION_ERROR
            else -> OpenRouterHealthState.FAILED
        }
        val connErr = combinedErrors.firstOrNull {
            it is AiProviderError.NetworkError || it is AiProviderError.Timeout
        }?.let { AIErrorClassifier.diagnosticMessageArabic(it) }

        _status.update {
            it.copy(
                sessionCostUsd = usageTracker.currentSessionCostUsd(),
                openRouterConfigured = configured,
                openRouterHealthState = openRouterState,
                hydrogenHealth = if (configured) ModelHealthStatus.FAILED else ModelHealthStatus.NOT_CONFIGURED,
                hydrogenLastHttpStatus = hLog?.httpStatus,
                hydrogenLastErrorCode = hLog?.errorCode,
                astraHealth = if (configured) ModelHealthStatus.FAILED else ModelHealthStatus.NOT_CONFIGURED,
                astraLastHttpStatus = aLog?.httpStatus,
                astraLastErrorCode = aLog?.errorCode,
                lastParallelReport = e.executionReport,
                lastVerificationError = null,
                lastConnectionError = connErr
            )
        }
    }

    private suspend fun solveWithDirectSecretProviders(
        detection: QuestionDetectionResult,
        promptText: String,
        providers: List<DirectProviderDescriptor>,
        primaryError: AiProviderError,
        startedNs: Long
    ): ScreenScanResult {
        val systemMsg = "أنت محرك حل برمجي وتعليمي فائق الدقة لتطبيق Siprex.\n" +
            "تحقق من كل خطوة برمجية/رياضية في traceCheck قبل اعتماد answers.\n" +
            "أعد JSON فقط بالبنية: traceCheck, explanation, hasUncertainInfo, userAnswerCheck, detectedUserInput, isCurrentQuestionAnswered, answers: [{number, shortAnswer, isManualInput, copyValue}]." +
            WebFundamentalsKnowledge.SYSTEM_RULES

        val active = providers.take(2)
        val candidates = coroutineScope {
            active.map { descriptor ->
                async {
                    runCatching {
                        val req = OpenRouterChatRequest(
                            model = descriptor.textModel,
                            messages = listOf(
                                OpenRouterMessage("system", systemMsg),
                                OpenRouterMessage("user", promptText)
                            ),
                            stream = false,
                            maxTokens = 2048,
                            temperature = 0.1
                        )
                        val res = directFallbackTransport.chatCompletion(
                            descriptor = descriptor,
                            request = req,
                            multimodalImageDataUrl = null,
                            timeoutMs = 18_000L
                        )
                        usageTracker.recordCall(
                            provider = descriptor.providerKind,
                            success = true,
                            latencyMs = res.latencyMs,
                            usage = res.usage
                        )
                        val parsed = parseSolveFn(res.content, detection.questionId)
                        ParallelCandidate(
                            modelId = descriptor.textModel,
                            providerKind = descriptor.providerKind,
                            rawResponse = res.content,
                            parsedResult = parsed,
                            latencyMs = res.latencyMs,
                            usage = res.usage
                        )
                    }.onFailure { err ->
                        if (err is CancellationException && err !is kotlinx.coroutines.TimeoutCancellationException) {
                            throw err
                        }
                        usageTracker.recordCall(provider = descriptor.providerKind, success = false, latencyMs = 0L)
                    }
                }
            }.map { it.await() }
        }

        val firstSuccess = candidates.getOrNull(0)?.getOrNull()
        val secondSuccess = candidates.getOrNull(1)?.getOrNull()
        if (firstSuccess == null && secondSuccess == null) {
            val firstErr = candidates.firstNotNullOfOrNull { it.exceptionOrNull() }
                ?.let { AIErrorClassifier.classifyBlocking(it) }
                ?: AiProviderError.BackendNotConfigured("direct_secret_provider_failed")
            throw ParallelFallbackFailedException(
                hydrogenError = firstErr,
                astraError = firstErr,
                primaryError = primaryError,
                message = "Secrets direct fallback failed: $firstErr"
            )
        }

        val execution = ParallelFallbackExecution(
            hydrogenCandidate = firstSuccess,
            astraCandidate = secondSuccess,
            hydrogenError = candidates.getOrNull(0)?.exceptionOrNull()?.let { AIErrorClassifier.classifyBlocking(it) },
            astraError = candidates.getOrNull(1)?.exceptionOrNull()?.let { AIErrorClassifier.classifyBlocking(it) }
        )
        val outcome = decisionEngine.decide(detection.questions, execution)
        val totalMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        val chosenKind = (firstSuccess ?: secondSuccess)!!.providerKind

        return when (outcome) {
            is DecisionOutcome.VerifiedSingleAnswer -> {
                _status.update {
                    it.copy(
                        lastActiveProvider = chosenKind,
                        sessionCostUsd = usageTracker.currentSessionCostUsd()
                    )
                }
                metrics.recordSample(
                    PipelineTimingSample(
                        totalDurationMs = totalMs,
                        modelUsed = "secrets_fallback_verified",
                        usedFallback = true
                    )
                )
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = detection.isKeyboardOpen,
                    isCurrentQuestionAnswered = outcome.isCurrentQuestionAnswered,
                    userAnswerCheck = outcome.userAnswerCheck,
                    detectedUserInput = outcome.detectedUserInput,
                    answers = outcome.answers,
                    questionFingerprint = detection.questionId,
                    analysisDurationMs = totalMs,
                    category = detection.primaryCategory,
                    explanation = outcome.explanation,
                    hasUncertainInfo = false,
                    modelUsed = "secrets_verified",
                    escalated = true,
                    verified = true,
                    usedFallback = true
                )
            }
            is DecisionOutcome.VerificationFailed -> {
                metrics.recordVerificationFailure()
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = detection.isKeyboardOpen,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.UNKNOWN,
                    detectedUserInput = "",
                    answers = emptyList(),
                    questionFingerprint = detection.questionId,
                    analysisDurationMs = totalMs,
                    category = detection.primaryCategory,
                    explanation = outcome.reason,
                    hasUncertainInfo = true,
                    modelUsed = "secrets_unverified",
                    escalated = true,
                    verified = false,
                    usedFallback = true
                )
            }
        }
    }

    private suspend fun runIndependentVerification(
        questions: List<ExtractedQuestion>,
        candidateA: ScreenScanResult,
        candidateB: ScreenScanResult
    ): ScreenScanResult? {
        if (!usageTracker.isWithinCostBudget()) return null
        val questionsText = questions.sortedBy { it.number }
            .joinToString("\n\n") { q -> "Q${q.number}: ${q.questionText}" }
        val ansA = candidateA.answers.joinToString(" | ") { "Q${it.number}=${it.copyValue ?: it.shortText}" }
        val ansB = candidateB.answers.joinToString(" | ") { "Q${it.number}=${it.copyValue ?: it.shortText}" }

        val prompt = buildString {
            appendLine("تحقق بشكل مستقل ومحايد من السؤال التالي وقارن الحلّين المرشّحين بالخطوات المنطقية والبرمجية والحالات الطرفية.")
            appendLine("لا تختَر بناءً على التخمين؛ أعد JSON للحل الصحيح الموحّد في حقل answers، وإذا كان كلاهما خاطئاً احسب الحل الصحيح أو اضبط hasUncertainInfo=true.")
            appendLine()
            appendLine("الأسئلة:")
            appendLine(questionsText)
            appendLine()
            appendLine("الحل المرشّح 1: $ansA")
            appendLine("الحل المرشّح 2: $ansB")
        }

        return try {
            val res = if (isOpenRouterAvailable()) {
                openRouterTransport.chatCompletion(
                    request = OpenRouterChatRequest(
                        model = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                        messages = listOf(
                            OpenRouterMessage(
                                role = "system",
                                content = "أنت مدقق مستقل. أعد JSON فقط بنفس بنية: traceCheck, explanation, hasUncertainInfo, userAnswerCheck, detectedUserInput, isCurrentQuestionAnswered, answers."
                            ),
                            OpenRouterMessage(role = "user", content = prompt)
                        ),
                        stream = false,
                        maxTokens = 2048,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = null,
                    timeoutMs = 15_000L
                ).also {
                    usageTracker.recordCall(
                        ProviderKind.OPENROUTER_HYDROGEN,
                        success = true,
                        latencyMs = it.latencyMs,
                        usage = it.usage
                    )
                }
            } else {
                val direct = directProvidersProvider().firstOrNull() ?: return null
                directFallbackTransport.chatCompletion(
                    descriptor = direct,
                    request = OpenRouterChatRequest(
                        model = direct.textModel,
                        messages = listOf(
                            OpenRouterMessage(
                                role = "system",
                                content = "أنت مدقق مستقل. أعد JSON فقط بنفس بنية: traceCheck, explanation, hasUncertainInfo, userAnswerCheck, detectedUserInput, isCurrentQuestionAnswered, answers."
                            ),
                            OpenRouterMessage(role = "user", content = prompt)
                        ),
                        stream = false,
                        maxTokens = 2048,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = null,
                    timeoutMs = 15_000L
                ).also {
                    usageTracker.recordCall(
                        direct.providerKind,
                        success = true,
                        latencyMs = it.latencyMs,
                        usage = it.usage
                    )
                }
            }
            parseSolveFn(res.content, candidateA.questionFingerprint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(ORCH_TAG, "Independent verification failed: ${e.message}")
            null
        }
    }

    private suspend fun detectQuestionViaZeroCostBackend(screenshot: Bitmap): QuickDetectionResult {
        val client = backendClient ?: return primaryClient.quickDetect(screenshot)
        val dataUrl = OpenRouterProvider.bitmapToJpegDataUrl(screenshot, quality = 74)
        val startedNs = System.nanoTime()
        val resp = client.solveViaCloud(
            ProviderCompletionRequest(
                modelId = "",
                messages = listOf(
                    OpenRouterMessage(
                        role = "system",
                        content = "أعد JSON فقط يحتوي الحقول: hasProgrammingQuestion (boolean), hasQuestionPrompt (boolean), hasAnswerAreaOrChoices (boolean), isChatOrMessagingOrFeed (boolean), isKeyboardOpen (boolean), questionId (string)."
                    ),
                    OpenRouterMessage(
                        role = "user",
                        content = "هل يوجد سؤال برمجة أو سؤال تدريبي أو تمرين تعليمي على هذه الشاشة؟ أعد JSON فقط."
                    )
                ),
                maxTokens = 512,
                temperature = 0.0,
                requiresImage = true,
                multimodalImageDataUrl = dataUrl,
                taskCategory = CapabilityCategory.IMAGE_UNDERSTANDING
            ),
            timeoutMs = 12_000L
        )
        resp.quotaSnapshot?.let { snap -> _status.update { it.copy(quotaSnapshot = snap) } }
        if (!resp.ok) {
            return primaryClient.quickDetect(screenshot)
        }
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        return parseQuickFn(resp.content).copy(
            quickDetectDurationMs = ms,
            modelUsed = resp.modelId
        )
    }

    private suspend fun readQuestionsViaZeroCostBackend(
        screenshot: Bitmap,
        knownQuestionId: String
    ): QuestionDetectionResult {
        val client = backendClient ?: return primaryClient.readQuestions(screenshot, knownQuestionId)
        val dataUrl = OpenRouterProvider.bitmapToJpegDataUrl(screenshot, quality = 82)
        val startedNs = System.nanoTime()
        val resp = client.solveViaCloud(
            ProviderCompletionRequest(
                modelId = "",
                messages = listOf(
                    OpenRouterMessage(
                        role = "system",
                        content = "استخرج السؤال البرمجي/التعليمي كاملاً مع جميع المكوّنات الظاهرة (لا تحل السؤال): نص السؤال، الأكواد، الصور/المخططات، الجداول، المدخلات والمخرجات، القيود، الأمثلة، اللغة المطلوبة، واكتشف هل المعلومات مكتملة أم ناقصة. " +
                            "أعد JSON فقط بالبنية: hasProgrammingQuestion, isKeyboardOpen, questionId, primaryCategory, needsBetterCapture, questions: [{number, questionText, isManualInput, category, hasDiagramOrTable, isMultiStep, title, problemStatement, inputFormat, outputFormat, constraints, examples, expectedBehavior, requiredLanguage, codeBlocks, tables, diagramsSummary, isComplete, missingInformation}]."
                    ),
                    OpenRouterMessage(
                        role = "user",
                        content = "استخرج البنية الكاملة لكل سؤال برمجة/تعليم ظاهر على الشاشة بصيغة JSON فقط."
                    )
                ),
                maxTokens = 1536,
                temperature = 0.0,
                requiresImage = true,
                multimodalImageDataUrl = dataUrl,
                taskCategory = CapabilityCategory.OCR_AND_VISION
            ),
            timeoutMs = 15_000L
        )
        resp.quotaSnapshot?.let { snap -> _status.update { it.copy(quotaSnapshot = snap) } }
        if (!resp.ok) {
            return primaryClient.readQuestions(screenshot, knownQuestionId)
        }
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        val parsed = parseDetectFn(resp.content)
        return parsed.copy(
            questionId = knownQuestionId.ifBlank { parsed.questionId },
            detectDurationMs = ms,
            modelUsed = resp.modelId
        )
    }

    private suspend fun detectQuestionViaOpenRouter(
        screenshot: Bitmap,
        primaryError: AiProviderError
    ): QuickDetectionResult {
        val directProviders = directProvidersProvider()
        val canUseOpenRouter = isOpenRouterAvailable()
        if (!canUseOpenRouter && directProviders.isEmpty()) {
            throw RuntimeException("Primary Gemini unavailable and no backup AI provider configured", primaryError.toThrowable())
        }
        val dataUrl = OpenRouterProvider.bitmapToJpegDataUrl(screenshot, quality = 74)
        val startedNs = System.nanoTime()
        val messages = listOf(
            OpenRouterMessage(
                role = "system",
                content = "أعد JSON فقط يحتوي الحقول: hasProgrammingQuestion (boolean), hasQuestionPrompt (boolean), hasAnswerAreaOrChoices (boolean), isChatOrMessagingOrFeed (boolean), isKeyboardOpen (boolean), questionId (string). أعد true لأي سؤال برمجة أو تعليمي أو منصة تدريبية أو تتبع كود أو اختبار على الشاشة."
            ),
            OpenRouterMessage(
                role = "user",
                content = "هل يوجد سؤال برمجة أو سؤال تدريبي أو تمرين تعليمي على هذه الشاشة؟ أعد JSON فقط."
            )
        )

        val response = if (canUseOpenRouter) {
            try {
                openRouterTransport.chatCompletion(
                    request = OpenRouterChatRequest(
                        model = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                        messages = messages,
                        stream = false,
                        maxTokens = 512,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = dataUrl,
                    timeoutMs = 12_000L
                ).also {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    usageTracker.recordCall(ProviderKind.OPENROUTER_HYDROGEN, success = true, latencyMs = ms, usage = it.usage)
                    recordSingleHydrogenStatus(success = true, httpStatus = it.httpStatus, error = null)
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                val err = AIErrorClassifier.classify(e)
                recordSingleHydrogenStatus(success = false, httpStatus = (e as? OpenRouterHttpException)?.statusCode, error = err)
                val direct = directProviders.firstOrNull() ?: throw e
                directFallbackTransport.chatCompletion(
                    descriptor = direct,
                    request = OpenRouterChatRequest(
                        model = direct.visionModel,
                        messages = messages,
                        stream = false,
                        maxTokens = 512,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = dataUrl,
                    timeoutMs = 12_000L
                ).also {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    usageTracker.recordCall(direct.providerKind, success = true, latencyMs = ms, usage = it.usage)
                }
            }
        } else {
            val direct = directProviders.first()
            directFallbackTransport.chatCompletion(
                descriptor = direct,
                request = OpenRouterChatRequest(
                    model = direct.visionModel,
                    messages = messages,
                    stream = false,
                    maxTokens = 512,
                    temperature = 0.0
                ),
                multimodalImageDataUrl = dataUrl,
                timeoutMs = 12_000L
            ).also {
                val ms = (System.nanoTime() - startedNs) / 1_000_000L
                usageTracker.recordCall(direct.providerKind, success = true, latencyMs = ms, usage = it.usage)
            }
        }
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        return parseQuickFn(response.content).copy(
            quickDetectDurationMs = ms,
            modelUsed = response.model.ifBlank { OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN }
        )
    }

    private suspend fun readQuestionsViaOpenRouter(
        screenshot: Bitmap,
        knownQuestionId: String,
        primaryError: AiProviderError
    ): QuestionDetectionResult {
        val directProviders = directProvidersProvider()
        val canUseOpenRouter = isOpenRouterAvailable()
        if (!canUseOpenRouter && directProviders.isEmpty()) {
            throw RuntimeException("Primary Gemini unavailable and no backup AI provider configured", primaryError.toThrowable())
        }
        val dataUrl = OpenRouterProvider.bitmapToJpegDataUrl(screenshot, quality = 82)
        val startedNs = System.nanoTime()
        val messages = listOf(
            OpenRouterMessage(
                role = "system",
                content = "استخرج السؤال البرمجي/التعليمي كاملاً مع جميع المكوّنات الظاهرة (لا تحل السؤال): نص السؤال، الأكواد، الصور/المخططات، الجداول، المدخلات والمخرجات، القيود، الأمثلة، اللغة المطلوبة (C/C++/C#/Java/Python/JavaScript/TypeScript/Kotlin/Swift/PHP/Go/Rust)، واكتشف هل المعلومات مكتملة أم ناقصة. " +
                    "أعد JSON فقط بالبنية: hasProgrammingQuestion, isKeyboardOpen, questionId, primaryCategory, needsBetterCapture, questions: [{number, questionText, isManualInput, category, hasDiagramOrTable, isMultiStep, title, problemStatement, inputFormat, outputFormat, constraints, examples, expectedBehavior, requiredLanguage, codeBlocks, tables, diagramsSummary, isComplete, missingInformation}]."
            ),
            OpenRouterMessage(
                role = "user",
                content = "استخرج البنية الكاملة لكل سؤال برمجة/تعليم ظاهر على الشاشة مع الكود والقيود والجداول واللغة المطلوبة بصيغة JSON فقط."
            )
        )

        val response = if (canUseOpenRouter) {
            try {
                openRouterTransport.chatCompletion(
                    request = OpenRouterChatRequest(
                        model = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
                        messages = messages,
                        stream = false,
                        maxTokens = 1536,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = dataUrl,
                    timeoutMs = 15_000L
                ).also {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    usageTracker.recordCall(ProviderKind.OPENROUTER_HYDROGEN, success = true, latencyMs = ms, usage = it.usage)
                    recordSingleHydrogenStatus(success = true, httpStatus = it.httpStatus, error = null)
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                val err = AIErrorClassifier.classify(e)
                recordSingleHydrogenStatus(success = false, httpStatus = (e as? OpenRouterHttpException)?.statusCode, error = err)
                val direct = directProviders.firstOrNull() ?: throw e
                directFallbackTransport.chatCompletion(
                    descriptor = direct,
                    request = OpenRouterChatRequest(
                        model = direct.visionModel,
                        messages = messages,
                        stream = false,
                        maxTokens = 1536,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = dataUrl,
                    timeoutMs = 15_000L
                ).also {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    usageTracker.recordCall(direct.providerKind, success = true, latencyMs = ms, usage = it.usage)
                }
            }
        } else {
            val direct = directProviders.first()
            directFallbackTransport.chatCompletion(
                descriptor = direct,
                request = OpenRouterChatRequest(
                    model = direct.visionModel,
                    messages = messages,
                    stream = false,
                    maxTokens = 1536,
                    temperature = 0.0
                ),
                multimodalImageDataUrl = dataUrl,
                timeoutMs = 15_000L
            ).also {
                val ms = (System.nanoTime() - startedNs) / 1_000_000L
                usageTracker.recordCall(direct.providerKind, success = true, latencyMs = ms, usage = it.usage)
            }
        }
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        val parsed = parseDetectFn(response.content)
        return parsed.copy(
            questionId = knownQuestionId.ifBlank { parsed.questionId },
            detectDurationMs = ms,
            modelUsed = response.model.ifBlank { OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN }
        )
    }

    private fun recordSingleHydrogenStatus(
        success: Boolean,
        httpStatus: Int?,
        error: AiProviderError?
    ) {
        val configured = isOpenRouterAvailable()
        val orState = when {
            !configured || error is AiProviderError.BackendNotConfigured -> OpenRouterHealthState.UNCONFIGURED
            success -> OpenRouterHealthState.PARTIAL_SUCCESS
            error is AiProviderError.InsufficientCredits -> OpenRouterHealthState.INSUFFICIENT_CREDITS
            error is AiProviderError.Unauthorized -> OpenRouterHealthState.UNAUTHORIZED
            error is AiProviderError.Forbidden -> OpenRouterHealthState.FORBIDDEN
            error is AiProviderError.RateLimited -> OpenRouterHealthState.RATE_LIMITED
            error is AiProviderError.NetworkError || error is AiProviderError.Timeout -> OpenRouterHealthState.CONNECTION_ERROR
            else -> OpenRouterHealthState.FAILED
        }
        _status.update {
            it.copy(
                openRouterConfigured = configured,
                openRouterHealthState = orState,
                hydrogenHealth = if (success) ModelHealthStatus.WORKING else ModelHealthStatus.FAILED,
                hydrogenLastHttpStatus = httpStatus ?: if (success) 200 else null,
                hydrogenLastErrorCode = if (success) null else error?.let { err -> err::class.simpleName },
                lastConnectionError = if (error is AiProviderError.NetworkError || error is AiProviderError.Timeout) {
                    AIErrorClassifier.diagnosticMessageArabic(error)
                } else {
                    null
                }
            )
        }
    }

    private fun isOpenRouterAvailable(): Boolean {
        return (openRouterTransport as? OpenRouterProvider)?.isConfigured() ?: true
    }

    private suspend fun solveZeroCostSmartSingle(
        detection: QuestionDetectionResult,
        activeQuestionHint: String?,
        multimodalImageDataUrl: String?
    ): ScreenScanResult {
        val startedNs = System.nanoTime()
        val mode = _status.value.operationMode
        val prompt = buildSolvePromptText(detection, activeQuestionHint)
        val taskReq = inferTaskRequirements(detection, prompt, multimodalImageDataUrl)

        if (mode == AiOperationMode.OFFLINE_ONLY) {
            return solveViaOfflineProvider(detection, prompt, startedNs, reason = "وضع الذكاء المحلي مفعّل", requiresImage = taskReq.requiresImage)
        }

        // Skip all unnecessary network calls when device has no internet connection
        if (!networkAvailabilityProvider()) {
            if (mode == AiOperationMode.CLOUD_FREE_ONLY) {
                throw OpenRouterHttpException(
                    statusCode = 503,
                    errorCode = "NO_INTERNET_CLOUD_ONLY",
                    message = "لا يوجد اتصال بالإنترنت والوضع الحالي محصور بالسحابة المجانية."
                )
            }
            return solveViaOfflineProvider(
                detection = detection,
                prompt = prompt,
                startedNs = startedNs,
                reason = "لا يوجد اتصال بالإنترنت — تم التحويل تلقائياً إلى النموذج المحلي المدمج",
                requiresImage = taskReq.requiresImage
            )
        }

        // 1) Backend-enforced Zero-Cost Cloud Routing (preferred public multi-user path)
        if (backendClient != null && backendClient.isConfigured()) {
            val cloudResp = backendClient.solveViaCloud(
                ProviderCompletionRequest(
                    modelId = "",
                    messages = listOf(
                        OpenRouterMessage(
                            "system",
                            "أنت محرك حل برمجي وتعليمي فائق الدقة لتطبيق Siprex.\n" +
                                "تحقق من كل خطوة برمجية/رياضية في traceCheck قبل اعتماد answers.\n" +
                                "أعد JSON فقط بالبنية: traceCheck, explanation, approachIdea, briefExplanation, timeComplexity, spaceComplexity, language, hasUncertainInfo, userAnswerCheck, detectedUserInput, isCurrentQuestionAnswered, answers: [{number, shortAnswer, isManualInput, copyValue}]." +
                                WebFundamentalsKnowledge.SYSTEM_RULES
                        ),
                        OpenRouterMessage("user", prompt)
                    ),
                    maxTokens = 1536,
                    temperature = 0.1,
                    requiresImage = taskReq.requiresImage,
                    multimodalImageDataUrl = multimodalImageDataUrl,
                    taskCategory = taskReq.category
                )
            )
            cloudResp.quotaSnapshot?.let { snap ->
                _status.update { it.copy(quotaSnapshot = snap) }
            }
            if (cloudResp.ok && cloudResp.priceVerifiedZero) {
                val parsed = parseSolveFn(cloudResp.content, detection.questionId)
                val (report, codeReport) = validator.verifyProgrammingCandidate(detection.questions, parsed)
                if (parsed.answers.isNotEmpty() && report.isValid) {
                    val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(cloudResp.latencyMs)
                    val kind = when (cloudResp.providerId) {
                        "gemini" -> ProviderKind.GEMINI_DEVELOPER_FREE
                        "openrouter" -> ProviderKind.OPENROUTER_DYNAMIC_FREE
                        else -> ProviderKind.FUTURE_FREE_PROVIDER
                    }
                    _status.update {
                        it.copy(
                            lastActiveProvider = kind,
                            activeProviderId = cloudResp.providerId,
                            activeModelId = cloudResp.modelId,
                            cloudAvailable = true,
                            sessionCostUsd = 0.0,
                            lastConnectionError = null,
                            lastVerificationError = null,
                            lastExecutionDisclosure = cloudResp.executionDisclosure
                        )
                    }
                    metrics.recordSample(
                        PipelineTimingSample(
                            totalDurationMs = elapsedMs,
                            modelUsed = "${cloudResp.providerId}:${cloudResp.modelId}",
                            usedFallback = cloudResp.routingMode.contains("RETRY")
                        )
                    )
                    return parsed.copy(
                        analysisDurationMs = elapsedMs,
                        category = detection.primaryCategory,
                        modelUsed = cloudResp.modelId,
                        verified = true,
                        usedFallback = cloudResp.routingMode.contains("RETRY"),
                        formattedSolution = parsed.formattedSolution?.copy(
                            verificationReport = codeReport ?: parsed.formattedSolution.verificationReport
                        ),
                        verificationReport = codeReport ?: parsed.verificationReport
                    )
                }
            } else {
                val err = cloudResp.error ?: AiProviderError.UnknownError("Cloud zero-cost route unavailable")
                _status.update {
                    it.copy(
                        lastPrimaryError = err,
                        lastConnectionError = AIErrorClassifier.diagnosticMessageArabic(err)
                    )
                }
                if (mode == AiOperationMode.CLOUD_FREE_ONLY) {
                    throw OpenRouterHttpException(
                        statusCode = if (err is AiProviderError.QuotaExceeded) 429 else 503,
                        errorCode = err::class.simpleName ?: "CLOUD_UNAVAILABLE",
                        message = AIErrorClassifier.diagnosticMessageArabic(err)
                    )
                }
            }
        }

        // 2) Direct injected SiprexAIProvider candidates (single best model + at most 1 alternative free fallback)
        if (!zeroCostProviders.isNullOrEmpty()) {
            val singleAttemptResult = solveUsingInjectedFreeProviders(detection, prompt, taskReq, startedNs)
            if (singleAttemptResult != null) return singleAttemptResult
            if (mode == AiOperationMode.CLOUD_FREE_ONLY) {
                throw OpenRouterHttpException(503, null, "NO_ELIGIBLE_FREE_MODEL", "No eligible verified-free cloud provider available")
            }
        }

        // 3) Fallback to primaryClient (Firebase AI Logic) only if backend isn't configured and cloud providers weren't exhausted
        if (backendClient == null || !backendClient.isConfigured()) {
            try {
                val primaryResult = primaryClient.solveQuestions(detection, activeQuestionHint)
                val (primaryReport, codeReport) = validator.verifyProgrammingCandidate(detection.questions, primaryResult)
                if (primaryResult.answers.isNotEmpty() && primaryReport.isValid) {
                    markPrimarySucceeded(false)
                    return primaryResult.copy(
                        verified = true,
                        formattedSolution = primaryResult.formattedSolution?.copy(
                            verificationReport = codeReport ?: primaryResult.formattedSolution.verificationReport
                        ),
                        verificationReport = codeReport ?: primaryResult.verificationReport
                    )
                }
            } catch (e: CancellationException) {
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                val err = AIErrorClassifier.classify(e)
                _status.update { it.copy(lastPrimaryError = err, lastConnectionError = AIErrorClassifier.diagnosticMessageArabic(err)) }
                if (mode == AiOperationMode.CLOUD_FREE_ONLY) throw e
            } catch (e: Exception) {
                val err = AIErrorClassifier.classify(e)
                _status.update { it.copy(lastPrimaryError = err, lastConnectionError = AIErrorClassifier.diagnosticMessageArabic(err)) }
                if (mode == AiOperationMode.CLOUD_FREE_ONLY) throw e
            }
        }

        // 4) Auto fallback to Local Offline Programming AI (never paid fallback!)
        return solveViaOfflineProvider(
            detection = detection,
            prompt = prompt,
            startedNs = startedNs,
            reason = "تعذر الاتصال بالسحابة المجانية أو استُنفدت الحصة — تم التحويل إلى الذكاء المحلي",
            requiresImage = taskReq.requiresImage
        )
    }

    private suspend fun solveUsingInjectedFreeProviders(
        detection: QuestionDetectionResult,
        prompt: String,
        taskReq: TaskRequirements,
        startedNs: Long
    ): ScreenScanResult? {
        val eligible = mutableListOf<Triple<SiprexAIProvider, ModelMetadata, Int>>()
        for (provider in zeroCostProviders.orEmpty()) {
            val status = runCatching { provider.getProviderStatus() }.getOrNull()
            if (status != null && (!status.enabled || !status.configured)) continue
            val models = runCatching { provider.getAvailableModels(false) }.getOrDefault(emptyList())
            for (model in models) {
                if (!model.priceVerifiedZero) continue
                val pricing = runCatching { provider.getModelPricing(model.id) }.getOrNull()
                if (pricing != null && !pricing.strictlyZero()) continue
                val check = provider.validateFreeEligibility(model, taskReq)
                if (!check.eligible) continue
                val score = scoreLocalCandidate(model, taskReq)
                eligible.add(Triple(provider, model, score))
            }
        }
        val ranked = eligible.sortedByDescending { it.third }
        val primary = ranked.firstOrNull() ?: return null
        val alternative = ranked.firstOrNull { it.first.providerId != primary.first.providerId }
            ?: ranked.firstOrNull { it.second.id != primary.second.id }

        val attempts = listOfNotNull(primary, alternative).take(2)
        for ((index, candidate) in attempts.withIndex()) {
            val (provider, model, _) = candidate
            val resp = provider.generateResponse(
                ProviderCompletionRequest(
                    modelId = model.id,
                    messages = listOf(OpenRouterMessage("user", prompt)),
                    maxTokens = 1536,
                    temperature = 0.1,
                    requiresImage = taskReq.requiresImage,
                    taskCategory = taskReq.category
                )
            )
            if (!resp.ok || !resp.priceVerifiedZero) continue
            val parsed = parseSolveFn(resp.content, detection.questionId)
            val (report, codeReport) = validator.verifyProgrammingCandidate(detection.questions, parsed)
            if (parsed.answers.isNotEmpty() && report.isValid) {
                val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                _status.update {
                    it.copy(
                        activeProviderId = provider.providerId,
                        activeModelId = model.id,
                        activeModelCapabilities = model.capabilities,
                        cloudAvailable = true,
                        sessionCostUsd = 0.0,
                        lastActiveProvider = when (provider.providerId) {
                            "gemini" -> ProviderKind.GEMINI_DEVELOPER_FREE
                            "openrouter" -> ProviderKind.OPENROUTER_DYNAMIC_FREE
                            else -> ProviderKind.FUTURE_FREE_PROVIDER
                        },
                        lastExecutionDisclosure = resp.executionDisclosure
                    )
                }
                return parsed.copy(
                    analysisDurationMs = elapsedMs,
                    modelUsed = model.id,
                    verified = true,
                    usedFallback = index > 0,
                    formattedSolution = parsed.formattedSolution?.copy(
                        verificationReport = codeReport ?: parsed.formattedSolution.verificationReport
                    ),
                    verificationReport = codeReport ?: parsed.verificationReport
                )
            }
        }
        return null
    }

    private suspend fun solveViaOfflineProvider(
        detection: QuestionDetectionResult,
        prompt: String,
        startedNs: Long,
        reason: String,
        requiresImage: Boolean = false
    ): ScreenScanResult {
        if (requiresImage) {
            throw OpenRouterHttpException(
                statusCode = 422,
                errorCode = "OFFLINE_MODALITY_UNSUPPORTED",
                message = "هذا الطلب يتضمن صورة/رؤية حاسوبية ولا يدعمه النموذج المحلي النصي (Qwen3-0.6B). اتصل بالإنترنت لاستخدام المزود السحابي أو أرسل نص السؤال."
            )
        }
        val local = offlineProvider
            ?: throw OpenRouterHttpException(503, null, "OFFLINE_UNAVAILABLE", "المحرك المحلي غير متاح")
        val models = runCatching { local.getAvailableModels(false) }.getOrDefault(emptyList())
        val selected = models.firstOrNull { it.available } ?: models.firstOrNull()
        val resp = local.generateResponse(
            ProviderCompletionRequest(
                modelId = selected?.id ?: com.example.offline.OfflineModelCatalog.BUNDLED_MODEL_ID,
                messages = listOf(OpenRouterMessage("user", prompt)),
                maxTokens = 768,
                temperature = 0.1,
                requiresImage = false,
                taskCategory = CapabilityCategory.CODING
            )
        )
        val offlineStatus = runCatching { local.getProviderStatus() }.getOrNull()
        _status.update {
            it.copy(
                lastActiveProvider = ProviderKind.LOCAL_OFFLINE,
                activeProviderId = local.providerId,
                activeModelId = resp.modelId,
                offlineAvailable = offlineStatus?.healthy == true || offlineStatus?.configured == true,
                offlineStatusSummary = offlineStatus?.statusMessage ?: reason,
                lastExecutionDisclosure = resp.executionDisclosure,
                sessionCostUsd = 0.0
            )
        }
        if (!resp.ok) {
            throw OpenRouterHttpException(
                statusCode = 503,
                errorCode = "OFFLINE_MODEL_NOT_READY",
                message = resp.error?.let { AIErrorClassifier.diagnosticMessageArabic(it) } ?: resp.error?.detail ?: reason
            )
        }
        val parsed = parseSolveFn(resp.content, detection.questionId)
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
        return parsed.copy(
            analysisDurationMs = elapsedMs,
            modelUsed = "offline:${resp.modelId}",
            verified = parsed.answers.isNotEmpty() && !parsed.hasUncertainInfo,
            usedFallback = true
        )
    }

    private fun inferTaskRequirements(
        detection: QuestionDetectionResult,
        prompt: String,
        multimodalImageDataUrl: String?
    ): TaskRequirements {
        val requiresImage = !multimodalImageDataUrl.isNullOrBlank() ||
            detection.questions.any { it.hasDiagramOrTable }
        val category = when {
            requiresImage -> CapabilityCategory.IMAGE_UNDERSTANDING
            detection.primaryCategory == QuestionCategory.CODE_DEBUGGING -> CapabilityCategory.CODE_DEBUGGING
            detection.primaryCategory == QuestionCategory.MATHEMATICS ||
                detection.primaryCategory == QuestionCategory.ALGEBRA_GEOMETRY -> CapabilityCategory.MATHEMATICS
            detection.primaryCategory == QuestionCategory.PROGRAMMING -> CapabilityCategory.CODING
            else -> CapabilityCategory.CODING
        }
        return TaskRequirements(
            category = category,
            requiresImage = requiresImage,
            requiresStructuredOutput = true,
            minContextTokens = if (prompt.length > 10_000) 16_384 else 4_096
        )
    }

    private fun scoreLocalCandidate(model: ModelMetadata, task: TaskRequirements): Int {
        var score = 0
        if (task.category in model.capabilities) score += 45
        if (CapabilityCategory.CODING in model.capabilities) score += 20
        if (task.requiresStructuredOutput && model.supportsStructuredOutputs) score += 15
        if (model.providerId == "gemini") score += 10
        if (model.id.contains("coder", ignoreCase = true)) score += 20
        return score
    }

    private fun AiProviderError.toThrowable(): Throwable {
        return when (this) {
            is AiProviderError.QuotaExceeded -> OpenRouterHttpException(429, null, "quota_exceeded", detail.ifBlank { "Quota exceeded" })
            is AiProviderError.RateLimited -> OpenRouterHttpException(429, retryAfterMs, "rate_limited", detail)
            else -> IllegalStateException(detail.ifBlank { this::class.simpleName.orEmpty() })
        }
    }

    companion object {
        fun buildSolvePromptText(
            detection: QuestionDetectionResult,
            activeQuestionHint: String?
        ): String {
            val formattedQuestions = detection.questions
                .sortedBy { it.number }
                .joinToString("\n\n") { q ->
                    val s = q.structured
                    if (s != null) {
                        s.toStructuredPromptBlock()
                    } else {
                        val mode = if (q.isManualInput) "إدخال يدوي/كود" else "اختيار من متعدد أو ناتج مباشر"
                        "السؤال ${q.number} ($mode):\n${q.questionText}"
                    }
                }

            val hintText = if (!activeQuestionHint.isNullOrBlank()) {
                "\nتلميح السؤال النشط السابق: ($activeQuestionHint). " +
                    "إذا ظهر اختيار/إدخال الطالب فتحقق منه (NONE/CORRECT/WRONG/UNKNOWN)."
            } else {
                ""
            }
            return "حل السؤال البرمجي التالي باللغة المطلوبة حصراً بدقة عالية، وتحقق من النحو والمنطق والحالات الطرفية والقيود والتعقيد قبل إرجاع النتيجة بالترتيب:\n\n$formattedQuestions$hintText"
        }
    }
}
