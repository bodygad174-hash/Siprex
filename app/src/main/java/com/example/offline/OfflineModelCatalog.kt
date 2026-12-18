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
    val supportedLanguagesSummary: String
)

object OfflineModelCatalog {
    const val QWEN_1_5B_ID = "qwen2.5-coder-1.5b-instruct-q4_k_m"
    const val QWEN_3B_ID = "qwen2.5-coder-3b-instruct-q4_k_m"

    val models: List<OfflineGgufModelSpec> = listOf(
        OfflineGgufModelSpec(
            id = QWEN_1_5B_ID,
            displayName = "Qwen 2.5 Coder 1.5B (Q4_K_M)",
            family = "Qwen2.5-Coder",
            quantization = "Q4_K_M",
            huggingFaceRepo = "Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF",
            fileName = "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            expectedSizeBytes = 1_117_320_736L,
            sha256 = "f530705d447660a4336c329981af164b471b60b974b1d808d57e8ec9fe23b239",
            license = "Apache-2.0",
            minRecommendedRamMb = 3_500L,
            minFreeDiskMb = 1_350L,
            defaultContextLength = 4096,
            supportedLanguagesSummary = "Python, C, C++, C#, Java, Kotlin, JS, TS, SQL, Bash, Go, Rust, 22+ languages"
        ),
        OfflineGgufModelSpec(
            id = QWEN_3B_ID,
            displayName = "Qwen 2.5 Coder 3B (Q4_K_M)",
            family = "Qwen2.5-Coder",
            quantization = "Q4_K_M",
            huggingFaceRepo = "Qwen/Qwen2.5-Coder-3B-Instruct-GGUF",
            fileName = "qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-Coder-3B-Instruct-GGUF/resolve/main/qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            expectedSizeBytes = 2_104_920_000L,
            sha256 = "724fb256bec1ff062b2f65e4569e871ad2e95ab2a3989723d1769c54294730b7",
            license = "qwen-research",
            minRecommendedRamMb = 5_500L,
            minFreeDiskMb = 2_450L,
            defaultContextLength = 4096,
            supportedLanguagesSummary = "Higher reasoning & complex multi-step code generation (6GB+ RAM recommended)"
        )
    )

    fun findById(id: String): OfflineGgufModelSpec? = models.firstOrNull { it.id == id }
}
