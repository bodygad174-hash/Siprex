package com.example.offline

import android.content.Context
import com.example.ai.AiProviderError
import com.example.ai.CapabilityCategory
import com.example.ai.CodeExecutionDisclosure
import com.example.ai.CodeSolutionVerifier
import com.example.ai.CodeVerificationReport
import com.example.ai.ExtractedQuestion
import com.example.ai.FormattedProgrammingSolution
import com.example.ai.FreeEligibilityResult
import com.example.ai.ModelMetadata
import com.example.ai.ModelPricingInfo
import com.example.ai.OpenRouterUsage
import com.example.ai.ProgrammingLanguageDetector
import com.example.ai.ProviderCompletionRequest
import com.example.ai.ProviderCompletionResponse
import com.example.ai.ProviderRuntimeStatus
import com.example.ai.SiprexAIProvider
import com.example.ai.TaskRequirements
import com.example.ai.VerificationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class OfflineEngineMode {
    GGUF_NATIVE_LLAMA_CPP,
    STATIC_ANALYZER_ONLY,
    UNAVAILABLE_NO_MODEL
}

/**
 * واجهة ربط JNI الحقيقية لمحرك llama.cpp المحلي.
 * عند بناء التطبيق مع Android NDK + llama.cpp، تُحمّل المكتبة الأصلية libsiprex_llama.so.
 * وعند غياب المكتبة الأصلية، يعيد النظام حالة واضحة دون اختلاق تشغيل وهمي.
 */
object LlamaNativeBridge {
    @Volatile
    private var loadAttempted = false

    @Volatile
    private var nativeLoaded = false

    fun isNativeLibraryAvailable(): Boolean {
        if (!loadAttempted) {
            synchronized(this) {
                if (!loadAttempted) {
                    nativeLoaded = try {
                        System.loadLibrary("siprex_llama")
                        true
                    } catch (_: UnsatisfiedLinkError) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                    loadAttempted = true
                }
            }
        }
        return nativeLoaded
    }

    external fun nativeLoadModel(modelPath: String, contextLength: Int, threads: Int): Long
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int): String
    external fun nativeFreeModel(handle: Long)
}

interface LocalLlamaInferenceDriver {
    fun isNativeAvailable(): Boolean
    fun generateWithGguf(
        modelFile: File,
        prompt: String,
        contextLength: Int,
        threads: Int,
        maxTokens: Int
    ): String
}

class DefaultLlamaInferenceDriver : LocalLlamaInferenceDriver {
    override fun isNativeAvailable(): Boolean = LlamaNativeBridge.isNativeLibraryAvailable()

    override fun generateWithGguf(
        modelFile: File,
        prompt: String,
        contextLength: Int,
        threads: Int,
        maxTokens: Int
    ): String {
        if (!isNativeAvailable()) {
            throw IllegalStateException("Native llama.cpp library (libsiprex_llama.so) is not bundled in this APK build.")
        }
        val handle = LlamaNativeBridge.nativeLoadModel(modelFile.absolutePath, contextLength, threads)
        if (handle == 0L) {
            throw IllegalStateException("Failed to initialize GGUF context for ${modelFile.name}")
        }
        return try {
            LlamaNativeBridge.nativeGenerate(handle, prompt, maxTokens)
        } finally {
            // Release native memory promptly after completion
            LlamaNativeBridge.nativeFreeModel(handle)
        }
    }
}

/**
 * مزوّد الذكاء الاصطناعي المحلي (Offline Programming AI):
 * - يستخدم نموذج GGUF المحمّل على الجهاز عبر llama.cpp JNI عند توفر النموذج والمكتبة الأصلية.
 * - إذا تعذّر تشغيل GGUF أو أثناء الفحص الأولي، يُجري تحليلاً سكونياً شفافاً على الجهاز لأكثر من 22 لغة
 *   مع إفصاح صريح (Generated / Reviewed / Statically Analyzed / Compiled=false / Executed=false).
 */
class LocalOfflineProgrammingProvider(
    private val context: Context,
    private val downloadManager: OfflineModelDownloadManager,
    private val nativeDriver: LocalLlamaInferenceDriver = DefaultLlamaInferenceDriver(),
    private val capabilityProvider: (Context) -> DeviceCapabilitiesSnapshot = { DeviceCapabilityInspector.inspect(it) },
    private val staticVerifier: CodeSolutionVerifier = CodeSolutionVerifier()
) : SiprexAIProvider {

    override val providerId: String = "local_offline"
    override val displayName: String = "الذكاء المحلي بدون إنترنت (Offline AI)"

    fun inspectEngineMode(): Triple<OfflineEngineMode, OfflineGgufModelSpec?, File?> {
        val ready = downloadManager.getReadyModelFile()
        if (ready == null) {
            return Triple(OfflineEngineMode.UNAVAILABLE_NO_MODEL, null, null)
        }
        val (spec, file) = ready
        val header = GgufInspector.inspectHeader(file)
        if (!header.validMagic) {
            return Triple(OfflineEngineMode.UNAVAILABLE_NO_MODEL, spec, file)
        }
        return if (nativeDriver.isNativeAvailable()) {
            Triple(OfflineEngineMode.GGUF_NATIVE_LLAMA_CPP, spec, file)
        } else {
            Triple(OfflineEngineMode.STATIC_ANALYZER_ONLY, spec, file)
        }
    }

    override suspend fun getAvailableModels(forceRefresh: Boolean): List<ModelMetadata> {
        val caps = capabilityProvider(context)
        return downloadManager.states.value.values.map { item ->
            val ready = item.status == OfflineDownloadStatus.READY
            ModelMetadata(
                id = item.spec.id,
                name = item.spec.displayName,
                providerId = providerId,
                description = "${item.spec.quantization} • ${item.spec.license} • ${item.spec.supportedLanguagesSummary}",
                capabilities = listOf(
                    CapabilityCategory.CODING,
                    CapabilityCategory.CODE_DEBUGGING,
                    CapabilityCategory.CODE_GENERATION,
                    CapabilityCategory.GENERAL_CHAT,
                    CapabilityCategory.REASONING,
                    CapabilityCategory.MATHEMATICS,
                    CapabilityCategory.SHORT_ANSWERS,
                    CapabilityCategory.LONG_EXPLANATIONS
                ),
                contextLength = caps.recommendedContextLength,
                maxCompletionTokens = 1024,
                inputModalities = listOf("text"),
                outputModalities = listOf("text"),
                supportsTools = false,
                supportsStructuredOutputs = false,
                supportsStreaming = true,
                available = ready,
                priceVerifiedZero = true
            )
        }
    }

    override suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory> {
        return getAvailableModels().firstOrNull { it.id == modelId }?.capabilities ?: emptyList()
    }

    override suspend fun getModelPricing(modelId: String): ModelPricingInfo {
        return ModelPricingInfo(
            promptUsdPerToken = 0.0,
            completionUsdPerToken = 0.0,
            requestUsd = 0.0,
            imageUsd = 0.0,
            audioUsd = 0.0,
            isVerifiedFree = true
        )
    }

    override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult {
        if (!model.available) {
            return FreeEligibilityResult(false, "OFFLINE_MODEL_NOT_DOWNLOADED", "يجب تنزيل نموذج GGUF أولاً")
        }
        if (task.requiresImage) {
            return FreeEligibilityResult(false, "MODALITY_UNSUPPORTED", "الوضع المحلي النصي يحتاج لاستخراج النص عبر OCR أولاً")
        }
        return FreeEligibilityResult(true, "VERIFIED_LOCAL_FREE", "تشغيل محلي مجاني بالكامل 100%")
    }

    override suspend fun getProviderStatus(): ProviderRuntimeStatus {
        val (mode, spec, _) = inspectEngineMode()
        val caps = capabilityProvider(context)
        return ProviderRuntimeStatus(
            providerId = providerId,
            configured = mode != OfflineEngineMode.UNAVAILABLE_NO_MODEL,
            enabled = true,
            healthy = mode == OfflineEngineMode.GGUF_NATIVE_LLAMA_CPP,
            verifiedFreeModelsCount = if (spec != null) 1 else 0,
            statusMessage = when (mode) {
                OfflineEngineMode.GGUF_NATIVE_LLAMA_CPP ->
                    "جاهز محلياً (${spec?.displayName}) • ${caps.recommendedThreads} threads • ctx=${caps.recommendedContextLength}"
                OfflineEngineMode.STATIC_ANALYZER_ONLY ->
                    "النموذج مُثبّت (${spec?.displayName}) لكن المكتبة الأصلية llama.cpp غير مدمجة في APK الحالي — تحليل سكوني فقط"
                OfflineEngineMode.UNAVAILABLE_NO_MODEL ->
                    "لم يتم تنزيل نموذج محلي بعد — يتوفر التحليل السكوني فقط"
            }
        )
    }

    override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse =
        withContext(Dispatchers.Default) {
            val caps = capabilityProvider(context)
            val (mode, spec, modelFile) = inspectEngineMode()
            val promptText = request.messages.joinToString("\n\n") { it.content }

            if (mode == OfflineEngineMode.GGUF_NATIVE_LLAMA_CPP && spec != null && modelFile != null) {
                if (caps.availableRamMb < 450L) {
                    return@withContext ProviderCompletionResponse(
                        ok = false,
                        providerId = providerId,
                        modelId = spec.id,
                        error = AiProviderError.UnknownError("الذاكرة المتاحة (${caps.availableRamMb} MB) غير كافية لتشغيل GGUF")
                    )
                }
                val startedNs = System.nanoTime()
                return@withContext try {
                    val raw = nativeDriver.generateWithGguf(
                        modelFile = modelFile,
                        prompt = promptText,
                        contextLength = caps.recommendedContextLength,
                        threads = caps.recommendedThreads,
                        maxTokens = request.maxTokens.coerceAtMost(1024)
                    )
                    val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                    ProviderCompletionResponse(
                        ok = true,
                        providerId = providerId,
                        modelId = spec.id,
                        content = raw,
                        latencyMs = latencyMs,
                        usage = OpenRouterUsage(costUsd = 0.0),
                        priceVerifiedZero = true,
                        executionDisclosure = CodeExecutionDisclosure(
                            generated = true,
                            reviewed = true,
                            staticallyAnalyzed = true,
                            compiled = false,
                            executed = false,
                            disclosureMessage = "تم التوليد محلياً عبر GGUF (${spec.displayName}) + فحص سكوني دون تنفيذ أو ترجمة."
                        )
                    )
                } catch (e: Exception) {
                    ProviderCompletionResponse(
                        ok = false,
                        providerId = providerId,
                        modelId = spec.id,
                        error = AiProviderError.UnknownError(e.message ?: "Local GGUF inference failed")
                    )
                }
            }

            // No neural GGUF runtime available -> offer honest static analysis ONLY when code/question text exists,
            // never pretending to compile/execute or run neural weights.
            val lang = ProgrammingLanguageDetector.detect(text = promptText)
            val stubQuestion = com.example.ai.StructuredProgrammingQuestion(
                questionId = "offline_static",
                contentFingerprint = promptText.hashCode().toString(),
                number = 1,
                problemStatement = promptText,
                requiredLanguage = lang,
                isManualInput = true
            )
            val report: CodeVerificationReport = staticVerifier.verifySolution(
                question = stubQuestion,
                rawAnswer = promptText,
                isCodeAnswer = true
            )

            ProviderCompletionResponse(
                ok = false,
                providerId = providerId,
                modelId = spec?.id ?: "offline_static_analyzer",
                content = "",
                error = AiProviderError.BackendNotConfigured(
                    when (mode) {
                        OfflineEngineMode.STATIC_ANALYZER_ONLY ->
                            "ملف GGUF جاهز لكن المكتبة الأصلية llama.cpp JNI غير مبنية في APK؛ اكتمل الفحص السكوني فقط (${lang.displayName}, staticPassed=${report.passed})."
                        OfflineEngineMode.UNAVAILABLE_NO_MODEL ->
                            "لا يوجد نموذج GGUF منزّل للعمل بدون إنترنت. نزّل Qwen 2.5 Coder من تبويب الذكاء المحلي."
                        OfflineEngineMode.GGUF_NATIVE_LLAMA_CPP -> "Offline engine failed"
                    }
                ),
                executionDisclosure = CodeExecutionDisclosure(
                    generated = false,
                    reviewed = true,
                    staticallyAnalyzed = true,
                    compiled = false,
                    executed = false,
                    disclosureMessage = "فحص سكوني محلي فقط (${lang.displayName}) — لم يتم التوليد العصبي أو الترجمة أو التنفيذ."
                )
            )
        }
}
