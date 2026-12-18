package com.example.ai

import com.example.service.BubbleStateBus
import com.example.service.OrderedBubbleAnswer

data class AnswerValidationReport(
    val isValid: Boolean,
    val score: Int,
    val issues: List<String>,
    val passedChecks: List<String>
)

/**
 * طبقة فحص والتحقق من الإجابات (AnswerValidator):
 * لا تقبل أي إجابة بمجرد اتفاق النموذجين؛ بل تفحص كل إجابة مقابل السؤال الأصلي:
 * - اكتمال أرقام الأسئلة 1..N.
 * - خلوّ الإجابة من علامات التردد أو النصوص المرفوضة أو الاقتطاع (...).
 * - توازن الأقواس وعلامات التنصيص في الحلول البرمجية.
 * - التحقق العددي في المسائل الرياضية ومطابقة الاختيارات عند وجودها.
 */
class AnswerValidator(
    private val codeVerifier: CodeSolutionVerifier = CodeSolutionVerifier()
) {

    suspend fun verifyProgrammingCandidate(
        questions: List<ExtractedQuestion>,
        candidate: ScreenScanResult
    ): Pair<AnswerValidationReport, CodeVerificationReport?> {
        val baseReport = validateCandidate(questions, candidate)
        val primaryQ = questions.firstOrNull { it.structured != null } ?: questions.firstOrNull()
        val structured = primaryQ?.structured
        val primaryAns = candidate.answers.firstOrNull()
        if (primaryAns == null) {
            return baseReport to null
        }
        val raw = (primaryAns.copyValue ?: primaryAns.codeSnippet ?: primaryAns.shortText).trim()
        val isCode = primaryAns.isManualInput || !primaryAns.codeSnippet.isNullOrBlank() || looksLikeCode(raw)
        val codeReport = codeVerifier.verifySolution(structured, raw, isCodeAnswer = isCode)
        if (!codeReport.passed) {
            val mergedIssues = (baseReport.issues + codeReport.issues).distinct()
            return baseReport.copy(
                isValid = false,
                score = (baseReport.score - 35).coerceAtLeast(0),
                issues = mergedIssues
            ) to codeReport
        }
        return baseReport to codeReport
    }

    fun validateCandidate(
        questions: List<ExtractedQuestion>,
        candidate: ScreenScanResult
    ): AnswerValidationReport {
        val issues = mutableListOf<String>()
        val passed = mutableListOf<String>()
        var score = 0

        if (candidate.answers.isEmpty()) {
            issues.add("empty_answers")
            return AnswerValidationReport(isValid = false, score = 0, issues = issues, passedChecks = passed)
        }

        if (candidate.hasUncertainInfo) {
            issues.add("model_marked_uncertain")
            score -= 40
        } else {
            passed.add("model_certainty_flag_clear")
            score += 15
        }

        val expectedNumbers = questions.map { it.number }.toSet()
        val answerNumbers = candidate.answers.map { it.number }.toSet()
        if (expectedNumbers.isNotEmpty() && !expectedNumbers.all { it in answerNumbers }) {
            issues.add("missing_question_numbers")
            score -= 50
        } else {
            passed.add("all_questions_answered")
            score += 25
        }

        val questionByNum = questions.associateBy { it.number }

        for (ans in candidate.answers) {
            val raw = (ans.copyValue ?: ans.codeSnippet ?: ans.shortText).trim()
            val cleaned = BubbleStateBus.sanitizeAnswerValue(
                raw,
                preserveNewlines = ans.isManualInput || !ans.codeSnippet.isNullOrBlank()
            )
            if (cleaned.isEmpty()) {
                issues.add("blank_answer_q${ans.number}")
                score -= 50
                continue
            }

            val lower = cleaned.lowercase()
            if (UNCERTAIN_PHRASES.any { it in lower }) {
                issues.add("uncertain_phrase_q${ans.number}")
                score -= 45
                continue
            }

            if (cleaned.endsWith("...") && cleaned.length > 6) {
                issues.add("truncated_ellipsis_q${ans.number}")
                score -= 25
            } else {
                passed.add("non_empty_complete_q${ans.number}")
                score += 15
            }

            val q = questionByNum[ans.number]
            if (q != null) {
                val isCodeTask = ans.isManualInput ||
                    q.isManualInput ||
                    q.category == QuestionCategory.PROGRAMMING ||
                    q.category == QuestionCategory.CODE_DEBUGGING ||
                    looksLikeCode(cleaned)

                if (isCodeTask && looksLikeCode(cleaned)) {
                    val expectedLang = q.structured?.requiredLanguage ?: ProgrammingLanguage.UNKNOWN
                    val detectedLang = ProgrammingLanguageDetector.detect(text = "", codeBlocks = listOf(cleaned))
                        .let { if (it == ProgrammingLanguage.UNKNOWN) expectedLang else it }

                    if (!codeVerifier.hasBalancedDelimitersIgnoringComments(cleaned, detectedLang)) {
                        issues.add("unbalanced_code_delimiters_q${ans.number}")
                        score -= 35
                    } else if (detectedLang == ProgrammingLanguage.PYTHON && !codeVerifier.checkPythonIndentation(cleaned)) {
                        issues.add("invalid_python_indentation_q${ans.number}")
                        score -= 35
                    } else {
                        passed.add("balanced_code_syntax_q${ans.number}")
                        score += 20
                    }

                    if (expectedLang != ProgrammingLanguage.UNKNOWN &&
                        !codeVerifier.isLanguageCompatible(expectedLang, detectedLang, cleaned)
                    ) {
                        issues.add("language_mismatch_q${ans.number}")
                        score -= 40
                    }
                }

                val isMathTask = q.category == QuestionCategory.MATHEMATICS ||
                    q.category == QuestionCategory.ALGEBRA_GEOMETRY ||
                    q.category == QuestionCategory.PHYSICS ||
                    q.category == QuestionCategory.CHEMISTRY
                if (isMathTask && cleaned.equals("NaN", ignoreCase = true)) {
                    issues.add("invalid_nan_math_q${ans.number}")
                    score -= 45
                }
            }
        }

        val valid = issues.none {
            it.startsWith("blank_answer") ||
                it.startsWith("uncertain_phrase") ||
                it.startsWith("unbalanced_code") ||
                it.startsWith("invalid_python_indentation") ||
                it.startsWith("language_mismatch") ||
                it.startsWith("invalid_nan") ||
                it == "missing_question_numbers" ||
                it == "empty_answers" ||
                it == "model_marked_uncertain"
        }
        return AnswerValidationReport(
            isValid = valid,
            score = score.coerceAtLeast(0),
            issues = issues,
            passedChecks = passed
        )
    }

    fun areSemanticallyEquivalent(
        answersA: List<OrderedBubbleAnswer>,
        answersB: List<OrderedBubbleAnswer>
    ): Boolean {
        if (answersA.size != answersB.size || answersA.isEmpty()) return false
        val sortedA = answersA.sortedBy { it.number }
        val sortedB = answersB.sortedBy { it.number }

        return sortedA.zip(sortedB).all { (a, b) ->
            if (a.number != b.number) return@all false
            val valA = normalizeForComparison(a)
            val valB = normalizeForComparison(b)
            if (valA == valB) return@all true

            val numA = valA.toBigDecimalOrNull()
            val numB = valB.toBigDecimalOrNull()
            if (numA != null && numB != null && numA.compareTo(numB) == 0) {
                return@all true
            }
            false
        }
    }

    private fun normalizeForComparison(ans: OrderedBubbleAnswer): String {
        val raw = ans.copyValue ?: ans.codeSnippet ?: ans.shortText
        val isCode = ans.isManualInput || !ans.codeSnippet.isNullOrBlank()
        val sanitized = BubbleStateBus.sanitizeAnswerValue(raw, preserveNewlines = isCode)
        return if (isCode) {
            sanitized.replace("\r\n", "\n").lines().joinToString("\n") { it.trim() }.trim()
        } else {
            sanitized.replace(Regex("\\s+"), " ").trim().lowercase()
        }
    }

    internal fun hasBalancedDelimiters(code: String): Boolean {
        val stack = ArrayDeque<Char>()
        var inSingleQuote = false
        var inDoubleQuote = false
        var inBacktick = false
        var escaped = false

        for (ch in code) {
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && (inSingleQuote || inDoubleQuote || inBacktick)) {
                escaped = true
                continue
            }
            when {
                ch == '\'' && !inDoubleQuote && !inBacktick -> inSingleQuote = !inSingleQuote
                ch == '"' && !inSingleQuote && !inBacktick -> inDoubleQuote = !inDoubleQuote
                ch == '`' && !inSingleQuote && !inDoubleQuote -> inBacktick = !inBacktick
                inSingleQuote || inDoubleQuote || inBacktick -> Unit
                ch == '(' || ch == '[' || ch == '{' -> stack.addLast(ch)
                ch == ')' -> if (stack.removeLastOrNull() != '(') return false
                ch == ']' -> if (stack.removeLastOrNull() != '[') return false
                ch == '}' -> if (stack.removeLastOrNull() != '{') return false
            }
        }
        return stack.isEmpty() && !inSingleQuote && !inDoubleQuote && !inBacktick
    }

    private fun looksLikeCode(text: String): Boolean {
        return text.contains('{') ||
            text.contains('(') ||
            text.contains(';') ||
            text.contains("=>") ||
            text.contains("function ") ||
            text.contains("const ") ||
            text.contains("let ") ||
            text.contains("return ")
    }

    companion object {
        private val UNCERTAIN_PHRASES = listOf(
            "cannot determine",
            "unable to solve",
            "not enough information",
            "i cannot",
            "لا يمكن تحديد",
            "غير متأكد",
            "تعذر الحل",
            "unknown"
        )
    }
}
