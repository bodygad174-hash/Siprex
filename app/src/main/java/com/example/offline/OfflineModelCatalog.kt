package com.example.offline

data class OfflineGgufModelSpec(
    val id: String,
    val displayName: String,
    val family: String,
    val quantization: String,
    val huggingFaceRepo: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val sha256: String,
    val license: String,
    val minRecommendedRamMb: Long,
    val minFreeDiskMb: Long,
    val defaultContextLength: Int,
    val supportedLanguagesSummary: String,
    val isBundled: Boolean = false,
    val assetPath: String? = null
) {
    /**
     * Conservative mobile RAM estimate: quantized model weights + KV cache + compute scratch buffer.
     */
    fun estimateRequiredRamMb(contextLength: Int): Long {
        val weightsMb = expectedSizeBytes / (1024L * 1024L)
        val kvPer1024CtxMb = when (id) {
            OfflineModelCatalog.BUNDLED_QWEN3_0_6B_ID -> 112L
            else -> 128L
        }
        val kvMb = ((contextLength.coerceAtLeast(256) + 1023) / 1024) * kvPer1024CtxMb
        val overheadMb = if (isBundled) 260L else 320L
        return weightsMb + kvMb + overheadMb
    }
}

object OfflineModelCatalog {
    const val BUNDLED_QWEN3_0_6B_ID = "qwen3-0.6b-ud-iq3_xxs"
    const val BUNDLED_MODEL_ID = BUNDLED_QWEN3_0_6B_ID
    const val BUNDLED_ASSET_PATH = "models/qwen3-0.6b-ud-iq3_xxs.gguf"

    // Exact pinned llama.cpp source revision compiled into libsiprex_llama.so
    const val LLAMA_CPP_TAG = "v1.2.0"
    const val LLAMA_CPP_COMMIT = "7b923e60af99239b876f33c192b736623ab573cf"

    // Verified directly from HuggingFace Hub API, ModelScope API, and local SHA-256 on 2026-12-18
    val bundledModel: OfflineGgufModelSpec = OfflineGgufModelSpec(
        id = BUNDLED_QWEN3_0_6B_ID,
        displayName = "Qwen3 0.6B (UD-IQ3_XXS)",
        family = "Qwen3",
        quantization = "UD-IQ3_XXS",
        huggingFaceRepo = "unsloth/Qwen3-0.6B-GGUF",
        fileName = "qwen3-0.6b-ud-iq3_xxs.gguf",
        downloadUrl = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-UD-IQ3_XXS.gguf",
        expectedSizeBytes = 282_088_128L,
        sha256 = "0ed6dab036349ba8198324c70002a15397e8bdeb06748eee5c631f872e1eaf2f",
        license = "Apache-2.0",
        minRecommendedRamMb = 1_800L,
        minFreeDiskMb = 400L,
        defaultContextLength = 1024,
        supportedLanguagesSummary = "مدمج داخل التطبيق • العربية والإنجليزية وأسئلة البرمجة الأساسية بدون تحميل إضافي",
        isBundled = true,
        assetPath = BUNDLED_ASSET_PATH
    )

    val models: List<OfflineGgufModelSpec> = listOf(bundledModel)

    fun findById(id: String): OfflineGgufModelSpec? = models.firstOrNull { it.id == id }
}
