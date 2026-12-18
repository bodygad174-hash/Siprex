package com.example.ai

enum class CapabilityCategory(val arabicLabel: String) {
    GENERAL_CHAT("محادثة عامة"),
    REASONING("استدلال ومنطق"),
    CODING("برمجة عامة"),
    CODE_DEBUGGING("تصحيح الأخطاء"),
    CODE_GENERATION("توليد الكود"),
    MATHEMATICS("رياضيات"),
    IMAGE_UNDERSTANDING("فهم الصور"),
    OCR_AND_VISION("قراءة النصوص والصور"),
    TOOL_CALLING("استدعاء الأدوات"),
    STRUCTURED_OUTPUT("مخرجات JSON منظمة"),
    SHORT_ANSWERS("إجابات قصيرة سريعة"),
    LONG_EXPLANATIONS("سياق طويل وشرح"),
    MULTILINGUAL("متعدد اللغات / العربية"),
    DOCUMENT_ANALYSIS("تحليل المستندات"),
    MULTIMODAL("متعدد الوسائط");

    companion object {
        fun fromBackendName(raw: String): CapabilityCategory {
            return when (raw.trim().uppercase()) {
                "GENERAL_CHAT" -> GENERAL_CHAT
                "REASONING" -> REASONING
                "CODING" -> CODING
                "CODE_DEBUGGING" -> CODE_DEBUGGING
                "CODE_GENERATION" -> CODE_GENERATION
                "MATHEMATICS" -> MATHEMATICS
                "IMAGE_UNDERSTANDING" -> IMAGE_UNDERSTANDING
                "OCR_AND_VISION", "OCR_EXTRACTION" -> OCR_AND_VISION
                "TOOL_CALLING" -> TOOL_CALLING
                "STRUCTURED_OUTPUT" -> STRUCTURED_OUTPUT
                "SHORT_ANSWERS", "FAST_SHORT_ANSWERS" -> SHORT_ANSWERS
                "LONG_EXPLANATIONS", "DOCUMENT_LONG_CONTEXT" -> LONG_EXPLANATIONS
                "MULTILINGUAL" -> MULTILINGUAL
                "DOCUMENT_ANALYSIS" -> DOCUMENT_ANALYSIS
                "MULTIMODAL" -> MULTIMODAL
                else -> GENERAL_CHAT
            }
        }
    }
}

enum class AiOperationMode(val key: String, val arabicLabel: String) {
    AUTO_CLOUD_THEN_OFFLINE("auto", "تلقائي (سحابي مجاني ثم محلي)"),
    CLOUD_FREE_ONLY("cloud_only", "سحابي مجاني فقط"),
    OFFLINE_ONLY("offline_only", "محلي بدون إنترنت فقط");

    companion object {
        fun fromKey(raw: String?): AiOperationMode {
            return entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: AUTO_CLOUD_THEN_OFFLINE
        }
    }
}

enum class RoutingMode {
    ZERO_COST_SMART_SINGLE,
    LEGACY_PARALLEL
}

data class CodeExecutionDisclosure(
    val generated: Boolean,
    val reviewed: Boolean,
    val staticallyAnalyzed: Boolean,
    val compiled: Boolean = false,
    val executed: Boolean = false,
    val disclosureMessage: String = ""
)

data class TaskRequirements(
    val category: CapabilityCategory = CapabilityCategory.CODING,
    val requiresImage: Boolean = false,
    val requiresTools: Boolean = false,
    val requiresStructuredOutput: Boolean = false,
    val minContextTokens: Int = 4096
)

data class ModelPricingInfo(
    val promptUsdPerToken: Double? = null,
    val completionUsdPerToken: Double? = null,
    val requestUsd: Double? = null,
    val imageUsd: Double? = null,
    val audioUsd: Double? = null,
    val isVerifiedFree: Boolean = false
) {
    fun strictlyZero(): Boolean {
        val allZero = promptUsdPerToken == 0.0 &&
            completionUsdPerToken == 0.0 &&
            (requestUsd == null || requestUsd == 0.0) &&
            (imageUsd == null || imageUsd == 0.0) &&
            (audioUsd == null || audioUsd == 0.0)
        return isVerifiedFree && allZero
    }
}

data class ModelMetadata(
    val id: String,
    val name: String,
    val providerId: String,
    val description: String = "",
    val capabilities: List<CapabilityCategory> = emptyList(),
    val contextLength: Int = 4096,
    val maxCompletionTokens: Int = 1024,
    val inputModalities: List<String> = listOf("text"),
    val outputModalities: List<String> = listOf("text"),
    val supportsTools: Boolean = false,
    val supportsStructuredOutputs: Boolean = false,
    val supportsStreaming: Boolean = false,
    val available: Boolean = true,
    val priceVerifiedZero: Boolean = false,
    val lastVerifiedAt: Long? = null
)

data class FreeEligibilityResult(
    val eligible: Boolean,
    val reasonCode: String,
    val reason: String
)

data class ProviderRuntimeStatus(
    val providerId: String,
    val displayName: String = providerId,
    val configured: Boolean,
    val enabled: Boolean,
    val healthy: Boolean,
    val verifiedFreeModelsCount: Int = 0,
    val statusMessage: String = "",
    val lastCatalogRefreshAt: Long? = null,
    val lastPricingVerifiedAt: Long? = null,
    val suspendedUntilMs: Long = 0L
)

data class ProviderCompletionRequest(
    val modelId: String,
    val messages: List<OpenRouterMessage>,
    val maxTokens: Int = 1536,
    val temperature: Double = 0.1,
    val requiresImage: Boolean = false,
    val multimodalImageDataUrl: String? = null,
    val taskCategory: CapabilityCategory = CapabilityCategory.CODING,
    val idempotencyKey: String? = null
)

data class ProviderCompletionResponse(
    val ok: Boolean,
    val providerId: String,
    val modelId: String,
    val content: String = "",
    val latencyMs: Long = 0L,
    val usage: OpenRouterUsage = OpenRouterUsage(),
    val error: AiProviderError? = null,
    val priceVerifiedZero: Boolean = false,
    val executionDisclosure: CodeExecutionDisclosure? = null,
    val quotaSnapshot: QuotaStatusSnapshot? = null,
    val routingMode: String = ""
)

data class QuotaStatusSnapshot(
    val usedToday: Int = 0,
    val normalAllowance: Int = 20,
    val maxAllowance: Int = 50,
    val remainingNormalAllowance: Int = 20,
    val remainingMaxAllowance: Int = 50,
    val softWarningActive: Boolean = false,
    val hardBlocked: Boolean = false,
    val resetsAtUtcIso: String = "",
    val warningMessage: String? = null
)

data class CloudBackendStatusResponse(
    val ok: Boolean,
    val freeOnly: Boolean = true,
    val paidFallbackAllowed: Boolean = false,
    val billingEnabled: Boolean = false,
    val configured: Boolean = false,
    val quota: QuotaStatusSnapshot? = null,
    val providers: List<ProviderRuntimeStatus> = emptyList(),
    val errorMessage: String? = null
)

data class OwnerRecentError(
    val timestampMs: Long,
    val providerId: String,
    val errorCode: String,
    val message: String
)

data class OwnerDashboardSnapshot(
    val ok: Boolean,
    val freeOnly: Boolean = true,
    val paidFallbackAllowed: Boolean = false,
    val billingEnabled: Boolean = false,
    val normalDailyLimit: Int = 20,
    val maxDailyLimit: Int = 50,
    val globalDailyRequestCap: Int = 50_000,
    val utcDate: String = "",
    val globalRequestsToday: Int = 0,
    val globalSuccessesToday: Int = 0,
    val globalTokensToday: Long = 0L,
    val requestsByProvider: Map<String, Int> = emptyMap(),
    val providers: List<ProviderRuntimeStatus> = emptyList(),
    val verifiedFreeModels: List<ModelMetadata> = emptyList(),
    val recentErrors: List<OwnerRecentError> = emptyList(),
    val errorMessage: String? = null
)

interface SiprexAIProvider {
    val providerId: String
    val displayName: String

    suspend fun getAvailableModels(forceRefresh: Boolean = false): List<ModelMetadata>
    suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory>
    suspend fun getModelPricing(modelId: String): ModelPricingInfo
    fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult
    suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse
    suspend fun getProviderStatus(): ProviderRuntimeStatus
}
