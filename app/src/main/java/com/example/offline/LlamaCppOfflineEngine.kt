package com.example.offline

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.example.ai.AiProviderError
import com.example.ai.CapabilityCategory
import com.example.ai.CodeExecutionDisclosure
import com.example.ai.FreeEligibilityResult
import com.example.ai.ModelMetadata
import com.example.ai.ModelPricingInfo
import com.example.ai.OpenRouterUsage
import com.example.ai.ProviderCompletionRequest
import com.example.ai.ProviderCompletionResponse
import com.example.ai.ProviderRuntimeStatus
import com.example.ai.SiprexAIProvider
import com.example.ai.TaskRequirements
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class OfflineEngineMode {
    NATIVE_MODEL_LOADED,
    NATIVE_READY_UNLOADED,
    UNAVAILABLE_NO_MODEL,
    NATIVE_LIBRARY_MISSING
}

data class LoadedLocalModelInfo(
    val modelId: String,
    val displayName: String,
    val filePath: String,
    val contextLength: Int,
    val threads: Int,
    val estimatedRamMb: Long,
    val nativeSummary: String,
    val measuredRamDeltaMb: Long = 0L,
    val availableRamBeforeLoadMb: Long = 0L,
    val availableRamAfterLoadMb: Long = 0L,
    val compatibilityTier: DeviceCompatibilityTier = DeviceCompatibilityTier.BALANCED_4GB
)

data class SafetyCheckResult(
    val safe: Boolean,
    val requiredRamMb: Long,
    val availableRamMb: Long,
    val reason: String? = null
)

/**
 * Callback invoked from native llama.cpp C++ code for every valid UTF-8 chunk generated.
 * Return false to abort generation cleanly.
 */
interface TokenStreamCallback {
    fun onToken(piece: String): Boolean
}

/**
 * Real JNI bridge linked against pinned llama.cpp v1.2.0 (7b923e60af99239b876f33c192b736623ab573cf)
 * compiled as libsiprex_llama.so for Android arm64-v8a.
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

    external fun nativeInitBackend(): Boolean
    external fun nativeGetRevisionInfo(): String
    external fun nativeGetLastError(): String
    external fun nativeLoadModel(modelPath: String, contextLength: Int, threads: Int): Long
    external fun nativeGetModelSummary(handle: Long): String
    external fun nativeRequestStop(handle: Long)
    external fun nativeClearContext(handle: Long)
    external fun nativeGenerateStream(
        handle: Long,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        callback: TokenStreamCallback?
    ): String
    external fun nativeFreeModel(handle: Long)
    external fun nativeShutdownBackend()
}

interface LocalLlamaInferenceDriver {
    fun isNativeAvailable(): Boolean
    fun initBackend(): Boolean
    fun getRevisionInfo(): String
    fun getLastError(): String
    fun loadModel(modelFile: File, contextLength: Int, threads: Int): Long
    fun getModelSummary(handle: Long): String
    fun requestStop(handle: Long)
    fun clearContext(handle: Long)
    fun generateStream(
        handle: Long,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        callback: TokenStreamCallback?
    ): String
    fun freeModel(handle: Long)
}

class DefaultLlamaInferenceDriver : LocalLlamaInferenceDriver {
    override fun isNativeAvailable(): Boolean = LlamaNativeBridge.isNativeLibraryAvailable()

    override fun initBackend(): Boolean =
        if (isNativeAvailable()) LlamaNativeBridge.nativeInitBackend() else false

    override fun getRevisionInfo(): String =
        if (isNativeAvailable()) LlamaNativeBridge.nativeGetRevisionInfo()
        else "libsiprex_llama.so not loaded (expected llama.cpp ${OfflineModelCatalog.LLAMA_CPP_TAG})"

    override fun getLastError(): String =
        if (isNativeAvailable()) LlamaNativeBridge.nativeGetLastError()
        else "Native llama.cpp library is unavailable"

    override fun loadModel(modelFile: File, contextLength: Int, threads: Int): Long {
        if (!isNativeAvailable()) {
            throw IllegalStateException("Native llama.cpp library (libsiprex_llama.so) is not loaded.")
        }
        return LlamaNativeBridge.nativeLoadModel(modelFile.absolutePath, contextLength, threads)
    }

    override fun getModelSummary(handle: Long): String =
        if (isNativeAvailable() && handle != 0L) LlamaNativeBridge.nativeGetModelSummary(handle) else ""

    override fun requestStop(handle: Long) {
        if (isNativeAvailable() && handle != 0L) LlamaNativeBridge.nativeRequestStop(handle)
    }

    override fun clearContext(handle: Long) {
        if (isNativeAvailable() && handle != 0L) LlamaNativeBridge.nativeClearContext(handle)
    }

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
        if (!isNativeAvailable() || handle == 0L) {
            throw IllegalStateException("No native llama.cpp model is loaded.")
        }
        return LlamaNativeBridge.nativeGenerateStream(
            handle = handle,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            maxTokens = maxTokens,
            temperature = temperature,
            topP = topP,
            topK = topK,
            callback = callback
        )
    }

    override fun freeModel(handle: Long) {
        if (isNativeAvailable() && handle != 0L) {
            LlamaNativeBridge.nativeFreeModel(handle)
        }
    }
}

/**
 * Real on-device llama.cpp AI provider integrated directly with Siprex's SiprexAIProvider contract.
 * - Zero fake responses, zero Termux dependency, zero internet needed once GGUF is downloaded.
 * - Runs all loading/inference strictly on Dispatchers.IO.
 * - Enforces device RAM, thermal, storage, and context-size safety before loading native weights.
 * - Supports real token streaming, immediate stop/cancellation, and lifecycle-safe native memory cleanup.
 */
class LocalOfflineProgrammingProvider(
    private val context: Context,
    private val downloadManager: OfflineModelDownloadManager,
    private val nativeDriver: LocalLlamaInferenceDriver = DefaultLlamaInferenceDriver(),
    private val capabilityProvider: (Context) -> DeviceCapabilitiesSnapshot = { DeviceCapabilityInspector.inspect(it) }
) : SiprexAIProvider {

    override val providerId: String = "local_offline"
    override val displayName: String = "الذكاء المحلي (llama.cpp GGUF)"

    private val handleRef = AtomicLong(0L)
    private val isGeneratingRef = AtomicBoolean(false)
    private val backendInitDone = AtomicBoolean(false)

    private val _loadedModel = MutableStateFlow<LoadedLocalModelInfo?>(null)
    val loadedModel: StateFlow<LoadedLocalModelInfo?> = _loadedModel.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun evaluateLoadSafety(
        spec: OfflineGgufModelSpec,
        requestedContextLength: Int,
        caps: DeviceCapabilitiesSnapshot = capabilityProvider(context)
    ): SafetyCheckResult {
        val safeCtx = requestedContextLength.coerceIn(256, 4096)
        val requiredRam = spec.estimateRequiredRamMb(safeCtx)
        return when {
            !caps.isArm64 ->
                SafetyCheckResult(
                    safe = false,
                    requiredRamMb = requiredRam,
                    availableRamMb = caps.availableRamMb,
                    reason = "معمارية الجهاز (${caps.primaryAbi.ifBlank { "غير معروفة" }}) غير مدعومة للتشغيل المحلي (يتطلب arm64-v8a) — تبقى خدمات Gemini و OpenRouter متاحة عند الاتصال."
                )
            caps.isLowRamDevice || caps.totalRamMb in 1 until spec.minRecommendedRamMb ->
                SafetyCheckResult(
                    safe = false,
                    requiredRamMb = requiredRam,
                    availableRamMb = caps.availableRamMb,
                    reason = "ذاكرة الجهاز (${caps.totalRamMb} MB) أقل من الحد الآمن (${spec.minRecommendedRamMb} MB) لتشغيل ${spec.displayName} محلياً — تبقى خدمات الإنترنت (Gemini / OpenRouter) متاحة."
                )
            caps.thermalLevel == DeviceThermalLevel.CRITICAL ->
                SafetyCheckResult(
                    safe = false,
                    requiredRamMb = requiredRam,
                    availableRamMb = caps.availableRamMb,
                    reason = "درجة حرارة الجهاز مرتفعة جداً حالياً — تم إيقاف التحميل المحلي لحماية الجهاز، وتبقى الخدمات السحابية متاحة."
                )
            caps.availableRamMb in 1 until requiredRam ->
                SafetyCheckResult(
                    safe = false,
                    requiredRamMb = requiredRam,
                    availableRamMb = caps.availableRamMb,
                    reason = "الذاكرة المتاحة (${caps.availableRamMb} MB) أقل من المطلوب (~$requiredRam MB) لسياق $safeCtx token. قلّل حجم السياق أو استخدم الوضع السحابي."
                )
            else -> SafetyCheckResult(
                safe = true,
                requiredRamMb = requiredRam,
                availableRamMb = caps.availableRamMb
            )
        }
    }

    fun initializeEngine(): Result<String> {
        if (!nativeDriver.isNativeAvailable()) {
            val msg = "المكتبة الأصلية libsiprex_llama.so غير متاحة في هذه الحزمة"
            _lastError.value = msg
            return Result.failure(IllegalStateException(msg))
        }
        return runCatching {
            if (!backendInitDone.get()) {
                val ok = nativeDriver.initBackend()
                if (!ok) error(nativeDriver.getLastError().ifBlank { "تعذّر تهيئة llama.cpp backend" })
                backendInitDone.set(true)
            }
            _lastError.value = null
            nativeDriver.getRevisionInfo()
        }.onFailure { _lastError.value = it.message }
    }

    suspend fun loadModel(
        modelId: String? = null,
        contextLength: Int? = null,
        threads: Int? = null
    ): Result<LoadedLocalModelInfo> = withContext(Dispatchers.IO) {
        if (!nativeDriver.isNativeAvailable()) {
            val msg = "المكتبة الأصلية libsiprex_llama.so غير متاحة في هذا البناء"
            _lastError.value = msg
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val targetModelId = modelId ?: OfflineModelCatalog.BUNDLED_MODEL_ID
        val targetSpec = OfflineModelCatalog.findById(targetModelId) ?: OfflineModelCatalog.bundledModel

        val caps = capabilityProvider(context)
        val safeCtx = (contextLength ?: caps.recommendedContextLength.coerceAtMost(targetSpec.defaultContextLength))
            .coerceIn(256, 4096)
        val safety = evaluateLoadSafety(targetSpec, safeCtx, caps)
        if (!safety.safe) {
            _lastError.value = safety.reason
            return@withContext Result.failure(IllegalStateException(safety.reason ?: "إعداد غير آمن للذاكرة"))
        }

        // Automatically extract and SHA-256 verify the bundled GGUF asset on first use (fixed 256 KB buffer, no heap spike)
        var ready = downloadManager.getReadyModelFile(targetModelId)
        if (ready == null) {
            val extractRes = downloadManager.ensureBundledModelReady(targetModelId)
            if (extractRes.isFailure) {
                val msg = extractRes.exceptionOrNull()?.message
                    ?: "تعذّر تجهيز النموذج المحلي المدمج داخل Siprex."
                _lastError.value = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }
            ready = downloadManager.getReadyModelFile(targetModelId)
        }
        if (ready == null) {
            val msg = "النموذج المحلي المدمج غير متاح على الجهاز حالياً — تبقى الخدمات السحابية متاحة عند توفر الإنترنت."
            _lastError.value = msg
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val (spec, file) = ready
        val header = GgufInspector.inspectHeader(file)
        if (!header.validMagic) {
            val msg = "ملف النموذج المدمج غير صالح: ${header.errorReason}"
            _lastError.value = msg
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val initRes = initializeEngine()
        if (initRes.isFailure) return@withContext Result.failure(initRes.exceptionOrNull()!!)

        // Release any previously loaded model cleanly before allocating a new context
        unloadModel()

        val memBefore = DeviceCapabilityInspector.readMemorySnapshot(context)
        val safeThreads = (threads ?: caps.recommendedThreads).coerceIn(1, 8)
        return@withContext try {
            val handle = nativeDriver.loadModel(file, safeCtx, safeThreads)
            val memAfter = DeviceCapabilityInspector.readMemorySnapshot(context)
            val availDelta = (memBefore.availableRamMb - memAfter.availableRamMb).coerceAtLeast(0L)
            val nativeDelta = (memAfter.nativeHeapAllocatedMb - memBefore.nativeHeapAllocatedMb).coerceAtLeast(0L)
            val measuredDelta = maxOf(availDelta, nativeDelta)
            if (handle == 0L) {
                val msg = nativeDriver.getLastError().ifBlank { "فشل تحميل نموذج GGUF داخل الذاكرة" }
                _lastError.value = msg
                Result.failure(IllegalStateException(msg))
            } else {
                val info = LoadedLocalModelInfo(
                    modelId = spec.id,
                    displayName = spec.displayName,
                    filePath = file.absolutePath,
                    contextLength = safeCtx,
                    threads = safeThreads,
                    estimatedRamMb = safety.requiredRamMb,
                    nativeSummary = nativeDriver.getModelSummary(handle),
                    measuredRamDeltaMb = measuredDelta,
                    availableRamBeforeLoadMb = memBefore.availableRamMb,
                    availableRamAfterLoadMb = memAfter.availableRamMb,
                    compatibilityTier = caps.compatibilityTier
                )
                handleRef.set(handle)
                _loadedModel.value = info
                _lastError.value = null
                Result.success(info)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "خطأ غير متوقع أثناء تحميل النموذج"
            _lastError.value = msg
            Result.failure(e)
        }
    }

    fun unloadModel() {
        val oldHandle = handleRef.getAndSet(0L)
        if (oldHandle != 0L) {
            runCatching { nativeDriver.requestStop(oldHandle) }
            runCatching { nativeDriver.freeModel(oldHandle) }
        }
        isGeneratingRef.set(false)
        _isGenerating.value = false
        _loadedModel.value = null
    }

    fun stopGeneration() {
        val handle = handleRef.get()
        if (handle != 0L) {
            runCatching { nativeDriver.requestStop(handle) }
        }
    }

    private val memoryCallback = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() {
            handleLowMemory()
        }
        override fun onTrimMemory(level: Int) {
            handleTrimMemory(level)
        }
    }
    private val memoryCallbackRegistered = AtomicBoolean(false)

    fun registerMemoryCallbacks() {
        if (memoryCallbackRegistered.compareAndSet(false, true)) {
            runCatching { context.applicationContext.registerComponentCallbacks(memoryCallback) }
        }
    }

    fun unregisterMemoryCallbacks() {
        if (memoryCallbackRegistered.compareAndSet(true, false)) {
            runCatching { context.applicationContext.unregisterComponentCallbacks(memoryCallback) }
        }
    }

    @Suppress("DEPRECATION")
    fun handleTrimMemory(level: Int): Boolean {
        val critical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_MODERATE
        val hiddenAndIdle = (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) && !isGeneratingRef.get()
        if ((critical || hiddenAndIdle) && handleRef.get() != 0L) {
            unloadModel()
            _lastError.value = if (critical) {
                "تم تفريغ ذاكرة النموذج المحلي تلقائياً لحماية الجهاز من نقص الذاكرة."
            } else {
                "تم تفريغ النموذج المحلي مؤقتاً أثناء وجود التطبيق في الخلفية لتوفير الذاكرة."
            }
            return true
        }
        return false
    }

    fun handleLowMemory(): Boolean {
        if (handleRef.get() != 0L) {
            unloadModel()
            _lastError.value = "الذاكرة منخفضة جداً — تم تفريغ النموذج المحلي لحماية التطبيق من الإغلاق."
            return true
        }
        return false
    }

    fun release() {
        unregisterMemoryCallbacks()
        unloadModel()
    }

    fun streamChat(
        userPrompt: String,
        systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
        maxTokens: Int = 512,
        temperature: Float = 0.2f
    ): Flow<String> = callbackFlow {
        val caps = capabilityProvider(context)
        if (caps.thermalLevel == DeviceThermalLevel.CRITICAL) {
            val msg = "درجة حرارة الجهاز حرجة حالياً — تم إيقاف التوليد المحلي مؤقتاً لحماية المعالج."
            _lastError.value = msg
            close(IllegalStateException(msg))
            return@callbackFlow
        }
        val handle = handleRef.get()
        if (handle == 0L) {
            close(IllegalStateException("لا يوجد نموذج محلي محمّل حالياً. اضغط 'تحميل النموذج المدمج' أولاً."))
            return@callbackFlow
        }
        if (!isGeneratingRef.compareAndSet(false, true)) {
            close(IllegalStateException("توجد عملية توليد جارية بالفعل. أوقفها أولاً أو انتظر اكتمالها."))
            return@callbackFlow
        }
        _isGenerating.value = true
        _lastError.value = null
        val cancelled = AtomicBoolean(false)

        val workerJob = launch(Dispatchers.IO) {
            try {
                val sanitizer = StreamingOutputSanitizer()
                nativeDriver.generateStream(
                    handle = handle,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxTokens = maxTokens.coerceIn(16, 1024),
                    temperature = temperature.coerceIn(0f, 1.5f),
                    topP = 0.9f,
                    topK = 40,
                    callback = object : TokenStreamCallback {
                        override fun onToken(piece: String): Boolean {
                            if (cancelled.get()) return false
                            val clean = sanitizer.push(piece)
                            if (clean.isEmpty()) return true
                            val sent = trySend(clean)
                            return sent.isSuccess
                        }
                    }
                )
                if (!cancelled.get()) {
                    val tail = sanitizer.flush()
                    if (tail.isNotEmpty()) {
                        trySend(tail)
                    }
                }
                val err = nativeDriver.getLastError()
                if (!cancelled.get() && err.isNotBlank() && err.contains("failed", ignoreCase = true)) {
                    _lastError.value = err
                }
                close()
            } catch (e: CancellationException) {
                cancelled.set(true)
                nativeDriver.requestStop(handle)
                close(e)
            } catch (e: Exception) {
                _lastError.value = e.message
                close(e)
            } finally {
                isGeneratingRef.set(false)
                _isGenerating.value = false
            }
        }

        awaitClose {
            cancelled.set(true)
            nativeDriver.requestStop(handle)
            workerJob.cancel()
        }
    }.flowOn(Dispatchers.IO)

    fun inspectEngineMode(): Triple<OfflineEngineMode, OfflineGgufModelSpec?, File?> {
        if (!nativeDriver.isNativeAvailable()) {
            val ready = downloadManager.getReadyModelFile()
            return Triple(OfflineEngineMode.NATIVE_LIBRARY_MISSING, ready?.first, ready?.second)
        }
        val currentLoaded = _loadedModel.value
        if (handleRef.get() != 0L && currentLoaded != null) {
            val spec = OfflineModelCatalog.findById(currentLoaded.modelId)
            return Triple(OfflineEngineMode.NATIVE_MODEL_LOADED, spec, File(currentLoaded.filePath))
        }
        val ready = downloadManager.getReadyModelFile()
        if (ready != null) {
            val (spec, file) = ready
            val header = GgufInspector.inspectHeader(file)
            if (header.validMagic) {
                return Triple(OfflineEngineMode.NATIVE_READY_UNLOADED, spec, file)
            }
        }
        val bundled = OfflineModelCatalog.bundledModel
        if (downloadManager.isBundledAssetPresent(bundled)) {
            return Triple(OfflineEngineMode.NATIVE_READY_UNLOADED, bundled, null)
        }
        return Triple(OfflineEngineMode.UNAVAILABLE_NO_MODEL, null, null)
    }

    override suspend fun getAvailableModels(forceRefresh: Boolean): List<ModelMetadata> {
        val caps = capabilityProvider(context)
        return downloadManager.states.value.values.map { item ->
            val ready = (
                item.status == OfflineDownloadStatus.READY ||
                    item.status == OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
                ) && nativeDriver.isNativeAvailable()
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
                contextLength = caps.recommendedContextLength.coerceAtMost(item.spec.defaultContextLength),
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

    override suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory> =
        getAvailableModels().firstOrNull { it.id == modelId }?.capabilities ?: emptyList()

    override suspend fun getModelPricing(modelId: String): ModelPricingInfo = ModelPricingInfo(
        promptUsdPerToken = 0.0,
        completionUsdPerToken = 0.0,
        requestUsd = 0.0,
        imageUsd = 0.0,
        audioUsd = 0.0,
        isVerifiedFree = true
    )

    override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult {
        if (!nativeDriver.isNativeAvailable()) {
            return FreeEligibilityResult(false, "NATIVE_LIBRARY_MISSING", "مكتبة llama.cpp الأصلية غير متاحة")
        }
        if (!model.available) {
            return FreeEligibilityResult(false, "OFFLINE_MODEL_NOT_DOWNLOADED", "يجب تنزيل نموذج GGUF أولاً")
        }
        if (task.requiresImage) {
            return FreeEligibilityResult(false, "MODALITY_UNSUPPORTED", "الوضع المحلي النصي يحتاج لاستخراج النص أولاً")
        }
        return FreeEligibilityResult(true, "VERIFIED_LOCAL_FREE", "تشغيل محلي مجاني بالكامل عبر llama.cpp")
    }

    override suspend fun getProviderStatus(): ProviderRuntimeStatus {
        val (mode, spec, _) = inspectEngineMode()
        val caps = capabilityProvider(context)
        return ProviderRuntimeStatus(
            providerId = providerId,
            configured = mode == OfflineEngineMode.NATIVE_MODEL_LOADED || mode == OfflineEngineMode.NATIVE_READY_UNLOADED,
            enabled = true,
            healthy = mode == OfflineEngineMode.NATIVE_MODEL_LOADED || mode == OfflineEngineMode.NATIVE_READY_UNLOADED,
            verifiedFreeModelsCount = if (spec != null && nativeDriver.isNativeAvailable()) 1 else 0,
            statusMessage = when (mode) {
                OfflineEngineMode.NATIVE_MODEL_LOADED ->
                    "محمّل في الذاكرة (${spec?.displayName}) • ${_loadedModel.value?.threads ?: caps.recommendedThreads} threads • ctx=${_loadedModel.value?.contextLength ?: caps.recommendedContextLength}"
                OfflineEngineMode.NATIVE_READY_UNLOADED ->
                    "النموذج المدمج جاهز (${spec?.displayName}) — يُجهّز تلقائياً عند التحميل أو أول سؤال محلي"
                OfflineEngineMode.UNAVAILABLE_NO_MODEL ->
                    "ملف النموذج المحلي المدمج غير متاح في هذه الحزمة"
                OfflineEngineMode.NATIVE_LIBRARY_MISSING ->
                    "المكتبة الأصلية libsiprex_llama.so غير متاحة على هذه المعمارية (يتطلب arm64-v8a)"
            }
        )
    }

    override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse =
        withContext(Dispatchers.IO) {
            if (!nativeDriver.isNativeAvailable()) {
                return@withContext ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = request.modelId,
                    error = AiProviderError.BackendNotConfigured("المكتبة الأصلية libsiprex_llama.so غير متاحة على هذه المعمارية")
                )
            }

            val capsNow = capabilityProvider(context)
            if (capsNow.thermalLevel == DeviceThermalLevel.CRITICAL) {
                val msg = "درجة حرارة الجهاز حرجة حالياً — تم إيقاف التوليد المحلي لحماية الجهاز."
                _lastError.value = msg
                return@withContext ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = request.modelId,
                    error = AiProviderError.UnknownError(msg)
                )
            }

            // Lazily load the requested (or default ready) GGUF model if not already loaded
            var loaded = _loadedModel.value
            if (handleRef.get() == 0L || (request.modelId.isNotBlank() && loaded?.modelId != request.modelId)) {
                val loadRes = loadModel(modelId = request.modelId.takeIf { it.isNotBlank() })
                if (loadRes.isFailure) {
                    return@withContext ProviderCompletionResponse(
                        ok = false,
                        providerId = providerId,
                        modelId = request.modelId,
                        error = AiProviderError.UnknownError(loadRes.exceptionOrNull()?.message ?: "تعذّر تحميل النموذج المحلي")
                    )
                }
                loaded = loadRes.getOrNull()
            }

            val handle = handleRef.get()
            if (handle == 0L || loaded == null) {
                return@withContext ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = request.modelId,
                    error = AiProviderError.UnknownError("لم يتم تهيئة جلسة llama.cpp بنجاح")
                )
            }

            val systemPrompt = request.messages
                .filter { it.role.equals("system", ignoreCase = true) }
                .joinToString("\n") { it.content }
                .ifBlank { DEFAULT_SYSTEM_PROMPT }
            val userPrompt = request.messages
                .filterNot { it.role.equals("system", ignoreCase = true) }
                .joinToString("\n\n") { it.content }

            if (!isGeneratingRef.compareAndSet(false, true)) {
                return@withContext ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = loaded.modelId,
                    error = AiProviderError.UnknownError("عملية توليد محلية أخرى قيد التنفيذ")
                )
            }
            _isGenerating.value = true
            val startedNs = System.nanoTime()
            return@withContext try {
                val rawOutput = nativeDriver.generateStream(
                    handle = handle,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxTokens = request.maxTokens.coerceIn(16, 1024),
                    temperature = request.temperature.toFloat().coerceIn(0f, 1.5f),
                    topP = 0.9f,
                    topK = 40,
                    callback = null
                )
                val output = OfflineOutputSanitizer.sanitize(rawOutput)
                val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                if (output.isBlank()) {
                    val nativeErr = nativeDriver.getLastError()
                    ProviderCompletionResponse(
                        ok = false,
                        providerId = providerId,
                        modelId = loaded.modelId,
                        error = AiProviderError.UnknownError(
                            nativeErr.ifBlank { "لم يولّد النموذج المحلي أي نص" }
                        )
                    )
                } else {
                    ProviderCompletionResponse(
                        ok = true,
                        providerId = providerId,
                        modelId = loaded.modelId,
                        content = output,
                        latencyMs = latencyMs,
                        usage = OpenRouterUsage(costUsd = 0.0),
                        priceVerifiedZero = true,
                        executionDisclosure = CodeExecutionDisclosure(
                            generated = true,
                            reviewed = false,
                            staticallyAnalyzed = false,
                            compiled = false,
                            executed = false,
                            disclosureMessage = "تم التوليد محلياً عبر llama.cpp ${OfflineModelCatalog.LLAMA_CPP_TAG} (${loaded.displayName}) بدون إنترنت — لم يتم ترجمة أو تنفيذ الكود."
                        )
                    )
                }
            } catch (e: CancellationException) {
                nativeDriver.requestStop(handle)
                throw e
            } catch (e: Exception) {
                ProviderCompletionResponse(
                    ok = false,
                    providerId = providerId,
                    modelId = loaded.modelId,
                    error = AiProviderError.UnknownError(e.message ?: "Local GGUF inference failed")
                )
            } finally {
                isGeneratingRef.set(false)
                _isGenerating.value = false
            }
        }

    companion object {
        // Neutral wording prevents quantized 0.6B models from answering English prompts in Arabic.
        const val DEFAULT_SYSTEM_PROMPT =
            "You are a concise, helpful programming assistant. Reply in the same language as the user."
    }
}

/**
 * Strips leaked Qwen3 thinking/special tags and duplicate trailing empty code fences observed
 * during real host evaluation of qwen3-0.6b-ud-iq3_xxs.gguf.
 */
object OfflineOutputSanitizer {
    private val THINK_BLOCK_REGEX = Regex("(?s)<think>.*?</think>")
    private val UNCLOSED_THINK_REGEX = Regex("(?s)<think>.*$")
    private val SPECIAL_TOKEN_REGEX = Regex("</?think>|<\\|im_end\\|>|<\\|im_start\\|>|<\\|endoftext\\|>")
    private val TRAILING_DUPLICATE_FENCE_REGEX = Regex("(?m)(```)\\s*\\n```\\s*$")

    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return ""
        var cleaned = THINK_BLOCK_REGEX.replace(raw, "")
        cleaned = UNCLOSED_THINK_REGEX.replace(cleaned, "")
        val strayCloseIdx = cleaned.lastIndexOf("</think>")
        if (strayCloseIdx >= 0) {
            val after = cleaned.substring(strayCloseIdx + "</think>".length)
            cleaned = if (after.isNotBlank()) after else cleaned.substring(0, strayCloseIdx)
        }
        cleaned = SPECIAL_TOKEN_REGEX.replace(cleaned, "")
        cleaned = TRAILING_DUPLICATE_FENCE_REGEX.replace(cleaned.trimEnd(), "$1")
        return cleaned.trim()
    }
}

/**
 * Incremental streaming filter that suppresses `<think>...</think>` blocks and stray control
 * markers across token chunk boundaries while preserving Arabic/English text and code.
 */
class StreamingOutputSanitizer {
    private val buffer = StringBuilder()
    private var inThinkBlock = false
    private var emittedAny = false

    fun push(chunk: String): String {
        if (chunk.isEmpty()) return ""
        buffer.append(chunk)
        val out = StringBuilder()

        while (buffer.isNotEmpty()) {
            if (inThinkBlock) {
                val endIdx = buffer.indexOf(CLOSE_THINK)
                if (endIdx >= 0) {
                    buffer.delete(0, endIdx + CLOSE_THINK.length)
                    inThinkBlock = false
                } else {
                    // Keep only enough tail chars to match a split </think> tag
                    val keep = (CLOSE_THINK.length - 1).coerceAtMost(buffer.length)
                    buffer.delete(0, buffer.length - keep)
                    break
                }
            } else {
                val openIdx = buffer.indexOf(OPEN_THINK)
                val nextMarker = findEarliestControlMarker(buffer)

                if (openIdx >= 0 && (nextMarker == null || openIdx <= nextMarker.first)) {
                    out.append(buffer, 0, openIdx)
                    buffer.delete(0, openIdx + OPEN_THINK.length)
                    inThinkBlock = true
                    continue
                }
                if (nextMarker != null) {
                    out.append(buffer, 0, nextMarker.first)
                    buffer.delete(0, nextMarker.first + nextMarker.second.length)
                    continue
                }

                // Hold back a potential partial tag prefix at the end of the chunk
                val holdBack = partialTagSuffixLength(buffer)
                val emitEnd = buffer.length - holdBack
                if (emitEnd > 0) {
                    out.append(buffer, 0, emitEnd)
                    buffer.delete(0, emitEnd)
                }
                break
            }
        }

        val result = out.toString()
        if (!emittedAny) {
            val trimmed = result.trimStart()
            if (trimmed.isNotEmpty()) {
                emittedAny = true
                return trimmed
            }
            return ""
        }
        return result
    }

    fun flush(): String {
        if (inThinkBlock) {
            buffer.clear()
            return ""
        }
        val remaining = OfflineOutputSanitizer.sanitize(buffer.toString())
        buffer.clear()
        if (remaining.isEmpty()) return ""
        return if (!emittedAny) {
            emittedAny = true
            remaining
        } else {
            remaining
        }
    }

    private fun findEarliestControlMarker(sb: CharSequence): Pair<Int, String>? {
        var bestIdx = Int.MAX_VALUE
        var bestMarker: String? = null
        for (marker in CONTROL_MARKERS) {
            val idx = sb.indexOf(marker)
            if (idx in 0 until bestIdx) {
                bestIdx = idx
                bestMarker = marker
            }
        }
        return if (bestMarker != null) bestIdx to bestMarker else null
    }

    private fun partialTagSuffixLength(sb: CharSequence): Int {
        var maxMatch = 0
        for (tag in ALL_TAGS) {
            val limit = (tag.length - 1).coerceAtMost(sb.length)
            for (len in limit downTo 1) {
                var match = true
                val start = sb.length - len
                for (i in 0 until len) {
                    if (sb[start + i] != tag[i]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    if (len > maxMatch) maxMatch = len
                    break
                }
            }
        }
        return maxMatch
    }

    private companion object {
        const val OPEN_THINK = "<think>"
        const val CLOSE_THINK = "</think>"
        val CONTROL_MARKERS = listOf(CLOSE_THINK, "<|im_end|>", "<|im_start|>", "<|endoftext|>")
        val ALL_TAGS = listOf(OPEN_THINK) + CONTROL_MARKERS
    }
}
