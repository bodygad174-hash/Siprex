package com.example.ai

import com.google.firebase.ai.type.ThinkingLevel

/**
 * تصنيفات الأسئلة المدعومة في Siprex لتوجيه الطلب إلى النموذج الأنسب.
 */
enum class QuestionCategory {
    MATHEMATICS,
    ALGEBRA_GEOMETRY,
    PHYSICS,
    CHEMISTRY,
    BIOLOGY_SCIENCE,
    ARABIC_LANGUAGE,
    ENGLISH_LANGUAGE,
    THEORY,
    MULTIPLE_CHOICE,
    PROGRAMMING,
    CODE_DEBUGGING,
    SCREENSHOT_BASED,
    DIAGRAM_IMAGE,
    UNKNOWN;

    companion object {
        fun fromRaw(raw: String?): QuestionCategory {
            val normalized = raw?.trim()?.uppercase()?.replace('-', '_')?.replace(' ', '_') ?: return UNKNOWN
            return when (normalized) {
                "MATH", "MATHEMATICS", "رياضيات" -> MATHEMATICS
                "ALGEBRA", "GEOMETRY", "ALGEBRA_GEOMETRY", "جبر", "هندسة" -> ALGEBRA_GEOMETRY
                "PHYSICS", "فيزياء" -> PHYSICS
                "CHEMISTRY", "كيمياء" -> CHEMISTRY
                "BIOLOGY", "SCIENCE", "BIOLOGY_SCIENCE", "أحياء", "علوم" -> BIOLOGY_SCIENCE
                "ARABIC", "ARABIC_LANGUAGE", "عربي" -> ARABIC_LANGUAGE
                "ENGLISH", "ENGLISH_LANGUAGE", "إنجليزي" -> ENGLISH_LANGUAGE
                "THEORY", "GENERAL", "نظري" -> THEORY
                "MCQ", "MULTIPLE_CHOICE", "اختيار" -> MULTIPLE_CHOICE
                "PROGRAMMING", "CODE", "JS", "HTML", "CSS", "برمجة" -> PROGRAMMING
                "DEBUG", "CODE_DEBUGGING", "تصحيح" -> CODE_DEBUGGING
                "SCREENSHOT", "SCREENSHOT_BASED" -> SCREENSHOT_BASED
                "DIAGRAM", "IMAGE", "TABLE", "DIAGRAM_IMAGE" -> DIAGRAM_IMAGE
                else -> entries.firstOrNull { it.name == normalized } ?: UNKNOWN
            }
        }
    }
}

enum class ModelTier {
    LIGHTWEIGHT,
    PRIMARY_MULTIMODAL,
    ADVANCED_REASONING
}

data class ModelSpec(
    val modelId: String,
    val thinkingLevel: ThinkingLevel,
    val timeoutMs: Long,
    val maxOutputTokens: Int,
    val requiresBlazeBilling: Boolean = false
)

/**
 * إعدادات نماذج قابلة للتحديث بدون إعادة كتابة منطق التطبيق.
 * جميع المعرّفات الافتراضية مُتحقق منها في كتالوج Firebase AI Logic:
 * - gemini-3.5-flash-lite (دعم MINIMAL/LOW/MEDIUM/HIGH — بدون فوترة)
 * - gemini-4-hydrogen (دعم LOW/MEDIUM/HIGH فقط — بدون فوترة؛ MINIMAL يرمي HTTP 400)
 * - gemini-4-argon (أقوى نموذج استدلال متاح — يتطلب باقة Blaze، لذلك يبقى اختيارياً)
 * ملاحظة: gemini-4-neon غير مُتحقق منه في كتالوج Firebase AI Logic ولا يُستخدم كبديل صامت.
 */
data class ModelRouterConfig(
    val lightweightModelId: String = MODEL_FLASH_LITE,
    val primaryModelId: String = MODEL_HYDROGEN,
    val advancedReasoningModelId: String = MODEL_HYDROGEN,
    val enableBlazeReasoningModel: Boolean = false,
    val blazeReasoningModelId: String = MODEL_ARGON,
    val quickDetectTimeoutMs: Long = 10_000L,
    val quickDetectFallbackTimeoutMs: Long = 12_000L,
    val extractTimeoutMs: Long = 9_500L,
    val extractFallbackTimeoutMs: Long = 11_000L,
    val solvePrimaryTimeoutMs: Long = 12_000L,
    val solveFallbackTimeoutMs: Long = 15_000L,
    val solveAdvancedTimeoutMs: Long = 15_000L
) {
    fun resolvedAdvancedModelId(): String {
        return if (enableBlazeReasoningModel) blazeReasoningModelId else advancedReasoningModelId
    }

    companion object {
        const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
        const val MODEL_HYDROGEN = "gemini-4-hydrogen"
        const val MODEL_ARGON = "gemini-4-argon"

        val VERIFIED_FIREBASE_AI_MODELS: Set<String> = setOf(
            MODEL_FLASH_LITE,
            MODEL_HYDROGEN,
            MODEL_ARGON
        )
    }
}

data class RoutingDecision(
    val tier: ModelTier,
    val primary: ModelSpec,
    val fallback: ModelSpec,
    val reason: String,
    val shouldVerify: Boolean
)

/**
 * موجّه نماذج مركزي يختار النموذج الأنسب لكل مرحلة ولكل فئة سؤال
 * ضمن ميزانية زمنية مستهدفة (< 30 ثانية) مع عدم التضحية بالدقة.
 */
class ModelRouter(
    val config: ModelRouterConfig = ModelRouterConfig()
) {
    /**
     * التحقق من توافق ThinkingLevel مع النموذج لمنع خطأ HTTP 400 في وقت التشغيل.
     */
    fun safeThinkingLevel(modelId: String, requested: ThinkingLevel): ThinkingLevel {
        val requiresAtLeastLow = modelId == ModelRouterConfig.MODEL_HYDROGEN ||
            modelId == ModelRouterConfig.MODEL_ARGON ||
            modelId == "gemini-3.8-flash"
        return if (requiresAtLeastLow && requested == ThinkingLevel.MINIMAL) {
            ThinkingLevel.LOW
        } else {
            requested
        }
    }

    fun selectForQuickDetection(): RoutingDecision {
        return RoutingDecision(
            tier = ModelTier.LIGHTWEIGHT,
            primary = ModelSpec(
                modelId = config.lightweightModelId,
                thinkingLevel = safeThinkingLevel(config.lightweightModelId, ThinkingLevel.MINIMAL),
                timeoutMs = config.quickDetectTimeoutMs,
                maxOutputTokens = 1024
            ),
            fallback = ModelSpec(
                modelId = config.primaryModelId,
                thinkingLevel = safeThinkingLevel(config.primaryModelId, ThinkingLevel.LOW),
                timeoutMs = config.quickDetectFallbackTimeoutMs,
                maxOutputTokens = 1024
            ),
            reason = "fast_question_presence_check",
            shouldVerify = false
        )
    }

    /**
     * إرسال لقطة الشاشة مباشرة إلى النموذج متعدد الوسائط القوي لاستخراج النص والرموز والمخططات بدقة.
     */
    fun selectForExtraction(): RoutingDecision {
        return RoutingDecision(
            tier = ModelTier.PRIMARY_MULTIMODAL,
            primary = ModelSpec(
                modelId = config.primaryModelId,
                thinkingLevel = safeThinkingLevel(config.primaryModelId, ThinkingLevel.LOW),
                timeoutMs = config.extractTimeoutMs,
                maxOutputTokens = 2048
            ),
            fallback = ModelSpec(
                modelId = config.lightweightModelId,
                thinkingLevel = safeThinkingLevel(config.lightweightModelId, ThinkingLevel.MINIMAL),
                timeoutMs = config.extractFallbackTimeoutMs,
                maxOutputTokens = 2048
            ),
            reason = "direct_multimodal_extraction",
            shouldVerify = false
        )
    }

    fun selectForSolving(
        category: QuestionCategory,
        isMultiStep: Boolean = false,
        hasDiagramOrTable: Boolean = false,
        previousVerificationFailed: Boolean = false
    ): RoutingDecision {
        val isComplexStem = category in COMPLEX_CATEGORIES && (isMultiStep || hasDiagramOrTable)
        val escalateNow = previousVerificationFailed ||
            category == QuestionCategory.CODE_DEBUGGING ||
            isComplexStem

        val needsVerification = category in VERIFICATION_PRIORITY_CATEGORIES ||
            isMultiStep ||
            hasDiagramOrTable

        return if (escalateNow) {
            val advancedId = config.resolvedAdvancedModelId()
            RoutingDecision(
                tier = ModelTier.ADVANCED_REASONING,
                primary = ModelSpec(
                    modelId = advancedId,
                    thinkingLevel = safeThinkingLevel(advancedId, ThinkingLevel.MEDIUM),
                    timeoutMs = config.solveAdvancedTimeoutMs,
                    maxOutputTokens = 4096,
                    requiresBlazeBilling = advancedId == ModelRouterConfig.MODEL_ARGON
                ),
                fallback = ModelSpec(
                    modelId = config.primaryModelId,
                    thinkingLevel = safeThinkingLevel(config.primaryModelId, ThinkingLevel.LOW),
                    timeoutMs = config.solvePrimaryTimeoutMs,
                    maxOutputTokens = 4096
                ),
                reason = if (previousVerificationFailed) "verification_retry_escalation" else "complex_reasoning_category",
                shouldVerify = true
            )
        } else {
            RoutingDecision(
                tier = ModelTier.PRIMARY_MULTIMODAL,
                primary = ModelSpec(
                    modelId = config.primaryModelId,
                    thinkingLevel = safeThinkingLevel(config.primaryModelId, ThinkingLevel.LOW),
                    timeoutMs = config.solvePrimaryTimeoutMs,
                    maxOutputTokens = 4096
                ),
                fallback = ModelSpec(
                    modelId = config.lightweightModelId,
                    thinkingLevel = safeThinkingLevel(config.lightweightModelId, ThinkingLevel.LOW),
                    timeoutMs = config.solveFallbackTimeoutMs,
                    maxOutputTokens = 4096
                ),
                reason = "primary_fast_accurate_solve",
                shouldVerify = needsVerification
            )
        }
    }

    /**
     * قرار تصعيد حتمي لا يعتمد على رقم ثقة عشوائي من النموذج.
     */
    fun shouldEscalate(
        result: ScreenScanResult,
        category: QuestionCategory,
        hasUncertainInfo: Boolean = false
    ): Boolean {
        if (result.escalated) return false
        if (result.answers.isEmpty()) return true
        if (hasUncertainInfo || result.hasUncertainInfo) return true
        if (result.isCurrentQuestionAnswered && result.userAnswerCheck == UserAnswerCheck.UNKNOWN) return true
        if (category == QuestionCategory.CODE_DEBUGGING && result.answers.any { it.shortText.isBlank() }) return true
        return false
    }

    companion object {
        private val COMPLEX_CATEGORIES = setOf(
            QuestionCategory.MATHEMATICS,
            QuestionCategory.ALGEBRA_GEOMETRY,
            QuestionCategory.PHYSICS,
            QuestionCategory.CHEMISTRY,
            QuestionCategory.PROGRAMMING,
            QuestionCategory.CODE_DEBUGGING
        )

        private val VERIFICATION_PRIORITY_CATEGORIES = setOf(
            QuestionCategory.MATHEMATICS,
            QuestionCategory.ALGEBRA_GEOMETRY,
            QuestionCategory.PHYSICS,
            QuestionCategory.CHEMISTRY,
            QuestionCategory.PROGRAMMING,
            QuestionCategory.CODE_DEBUGGING
        )
    }
}
