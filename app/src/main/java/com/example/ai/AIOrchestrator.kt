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
    }
) {
    private val healthLock = Any()
    private var currentHealthState: PrimaryHealthState = PrimaryHealthState.HEALTHY
    private var cooldownUntilMs: Long = 0L
    private var consecutivePrimaryFailures: Int = 0
    private var parallelFailoversCount: Int = 0
    private var primaryRecoveriesCount: Int = 0

    private val _status = MutableStateFlow(OrchestratorStatus())
    val status: StateFlow<OrchestratorStatus> = _status.asStateFlow()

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
        parseResultFn = parseSolveFn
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
                it.copy(
                    primaryHealthState = PrimaryHealthState.HEALTHY,
                    cooldownUntilMs = 0L,
                    lastPrimaryError = null,
                    lastActiveProvider = ProviderKind.GEMINI_PRIMARY,
                    primaryRecoveriesCount = primaryRecoveriesCount,
                    sessionCostUsd = usageTracker.currentSessionCostUsd()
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
                    primaryError = AiProviderError.UnknownError("primary_validation_incomplete")
                )
            } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    val err = AIErrorClassifier.classify(e)
                    usageTracker.recordCall(ProviderKind.GEMINI_PRIMARY, success = false, latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
                    markPrimaryFailed(err)
                    return solveWithParallelOpenRouter(detection, activeQuestionHint, err)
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
                return solveWithParallelOpenRouter(detection, activeQuestionHint, err)
            }
        }

        // Primary في فترة التبريد -> حل مباشر عبر الموديلين الاحتياطيين بالتوازي
        val cooldownErr = _status.value.lastPrimaryError ?: AiProviderError.QuotaExceeded("cooldown")
        return solveWithParallelOpenRouter(detection, activeQuestionHint, cooldownErr)
    }

    private suspend fun solveWithParallelOpenRouter(
        detection: QuestionDetectionResult,
        activeQuestionHint: String?,
        primaryError: AiProviderError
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
                primaryError = primaryError
            )
        } catch (e: ParallelFallbackFailedException) {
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

        return when (outcome) {
            is DecisionOutcome.VerifiedSingleAnswer -> {
                val usedKind = if (execution.hydrogenCandidate != null) {
                    ProviderKind.OPENROUTER_HYDROGEN
                } else {
                    ProviderKind.OPENROUTER_GPT_ASTRA
                }
                _status.update {
                    it.copy(
                        lastActiveProvider = usedKind,
                        sessionCostUsd = usageTracker.currentSessionCostUsd()
                    )
                }
                metrics.recordSample(
                    PipelineTimingSample(
                        totalDurationMs = totalMs,
                        modelUsed = "parallel_openrouter_verified",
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
                    modelUsed = "parallel_verified",
                    escalated = true,
                    verified = true,
                    usedFallback = true,
                    formattedSolution = outcome.formattedSolution,
                    verificationReport = outcome.verificationReport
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
                    modelUsed = "parallel_unverified",
                    escalated = true,
                    verified = false,
                    usedFallback = true
                )
            }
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
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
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
                        maxTokens = 2048,
                        temperature = 0.0
                    ),
                    multimodalImageDataUrl = dataUrl,
                    timeoutMs = 15_000L
                ).also {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    usageTracker.recordCall(ProviderKind.OPENROUTER_HYDROGEN, success = true, latencyMs = ms, usage = it.usage)
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                val direct = directProviders.firstOrNull() ?: throw e
                directFallbackTransport.chatCompletion(
                    descriptor = direct,
                    request = OpenRouterChatRequest(
                        model = direct.visionModel,
                        messages = messages,
                        stream = false,
                        maxTokens = 2048,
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
                    maxTokens = 2048,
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

    private fun isOpenRouterAvailable(): Boolean {
        return (openRouterTransport as? OpenRouterProvider)?.isConfigured() ?: true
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
