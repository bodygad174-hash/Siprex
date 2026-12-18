package com.example.ai

import java.util.Locale

sealed class SandboxExecutionResult {
    data object Unavailable : SandboxExecutionResult()
    data class Executed(
        val allTestsPassed: Boolean,
        val details: String = ""
    ) : SandboxExecutionResult()
}

/**
 * واجهة تنفيذ آمن على الخادم فقط (Server Sandbox).
 * لا يُنفّذ أي كود غير موثوق محلياً على جهاز المستخدم إطلاقاً.
 */
interface CodeSandboxRunner {
    suspend fun runTestsInServerSandbox(
        language: ProgrammingLanguage,
        code: String,
        examples: List<QuestionExample>
    ): SandboxExecutionResult
}

object DisabledLocalSandboxRunner : CodeSandboxRunner {
    override suspend fun runTestsInServerSandbox(
        language: ProgrammingLanguage,
        code: String,
        examples: List<QuestionExample>
    ): SandboxExecutionResult = SandboxExecutionResult.Unavailable
}

/**
 * مدقق الحلول البرمجية (CodeSolutionVerifier):
 * يفحص الكود من زوايا Syntax وLogic وتوافق اللغة والمدخلات/المخرجات والحالات الطرفية والقيود (Constraints)
 * مع التمييز الصريح بين التحقق التحليلي والتحقق عبر Sandbox آمن على الخادم.
 */
class CodeSolutionVerifier(
    private val sandboxRunner: CodeSandboxRunner = DisabledLocalSandboxRunner
) {
    suspend fun verifySolution(
        question: StructuredProgrammingQuestion?,
        rawAnswer: String,
        isCodeAnswer: Boolean
    ): CodeVerificationReport {
        val cleaned = rawAnswer.trim()
        if (cleaned.isEmpty()) {
            return CodeVerificationReport(
                passed = false,
                verificationMode = VerificationMode.ANALYTICAL,
                detectedLanguage = question?.requiredLanguage ?: ProgrammingLanguage.UNKNOWN,
                syntaxOk = false,
                logicAndAlignmentOk = false,
                ioMatchOk = false,
                edgeCasesConsidered = false,
                constraintsEfficiencyOk = false,
                issues = listOf("empty_solution"),
                verificationDisclosureArabic = CodeVerificationReport.defaultDisclosure(VerificationMode.ANALYTICAL)
            )
        }

        val expectedLang = question?.requiredLanguage ?: ProgrammingLanguage.UNKNOWN
        val detectedLang = ProgrammingLanguageDetector.detect(text = "", codeBlocks = listOf(cleaned))
            .let { if (it == ProgrammingLanguage.UNKNOWN) expectedLang else it }

        val treatAsCode = isCodeAnswer || looksLikeSourceCode(cleaned)
        if (!treatAsCode) {
            // إجابة قصيرة / ناتج تنفيذ / اختيار من متعدد
            val hasUncertain = UNCERTAIN_SOL_PHRASES.any { cleaned.lowercase(Locale.ROOT).contains(it) }
            val issues = if (hasUncertain) listOf("uncertain_output_value") else emptyList()
            return CodeVerificationReport(
                passed = issues.isEmpty(),
                verificationMode = VerificationMode.ANALYTICAL,
                detectedLanguage = detectedLang,
                syntaxOk = true,
                logicAndAlignmentOk = issues.isEmpty(),
                ioMatchOk = issues.isEmpty(),
                edgeCasesConsidered = true,
                constraintsEfficiencyOk = true,
                issues = issues,
                verificationDisclosureArabic = CodeVerificationReport.defaultDisclosure(VerificationMode.ANALYTICAL)
            )
        }

        val issues = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // 1. فحص Syntax (توازن الأقواس والاقتباسات مع مراعاة التعليقات، وفحص إزاحة Python)
        val syntaxDelimitersOk = hasBalancedDelimitersIgnoringComments(cleaned, detectedLang)
        val pythonIndentOk = if (detectedLang == ProgrammingLanguage.PYTHON) {
            checkPythonIndentation(cleaned)
        } else {
            true
        }
        val syntaxOk = syntaxDelimitersOk && pythonIndentOk
        if (!syntaxDelimitersOk) issues.add("unbalanced_syntax_delimiters")
        if (!pythonIndentOk) issues.add("invalid_python_indentation")

        // 2. فحص عدم وجود قوالب ناقصة أو أماكن فارغة
        if (containsIncompleteStub(cleaned)) {
            issues.add("incomplete_code_stub")
        }

        // 3. فحص تطابق اللغة المطلوبة مع الكود الناتج
        val languageAligned = isLanguageCompatible(expectedLang, detectedLang, cleaned)
        if (!languageAligned) {
            issues.add("language_mismatch_expected_${expectedLang.canonicalId}_got_${detectedLang.canonicalId}")
        }

        // 4. فحص الأخطاء المنطقية الواضحة (قسمة على صفر، حلقة لا نهائية دون كسر، جسم دالة فارغ)
        val obviousBug = findObviousLogicBug(cleaned)
        if (obviousBug != null) {
            issues.add(obviousBug)
        }

        // 5. فحص توافق المدخلات والمخرجات مع المطلوب
        val ioAligned = checkIoAlignment(question, cleaned, detectedLang)
        if (!ioAligned) {
            issues.add("missing_required_output_or_return")
        }

        // 6. فحص الكفاءة مقابل القيود (Constraints)
        val efficiencyOk = checkComplexityAgainstConstraints(question, cleaned, warnings)
        if (!efficiencyOk) {
            issues.add("complexity_exceeds_constraints")
        }

        // 7. فحص الحالات الطرفية (إشارات تحذيرية مفيدة دون حجب الحلول البسيطة)
        val edgeCasesOk = checkEdgeCaseAwareness(question, cleaned, warnings)

        // 8. التنفيذ عبر Sandbox على الخادم فقط إذا كان مُعدّاً وآمنًا ونجح التحليل الأولي
        var finalMode = VerificationMode.ANALYTICAL
        if (issues.isEmpty() && question != null && question.examples.isNotEmpty()) {
            when (val sandboxRes = sandboxRunner.runTestsInServerSandbox(detectedLang, cleaned, question.examples)) {
                is SandboxExecutionResult.Executed -> {
                    finalMode = VerificationMode.SANDBOX
                    if (!sandboxRes.allTestsPassed) {
                        issues.add("sandbox_test_failed:${sandboxRes.details}")
                    }
                }
                SandboxExecutionResult.Unavailable -> {
                    finalMode = VerificationMode.ANALYTICAL
                }
            }
        }

        return CodeVerificationReport(
            passed = issues.isEmpty(),
            verificationMode = finalMode,
            detectedLanguage = detectedLang,
            syntaxOk = syntaxOk,
            logicAndAlignmentOk = languageAligned && obviousBug == null && !containsIncompleteStub(cleaned),
            ioMatchOk = ioAligned,
            edgeCasesConsidered = edgeCasesOk,
            constraintsEfficiencyOk = efficiencyOk,
            issues = issues,
            warnings = warnings,
            verificationDisclosureArabic = CodeVerificationReport.defaultDisclosure(finalMode)
        )
    }

    internal fun hasBalancedDelimitersIgnoringComments(
        code: String,
        language: ProgrammingLanguage
    ): Boolean {
        val stack = ArrayDeque<Char>()
        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var inLineComment = false
        var inBlockComment = false
        var escaped = false
        val usesHashComments = language == ProgrammingLanguage.PYTHON ||
            language == ProgrammingLanguage.PHP

        var i = 0
        while (i < code.length) {
            val ch = code[i]
            val next = code.getOrNull(i + 1)

            if (inLineComment) {
                if (ch == '\n') inLineComment = false
                i++
                continue
            }
            if (inBlockComment) {
                if (ch == '*' && next == '/') {
                    inBlockComment = false
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (ch == '\\' && (inSingle || inDouble || inBacktick)) {
                escaped = true
                i++
                continue
            }

            if (!inSingle && !inDouble && !inBacktick) {
                if (ch == '/' && next == '/') {
                    inLineComment = true
                    i += 2
                    continue
                }
                if (ch == '/' && next == '*') {
                    inBlockComment = true
                    i += 2
                    continue
                }
                if (usesHashComments && ch == '#') {
                    inLineComment = true
                    i++
                    continue
                }
            }

            when {
                ch == '\'' && !inDouble && !inBacktick -> inSingle = !inSingle
                ch == '"' && !inSingle && !inBacktick -> inDouble = !inDouble
                ch == '`' && !inSingle && !inDouble -> inBacktick = !inBacktick
                inSingle || inDouble || inBacktick -> Unit
                ch == '(' || ch == '[' || ch == '{' -> stack.addLast(ch)
                ch == ')' -> if (stack.removeLastOrNull() != '(') return false
                ch == ']' -> if (stack.removeLastOrNull() != '[') return false
                ch == '}' -> if (stack.removeLastOrNull() != '{') return false
            }
            i++
        }
        return stack.isEmpty() && !inSingle && !inDouble && !inBacktick && !inBlockComment
    }

    internal fun checkPythonIndentation(code: String): Boolean {
        val lines = code.lines()
        for (idx in 0 until lines.lastIndex) {
            val line = lines[idx]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.endsWith(":") &&
                (trimmed.startsWith("def ") ||
                    trimmed.startsWith("class ") ||
                    trimmed.startsWith("if ") ||
                    trimmed.startsWith("elif ") ||
                    trimmed.startsWith("else:") ||
                    trimmed.startsWith("for ") ||
                    trimmed.startsWith("while "))
            ) {
                val curIndent = line.takeWhile { it == ' ' || it == '\t' }.length
                val nextCodeLine = lines.drop(idx + 1).firstOrNull {
                    val t = it.trim()
                    t.isNotEmpty() && !t.startsWith("#")
                } ?: return false
                val nextIndent = nextCodeLine.takeWhile { it == ' ' || it == '\t' }.length
                if (nextIndent <= curIndent) return false
            }
        }
        return true
    }

    internal fun isLanguageCompatible(
        expected: ProgrammingLanguage,
        detected: ProgrammingLanguage,
        code: String
    ): Boolean {
        if (expected == ProgrammingLanguage.UNKNOWN || detected == ProgrammingLanguage.UNKNOWN) return true
        if (expected == detected) return true
        // TypeScript يقبل شيفرة JS السليمة أحياناً، و C++ قد يلتبس أحياناً مع C بدون iostream
        if (expected == ProgrammingLanguage.TYPESCRIPT && detected == ProgrammingLanguage.JAVASCRIPT) return true
        if (expected == ProgrammingLanguage.CPP && detected == ProgrammingLanguage.C) return true
        // تحقق صارم من العلامات الحصرية للغات المتعارضة
        if (expected == ProgrammingLanguage.PYTHON && (code.contains("#include") || code.contains("public static void main"))) return false
        if (expected == ProgrammingLanguage.CPP && (Regex("^\\s*def\\s+\\w+\\s*\\(", RegexOption.MULTILINE).containsMatchIn(code) || code.contains("console.log("))) return false
        if (expected == ProgrammingLanguage.JAVA && (code.contains("#include") || Regex("^\\s*def\\s+\\w+\\s*\\(", RegexOption.MULTILINE).containsMatchIn(code))) return false
        return false
    }

    private fun containsIncompleteStub(code: String): Boolean {
        val lower = code.lowercase(Locale.ROOT)
        if ("todo" in lower || "fixme" in lower || "your code here" in lower || "notimplementederror" in lower) {
            return true
        }
        if (Regex("^\\s*(?:pass|\\.\\.\\.)\\s*$", RegexOption.MULTILINE).containsMatchIn(code)) {
            return true
        }
        if (code.trimEnd().endsWith("...") && code.length > 10) {
            return true
        }
        return false
    }

    private fun findObviousLogicBug(code: String): String? {
        if (Regex("[^0-9.]\\s*/\\s*0(?:\\s*[;,)\\n]|$)").containsMatchIn(code)) {
            return "literal_division_by_zero"
        }
        val hasInfiniteLoop = Regex("\\bwhile\\s*\\(\\s*true\\s*\\)|\\bwhile\\s+True\\s*:|\\bfor\\s*\\(\\s*;\\s*;\\s*\\)").containsMatchIn(code)
        if (hasInfiniteLoop && !code.contains("break") && !code.contains("return")) {
            return "unbounded_infinite_loop_without_exit"
        }
        return null
    }

    private fun checkIoAlignment(
        question: StructuredProgrammingQuestion?,
        code: String,
        language: ProgrammingLanguage
    ): Boolean {
        if (question == null) return true
        val needsOutputOrReturn = question.outputFormat.isNotBlank() ||
            question.examples.isNotEmpty() ||
            question.expectedBehavior.isNotBlank()
        if (!needsOutputOrReturn) return true
        val hasOutputOrReturn = code.contains("return") ||
            code.contains("print") ||
            code.contains("cout") ||
            code.contains("printf") ||
            code.contains("console.log") ||
            code.contains("Console.Write") ||
            code.contains("System.out") ||
            code.contains("fmt.Print") ||
            code.contains("echo ") ||
            code.contains("SELECT", ignoreCase = true) ||
            language == ProgrammingLanguage.HTML_CSS
        return hasOutputOrReturn
    }

    private fun checkComplexityAgainstConstraints(
        question: StructuredProgrammingQuestion?,
        code: String,
        warnings: MutableList<String>
    ): Boolean {
        if (question == null || question.constraints.isEmpty()) return true
        val joined = question.constraints.joinToString(" ").lowercase(Locale.ROOT)
        val demandsSubQuadratic = joined.contains("10^5") ||
            joined.contains("10^6") ||
            joined.contains("100000") ||
            joined.contains("1e5") ||
            joined.contains("1e6") ||
            joined.contains("o(n)") ||
            joined.contains("o(n log n)")
        if (!demandsSubQuadratic) return true

        val loopNestingDepth = estimateMaxLoopNesting(code)
        if (loopNestingDepth >= 2) {
            val hasOptimizationSignal = code.contains("HashMap") ||
                code.contains("unordered_map") ||
                code.contains("dict") ||
                code.contains("Set") ||
                code.contains("sort") ||
                code.contains("mid")
            if (!hasOptimizationSignal) {
                warnings.add("قيود المسألة الكبيرة تتطلب تعقيداً أقل من O(n^2)")
                return false
            }
        }
        return true
    }

    private fun estimateMaxLoopNesting(code: String): Int {
        var maxDepth = 0
        var braceDepth = 0
        val loopBraceLevels = ArrayDeque<Int>()
        val loopRegex = Regex("\\b(?:for|while)\\b")
        for (line in code.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("#")) continue
            val isLoop = loopRegex.containsMatchIn(trimmed)
            val opens = trimmed.count { it == '{' }
            val closes = trimmed.count { it == '}' }
            if (isLoop) {
                loopBraceLevels.addLast(braceDepth + if (opens > 0) 1 else 0)
                if (loopBraceLevels.size > maxDepth) {
                    maxDepth = loopBraceLevels.size
                }
            }
            braceDepth += opens - closes
            while (loopBraceLevels.isNotEmpty() && braceDepth < loopBraceLevels.last()) {
                loopBraceLevels.removeLast()
            }
        }
        // لبايثون (حلقات متداخلة بالمسافات البادئة)
        if (maxDepth == 0) {
            val pythonLoopIndents = mutableListOf<Int>()
            for (line in code.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val indent = line.takeWhile { it == ' ' || it == '\t' }.length
                while (pythonLoopIndents.isNotEmpty() && indent <= pythonLoopIndents.last()) {
                    pythonLoopIndents.removeAt(pythonLoopIndents.lastIndex)
                }
                if (Regex("^(?:for|while)\\b.*:").containsMatchIn(trimmed)) {
                    pythonLoopIndents.add(indent)
                    if (pythonLoopIndents.size > maxDepth) {
                        maxDepth = pythonLoopIndents.size
                    }
                }
            }
        }
        return maxDepth
    }

    private fun checkEdgeCaseAwareness(
        question: StructuredProgrammingQuestion?,
        code: String,
        warnings: MutableList<String>
    ): Boolean {
        if (question == null) return true
        val cText = question.constraints.joinToString(" ").lowercase(Locale.ROOT)
        val mentionsZeroOrEmpty = "0" in cText || "empty" in cText || "null" in cText
        if (mentionsZeroOrEmpty && !code.contains("if") && !code.contains("?")) {
            warnings.add("يُنصح بالتحقق من الحالات الحدية (مثل الإدخال الفارغ أو الصفر)")
        }
        return true
    }

    private fun looksLikeSourceCode(text: String): Boolean {
        return text.contains('\n') ||
            text.contains('{') ||
            text.contains(';') ||
            text.contains("def ") ||
            text.contains("fn ") ||
            text.contains("fun ") ||
            text.contains("func ") ||
            text.contains("#include") ||
            text.contains("class ") ||
            text.contains("=>")
    }

    companion object {
        private val UNCERTAIN_SOL_PHRASES = listOf(
            "cannot determine",
            "unable to solve",
            "not enough information",
            "لا يمكن تحديد",
            "غير متأكد",
            "تعذر الحل"
        )
    }
}
