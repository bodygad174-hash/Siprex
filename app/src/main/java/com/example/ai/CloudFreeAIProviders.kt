package com.example.ai

/**
 * محوّلات المزوّدين السحابيين المجانيين (تمر عبر الخادم الخلفي الآمن فقط بدون مفاتيح في التطبيق):
 * - GeminiFreeProviderAdapter
 * - OpenRouterDynamicFreeProviderAdapter
 * - FutureFreeProviderAdapter (معطّل حتى يتم التحقق من مجانيته 100%)
 */
class GeminiFreeProviderAdapter(
    private val backendClient: SiprexBackendClient
) : SiprexAIProvider {
    override val providerId: String = "gemini"
    override val displayName: String = "Google Gemini (الطبقة المجانية)"

    private var cachedModels: List<ModelMetadata> = emptyList()

    override suspend fun getAvailableModels(forceRefresh: Boolean): List<ModelMetadata> {
        if (!forceRefresh && cachedModels.isNotEmpty()) return cachedModels
        val models = backendClient.fetchVerifiedFreeModels(forceRefresh).filter { it.providerId == providerId }
        cachedModels = models
        return models
    }

    override suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory> =
        getAvailableModels().firstOrNull { it.id == modelId }?.capabilities ?: emptyList()

    override suspend fun getModelPricing(modelId: String): ModelPricingInfo {
        val verified = getAvailableModels().any { it.id == modelId && it.priceVerifiedZero }
        return if (verified) {
            ModelPricingInfo(0.0, 0.0, 0.0, 0.0, 0.0, isVerifiedFree = true)
        } else {
            ModelPricingInfo(isVerifiedFree = false)
        }
    }

    override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult {
        if (!model.priceVerifiedZero) {
            return FreeEligibilityResult(false, "MODEL_PRICE_UNVERIFIED", "لم يتم التحقق من مجانية النموذج ($0)")
        }
        if (task.requiresImage && "image" !in model.inputModalities) {
            return FreeEligibilityResult(false, "MODALITY_UNSUPPORTED", "النموذج لا يدعم الصور")
        }
        return FreeEligibilityResult(true, "VERIFIED_FREE_ZERO_COST", "نموذج مجاني موثّق $0")
    }

    override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse =
        backendClient.solveViaCloud(request)

    override suspend fun getProviderStatus(): ProviderRuntimeStatus {
        val status = backendClient.fetchStatus()
        return status.providers.firstOrNull { it.providerId == providerId }
            ?: ProviderRuntimeStatus(
                providerId = providerId,
                displayName = displayName,
                configured = backendClient.isConfigured(),
                enabled = true,
                healthy = false,
                statusMessage = status.errorMessage ?: "غير متصل بالخادم الخلفي"
            )
    }
}

class OpenRouterDynamicFreeProviderAdapter(
    private val backendClient: SiprexBackendClient
) : SiprexAIProvider {
    override val providerId: String = "openrouter"
    override val displayName: String = "OpenRouter (النماذج المجانية المُكتشفة)"

    private var cachedModels: List<ModelMetadata> = emptyList()

    override suspend fun getAvailableModels(forceRefresh: Boolean): List<ModelMetadata> {
        if (!forceRefresh && cachedModels.isNotEmpty()) return cachedModels
        val models = backendClient.fetchVerifiedFreeModels(forceRefresh).filter { it.providerId == providerId }
        cachedModels = models
        return models
    }

    override suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory> =
        getAvailableModels().firstOrNull { it.id == modelId }?.capabilities ?: emptyList()

    override suspend fun getModelPricing(modelId: String): ModelPricingInfo {
        val verified = getAvailableModels().any { it.id == modelId && it.priceVerifiedZero }
        return if (verified) {
            ModelPricingInfo(0.0, 0.0, 0.0, 0.0, 0.0, isVerifiedFree = true)
        } else {
            ModelPricingInfo(isVerifiedFree = false)
        }
    }

    override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult {
        if (!model.priceVerifiedZero) {
            return FreeEligibilityResult(false, "MODEL_PRICE_UNVERIFIED", "التسعير غير مؤكد أنه $0")
        }
        if (task.requiresImage && "image" !in model.inputModalities) {
            return FreeEligibilityResult(false, "MODALITY_UNSUPPORTED", "النموذج لا يدعم إدخال الصور")
        }
        return FreeEligibilityResult(true, "VERIFIED_FREE_ZERO_COST", "مجاني 100% وفق فحص الأسعار الحي")
    }

    override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse =
        backendClient.solveViaCloud(request)

    override suspend fun getProviderStatus(): ProviderRuntimeStatus {
        val status = backendClient.fetchStatus()
        return status.providers.firstOrNull { it.providerId == providerId }
            ?: ProviderRuntimeStatus(
                providerId = providerId,
                displayName = displayName,
                configured = backendClient.isConfigured(),
                enabled = true,
                healthy = false,
                statusMessage = status.errorMessage ?: "بانتظار فحص الخادم الخلفي"
            )
    }
}

class FutureFreeProviderAdapter : SiprexAIProvider {
    override val providerId: String = "future_free_provider"
    override val displayName: String = "مزوّد مجاني إضافي (قيد التجهيز)"

    override suspend fun getAvailableModels(forceRefresh: Boolean): List<ModelMetadata> = emptyList()
    override suspend fun getModelCapabilities(modelId: String): List<CapabilityCategory> = emptyList()
    override suspend fun getModelPricing(modelId: String): ModelPricingInfo = ModelPricingInfo(isVerifiedFree = false)

    override fun validateFreeEligibility(model: ModelMetadata, task: TaskRequirements): FreeEligibilityResult =
        FreeEligibilityResult(false, "PROVIDER_NOT_CONFIGURED", "غير مُعدّ ولا يُفعّل إلا بعد إثبات مجانيته")

    override suspend fun generateResponse(request: ProviderCompletionRequest): ProviderCompletionResponse =
        ProviderCompletionResponse(
            ok = false,
            providerId = providerId,
            modelId = request.modelId,
            error = AiProviderError.BackendNotConfigured("Future free provider is disabled until verified $0")
        )

    override suspend fun getProviderStatus(): ProviderRuntimeStatus = ProviderRuntimeStatus(
        providerId = providerId,
        displayName = displayName,
        configured = false,
        enabled = false,
        healthy = false,
        verifiedFreeModelsCount = 0,
        statusMessage = "معطّل افتراضياً حتى إثبات المجانية 100%"
    )
}
