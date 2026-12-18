package com.example.ai

import android.graphics.Bitmap
import java.util.Locale

/**
 * واجهة اختيارية لدعم مستخرج OCR إضافي عند الحاجة بالتوازي مع القراءة متعددة الوسائط.
 */
interface OcrTextExtractor {
    suspend fun extractText(bitmap: Bitmap): String
}

data class CompletenessEvaluation(
    val isComplete: Boolean,
    val missingReasons: List<String>,
    val userPromptArabic: String?
)

data class AssembledQuestionResult(
    val detection: QuestionDetectionResult,
    val isContinuationOfPrevious: Boolean,
    val completeness: CompletenessEvaluation
)

/**
 * معالج بصري خفيف الخصوصية-أولاً:
 * - يقص أشرطة النظام العلوية والسفلية قبل الإرسال لتقليل بيانات الشاشة غير الضرورية.
 * - لا يحفظ أي لقطات شاشة على وحدة التخزين مطلقاً.
 */
object ScreenImagePreprocessor {
    fun cropContentViewport(source: Bitmap): Bitmap {
        if (source.isRecycled || source.width < 32 || source.height < 120) {
            return source
        }
        val top = (source.height * 0.04f).toInt().coerceAtLeast(0)
        val bottom = (source.height * 0.96f).toInt().coerceAtMost(source.height)
        val cropHeight = bottom - top
        if (cropHeight < 80 || (top == 0 && bottom == source.height)) {
            return source
        }
        return try {
            Bitmap.createBitmap(source, 0, top, source.width, cropHeight)
        } catch (_: Exception) {
            source
        }
    }
}

/**
 * مُجمّع الأسئلة الطويلة ومتعددة الأجزاء عبر لقطات متتالية:
 * - يدمج الأجزاء المترابطة من نفس السؤال بالترتيب الصحيح عند تمرير الشاشة.
 * - يمنع تكرار الأسطر المتداخلة بين الإطارات.
 * - يمنع خلط سؤالين مختلفين بفحص التشابه وبصمة العنوان/الرقم.
 * - يمنع بدء الحل إذا كانت معلومات أساسية ناقصة ويطلب إظهار الجزء الناقص بدلاً من التخمين.
 */
class MultiFrameQuestionAssembler {

    fun assemble(
        previous: QuestionDetectionResult?,
        incoming: QuestionDetectionResult
    ): AssembledQuestionResult {
        if (!incoming.hasProgrammingQuestion || incoming.questions.isEmpty()) {
            val completeness = evaluateCompleteness(incoming)
            return AssembledQuestionResult(
                detection = incoming,
                isContinuationOfPrevious = false,
                completeness = completeness
            )
        }

        if (previous == null || !previous.hasProgrammingQuestion || previous.questions.isEmpty()) {
            val enriched = enrichStructuredQuestions(incoming)
            return AssembledQuestionResult(
                detection = enriched,
                isContinuationOfPrevious = false,
                completeness = evaluateCompleteness(enriched)
            )
        }

        // هل الإطار الجديد استمرار لنفس السؤال (مثل التمرير لأسفل) أم سؤال جديد مختلف؟
        if (!isSameQuestionContinuation(previous, incoming)) {
            val enriched = enrichStructuredQuestions(incoming)
            return AssembledQuestionResult(
                detection = enriched,
                isContinuationOfPrevious = false,
                completeness = evaluateCompleteness(enriched)
            )
        }

        val mergedQuestions = mergeQuestionLists(previous.questions, incoming.questions)
        val mergedDetection = incoming.copy(
            readSucceeded = mergedQuestions.isNotEmpty() && !incoming.needsBetterCapture,
            questions = mergedQuestions,
            needsBetterCapture = incoming.needsBetterCapture && mergedQuestions.all { it.structured?.isComplete == false },
            errorMessage = null
        ).let { enrichStructuredQuestions(it) }

        val completeness = evaluateCompleteness(mergedDetection)
        val finalDetection = if (!completeness.isComplete) {
            mergedDetection.copy(
                readSucceeded = false,
                needsBetterCapture = true,
                errorMessage = completeness.userPromptArabic
            )
        } else {
            mergedDetection
        }

        return AssembledQuestionResult(
            detection = finalDetection,
            isContinuationOfPrevious = true,
            completeness = completeness
        )
    }

    fun evaluateCompleteness(detection: QuestionDetectionResult): CompletenessEvaluation {
        if (!detection.hasProgrammingQuestion || detection.questions.isEmpty()) {
            return CompletenessEvaluation(
                isComplete = false,
                missingReasons = listOf("لم يُستخرج نص السؤال بعد"),
                userPromptArabic = detection.errorMessage ?: "تعذّر قراءة نص السؤال بوضوح — يرجى إظهار السؤال كاملاً"
            )
        }

        val missingReasons = mutableListOf<String>()
        if (detection.needsBetterCapture) {
            missingReasons.add("جزء أساسي من السؤال مقصوص أو غير واضح")
        }
        detection.questions.forEach { q ->
            val structured = q.structured ?: ProgrammingQuestionStructurer.fromExtractedQuestion(
                question = q,
                questionId = detection.questionId,
                needsBetterCapture = detection.needsBetterCapture
            )
            if (!structured.isComplete) {
                missingReasons.addAll(structured.missingInformation)
            }
        }
        val uniqueMissing = missingReasons.distinct()
        return if (uniqueMissing.isEmpty()) {
            CompletenessEvaluation(
                isComplete = true,
                missingReasons = emptyList(),
                userPromptArabic = null
            )
        } else {
            CompletenessEvaluation(
                isComplete = false,
                missingReasons = uniqueMissing,
                userPromptArabic = "السؤال غير مكتمل (${uniqueMissing.first()}). يرجى تمرير الشاشة لإظهار الجزء الناقص"
            )
        }
    }

    internal fun isSameQuestionContinuation(
        previous: QuestionDetectionResult,
        incoming: QuestionDetectionResult
    ): Boolean {
        val prevText = previous.questions.joinToString("\n") { it.questionText.trim() }
        val nextText = incoming.questions.joinToString("\n") { it.questionText.trim() }
        if (prevText.isBlank() || nextText.isBlank()) return false

        // إذا اختلف رقم السؤال الوحيد أو العنوان بشكل صريح -> سؤالان مختلفان
        val prevNums = previous.questions.map { it.number }.toSet()
        val nextNums = incoming.questions.map { it.number }.toSet()
        val prevTitle = extractHeadingLine(prevText)
        val nextTitle = extractHeadingLine(nextText)
        val explicitDifferentTitle = prevTitle.isNotEmpty() && nextTitle.isNotEmpty() &&
            prevTitle != nextTitle &&
            tokenOverlapRatio(prevTitle, nextTitle) < 0.45 &&
            !prevText.contains(nextTitle, ignoreCase = true)

        // إذا كانت هناك أجزاء جديدة مرتبطة مثل Part B / Constraints / Example بعد سؤال ناقص
        val isExplicitPartContinuation = Regex(
            "^\\s*(?:Part\\s*[B-Z2-9]|الجزء\\s*[2-9]|Input Format|Output Format|Constraints|Example|Test Case|```)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(nextText.trimStart())

        if (isExplicitPartContinuation && previous.questions.any { it.structured?.isComplete == false || previous.needsBetterCapture }) {
            return true
        }

        val overlapLines = findLineSuffixPrefixOverlap(prevText.lines(), nextText.lines())
        if (overlapLines >= 2) {
            return true
        }

        // إذا احتوى الإطار الجديد على استمرار مباشر لنص سابق مع تطابق الرقم أو بقاء السابق ناقصاً
        if (prevNums == nextNums && !explicitDifferentTitle) {
            val sharedTokenRatio = tokenOverlapRatio(prevText, nextText)
            if (sharedTokenRatio >= 0.45) return true
            if (previous.needsBetterCapture && nextText.length > 20 && sharedTokenRatio >= 0.20) return true
        }

        return false
    }

    private fun mergeQuestionLists(
        previous: List<ExtractedQuestion>,
        incoming: List<ExtractedQuestion>
    ): List<ExtractedQuestion> {
        val byNumber = linkedMapOf<Int, ExtractedQuestion>()
        previous.sortedBy { it.number }.forEach { byNumber[it.number] = it }

        for (inc in incoming.sortedBy { it.number }) {
            val existing = byNumber[inc.number]
            if (existing == null) {
                byNumber[inc.number] = inc
                continue
            }
            val mergedText = mergeTextsWithoutDuplication(existing.questionText, inc.questionText)
            val prevS = existing.structured
            val incS = inc.structured
            val mergedStructured = if (prevS != null || incS != null) {
                val base = incS ?: prevS!!
                val combinedExamples = ((prevS?.examples.orEmpty()) + (incS?.examples.orEmpty()))
                    .distinctBy { "${it.input.trim()}=>${it.output.trim()}" }
                val combinedConstraints = ((prevS?.constraints.orEmpty()) + (incS?.constraints.orEmpty())).distinct()
                val combinedCode = ((prevS?.codeBlocks.orEmpty()) + (incS?.codeBlocks.orEmpty()))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val combinedTables = ((prevS?.tables.orEmpty()) + (incS?.tables.orEmpty())).distinct()
                val mergedLang = when {
                    incS != null && incS.requiredLanguage != ProgrammingLanguage.UNKNOWN -> incS.requiredLanguage
                    prevS != null -> prevS.requiredLanguage
                    else -> ProgrammingLanguage.UNKNOWN
                }
                val mergedDiag = listOfNotNull(
                    prevS?.diagramsSummary?.takeIf { it.isNotBlank() },
                    incS?.diagramsSummary?.takeIf { it.isNotBlank() }
                ).distinct().joinToString(" | ")
                val mergedProblem = mergeTextsWithoutDuplication(
                    prevS?.problemStatement ?: existing.questionText,
                    incS?.problemStatement ?: inc.questionText
                )
                val updatedMissing = ProgrammingQuestionStructurer.detectMissingInformation(
                    text = mergedText,
                    codeBlocks = combinedCode,
                    hasDiagramOrTable = existing.hasDiagramOrTable || inc.hasDiagramOrTable,
                    tables = combinedTables,
                    needsBetterCapture = false,
                    diagramsSummary = mergedDiag
                )
                base.copy(
                    problemStatement = mergedProblem,
                    inputFormat = incS?.inputFormat?.ifBlank { prevS?.inputFormat.orEmpty() } ?: prevS?.inputFormat.orEmpty(),
                    outputFormat = incS?.outputFormat?.ifBlank { prevS?.outputFormat.orEmpty() } ?: prevS?.outputFormat.orEmpty(),
                    constraints = combinedConstraints,
                    examples = combinedExamples,
                    expectedBehavior = incS?.expectedBehavior?.ifBlank { prevS?.expectedBehavior.orEmpty() } ?: prevS?.expectedBehavior.orEmpty(),
                    requiredLanguage = mergedLang,
                    codeBlocks = combinedCode,
                    tables = combinedTables,
                    diagramsSummary = mergedDiag,
                    isMultiPart = (prevS?.isMultiPart == true) || (incS?.isMultiPart == true) || existing.isMultiStep || inc.isMultiStep,
                    partsLabels = ((prevS?.partsLabels.orEmpty()) + (incS?.partsLabels.orEmpty())).distinct(),
                    isComplete = updatedMissing.isEmpty(),
                    missingInformation = updatedMissing,
                    rawQuestionText = mergedText
                ).let { s ->
                    s.copy(contentFingerprint = ProgrammingQuestionStructurer.computeFingerprint(s))
                }
            } else {
                null
            }

            byNumber[inc.number] = existing.copy(
                questionText = mergedText,
                isManualInput = existing.isManualInput || inc.isManualInput,
                category = if (inc.category != QuestionCategory.UNKNOWN) inc.category else existing.category,
                hasDiagramOrTable = existing.hasDiagramOrTable || inc.hasDiagramOrTable,
                isMultiStep = existing.isMultiStep || inc.isMultiStep,
                structured = mergedStructured
            )
        }
        return byNumber.values.sortedBy { it.number }
    }

    internal fun mergeTextsWithoutDuplication(first: String, second: String): String {
        val a = first.trim()
        val b = second.trim()
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        if (a == b || a.contains(b)) return a
        if (b.contains(a)) return b

        val linesA = a.lines()
        val linesB = b.lines()
        val overlap = findLineSuffixPrefixOverlap(linesA, linesB)
        return if (overlap > 0) {
            val nonEmptyDrop = linesA.dropLastWhile { it.trim().isEmpty() }
            val mergedPrefix = if (nonEmptyDrop.lastOrNull()?.trim()?.let { it.endsWith("...") || it.endsWith("…") } == true) {
                linesA.dropLast(1) + linesB
            } else {
                linesA + linesB.drop(overlap)
            }
            mergedPrefix.joinToString("\n").trim()
        } else {
            val uniqueB = linesB.filter { line ->
                val trimmed = normalizeOverlapLine(line)
                trimmed.isEmpty() || linesA.none { normalizeOverlapLine(it) == trimmed }
            }
            if (uniqueB.isEmpty()) a else (linesA + uniqueB).joinToString("\n").trim()
        }
    }

    private fun normalizeOverlapLine(line: String): String =
        line.trim().removeSuffix("...").removeSuffix("…").trim()

    private fun findLineSuffixPrefixOverlap(linesA: List<String>, linesB: List<String>): Int {
        val normA = linesA.map(::normalizeOverlapLine).filter { it.isNotEmpty() }
        val normB = linesB.map(::normalizeOverlapLine).filter { it.isNotEmpty() }
        val maxK = minOf(normA.size, normB.size)
        for (k in maxK downTo 1) {
            val suffixA = normA.subList(normA.size - k, normA.size)
            val prefixB = normB.subList(0, k)
            if (suffixA == prefixB) {
                // Convert matched normalized count back to raw linesB index
                var matchedNonEmpty = 0
                for (idx in linesB.indices) {
                    if (normalizeOverlapLine(linesB[idx]).isNotEmpty()) {
                        matchedNonEmpty++
                        if (matchedNonEmpty == k) return idx + 1
                    }
                }
            }
        }
        return 0
    }

    private fun enrichStructuredQuestions(detection: QuestionDetectionResult): QuestionDetectionResult {
        val enriched = detection.questions.map { q ->
            if (q.structured != null) {
                q
            } else {
                q.copy(
                    structured = ProgrammingQuestionStructurer.fromExtractedQuestion(
                        question = q,
                        questionId = detection.questionId,
                        needsBetterCapture = detection.needsBetterCapture
                    )
                )
            }
        }
        val fp = enriched.firstOrNull()?.structured?.contentFingerprint
            ?: detection.questionId
        return detection.copy(
            questionId = fp.ifBlank { detection.questionId },
            questions = enriched
        )
    }

    private fun extractHeadingLine(text: String): String {
        return text.lines()
            .firstOrNull { it.trim().isNotEmpty() }
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("\\s+"), " ")
            .orEmpty()
    }

    private fun tokenOverlapRatio(a: String, b: String): Double {
        val tokensA = a.lowercase(Locale.ROOT).split(Regex("[^a-zA-Z0-9_\\u0600-\\u06FF]+")).filter { it.length >= 2 }.toSet()
        val tokensB = b.lowercase(Locale.ROOT).split(Regex("[^a-zA-Z0-9_\\u0600-\\u06FF]+")).filter { it.length >= 2 }.toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val inter = tokensA.intersect(tokensB).size
        return inter.toDouble() / minOf(tokensA.size, tokensB.size).toDouble()
    }
}
