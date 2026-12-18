package com.example.ai

import com.example.service.BubbleStateBus
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * اللغات البرمجية المدعومة في محرك Siprex الشامل (12+ لغة برمجية أساسية مع دعم HTML/CSS/SQL).
 */
enum class ProgrammingLanguage(
    val displayName: String,
    val canonicalId: String,
    val aliases: List<String>
) {
    C("C", "c", listOf("c language", "لغة c", "بلغة c", "c99", "c11", "ansi c")),
    CPP("C++", "cpp", listOf("c++", "cpp", "cplusplus", "c++17", "c++20", "سي بلس بلس")),
    CSHARP("C#", "csharp", listOf("c#", "csharp", "c-sharp", "سي شارب", ".net")),
    JAVA("Java", "java", listOf("java", "جافا")),
    PYTHON("Python", "python", listOf("python", "python3", "py", "بايثون")),
    JAVASCRIPT("JavaScript", "javascript", listOf("javascript", "js", "node.js", "nodejs", "جافاسكربت", "جافا سكريبت")),
    TYPESCRIPT("TypeScript", "typescript", listOf("typescript", "ts", "تايب سكربت")),
    KOTLIN("Kotlin", "kotlin", listOf("kotlin", "kt", "كوتلن")),
    SWIFT("Swift", "swift", listOf("swift", "سويفت")),
    PHP("PHP", "php", listOf("php", "بي اتش بي")),
    GO("Go", "go", listOf("golang", "go language", "بلغة go", "لغة go")),
    RUST("Rust", "rust", listOf("rust", "رست", "راست")),
    SQL("SQL", "sql", listOf("sql", "mysql", "postgresql", "sqlite")),
    HTML_CSS("HTML/CSS", "html_css", listOf("html", "css", "html5", "css3")),
    UNKNOWN("غير محدد", "unknown", emptyList());

    companion object {
        fun fromRaw(raw: String?): ProgrammingLanguage {
            val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (norm.isEmpty() || norm == "null" || norm == "unknown" || norm == "auto") {
                return UNKNOWN
            }
            return when (norm) {
                "c", "c99", "c11" -> C
                "c++", "cpp", "c_pp", "cplusplus", "c++17", "c++20" -> CPP
                "c#", "csharp", "c_sharp", "cs" -> CSHARP
                "java" -> JAVA
                "python", "python3", "py" -> PYTHON
                "javascript", "js", "ecmascript", "node", "nodejs" -> JAVASCRIPT
                "typescript", "ts" -> TYPESCRIPT
                "kotlin", "kt" -> KOTLIN
                "swift" -> SWIFT
                "php" -> PHP
                "go", "golang" -> GO
                "rust", "rs" -> RUST
                "sql", "mysql", "postgres", "postgresql" -> SQL
                "html", "css", "html/css", "html_css" -> HTML_CSS
                else -> entries.firstOrNull { lang ->
                    lang != UNKNOWN && (
                        lang.canonicalId == norm ||
                            lang.displayName.lowercase(Locale.ROOT) == norm ||
                            lang.aliases.any { alias -> norm == alias }
                        )
                } ?: UNKNOWN
            }
        }
    }
}

data class QuestionExample(
    val input: String = "",
    val output: String = "",
    val explanation: String = ""
)

data class QuestionTableData(
    val headers: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val caption: String = ""
)

/**
 * البنية المنظمة الكاملة لسؤال البرمجة قبل إرساله إلى محرك الذكاء الاصطناعي.
 */
data class StructuredProgrammingQuestion(
    val questionId: String,
    val contentFingerprint: String,
    val number: Int = 1,
    val title: String = "",
    val problemStatement: String,
    val inputFormat: String = "",
    val outputFormat: String = "",
    val constraints: List<String> = emptyList(),
    val examples: List<QuestionExample> = emptyList(),
    val expectedBehavior: String = "",
    val requiredLanguage: ProgrammingLanguage = ProgrammingLanguage.UNKNOWN,
    val codeBlocks: List<String> = emptyList(),
    val tables: List<QuestionTableData> = emptyList(),
    val diagramsSummary: String = "",
    val isMultiPart: Boolean = false,
    val partsLabels: List<String> = emptyList(),
    val isManualInput: Boolean = false,
    val isComplete: Boolean = true,
    val missingInformation: List<String> = emptyList(),
    val rawQuestionText: String = problemStatement
) {
    fun toStructuredPromptBlock(): String = buildString {
        appendLine("السؤال $number${if (title.isNotBlank()) " — $title" else ""}:")
        if (requiredLanguage != ProgrammingLanguage.UNKNOWN) {
            appendLine("- Required Programming Language: ${requiredLanguage.displayName}")
        }
        appendLine("- Problem Statement:\n$problemStatement")
        if (inputFormat.isNotBlank()) {
            appendLine("- Input Format: $inputFormat")
        }
        if (outputFormat.isNotBlank()) {
            appendLine("- Output Format: $outputFormat")
        }
        if (constraints.isNotEmpty()) {
            appendLine("- Constraints: ${constraints.joinToString(" | ")}")
        }
        if (expectedBehavior.isNotBlank()) {
            appendLine("- Expected Behavior: $expectedBehavior")
        }
        if (codeBlocks.isNotEmpty()) {
            codeBlocks.forEachIndexed { idx, code ->
                appendLine("- Code Block ${idx + 1}:\n```\n$code\n```")
            }
        }
        if (tables.isNotEmpty()) {
            tables.forEachIndexed { idx, table ->
                appendLine("- Table ${idx + 1}${if (table.caption.isNotBlank()) " (${table.caption})" else ""}:")
                if (table.headers.isNotEmpty()) {
                    appendLine("  Headers: ${table.headers.joinToString(" | ")}")
                }
                table.rows.forEach { row ->
                    appendLine("  Row: ${row.joinToString(" | ")}")
                }
            }
        }
        if (diagramsSummary.isNotBlank()) {
            appendLine("- Diagram / Image Context: $diagramsSummary")
        }
        if (examples.isNotEmpty()) {
            appendLine("- Examples:")
            examples.forEachIndexed { idx, ex ->
                append("  Example ${idx + 1}: Input=[${ex.input}] -> Output=[${ex.output}]")
                if (ex.explanation.isNotBlank()) append(" (${ex.explanation})")
                appendLine()
            }
        }
        if (isMultiPart && partsLabels.isNotEmpty()) {
            appendLine("- Multi-part Labels: ${partsLabels.joinToString(", ")}")
        }
    }.trim()
}

enum class VerificationMode {
    ANALYTICAL,
    SANDBOX
}

data class CodeVerificationReport(
    val passed: Boolean,
    val verificationMode: VerificationMode = VerificationMode.ANALYTICAL,
    val detectedLanguage: ProgrammingLanguage = ProgrammingLanguage.UNKNOWN,
    val syntaxOk: Boolean = true,
    val logicAndAlignmentOk: Boolean = true,
    val ioMatchOk: Boolean = true,
    val edgeCasesConsidered: Boolean = true,
    val constraintsEfficiencyOk: Boolean = true,
    val issues: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val verificationDisclosureArabic: String = defaultDisclosure(verificationMode)
) {
    companion object {
        fun defaultDisclosure(mode: VerificationMode): String {
            return when (mode) {
                VerificationMode.SANDBOX -> "تم التحقق عبر تشغيل اختبارات فعلية في بيئة Sandbox آمنة على الخادم."
                VerificationMode.ANALYTICAL -> "تم التحقق تحليلياً (بدون تشغيل فعلي لعدم توفر بيئة Sandbox آمنة)."
            }
        }
    }
}

/**
 * الصيغة النهائية الموحّدة والمنظمة للحل البرمجي.
 */
data class FormattedProgrammingSolution(
    val language: ProgrammingLanguage,
    val approachIdea: String = "",
    val finalCode: String,
    val briefExplanation: String = "",
    val timeComplexity: String = "",
    val spaceComplexity: String = "",
    val testExamples: List<QuestionExample> = emptyList(),
    val verificationReport: CodeVerificationReport
) {
    fun toUnifiedArabicResponse(): String = buildString {
        if (approachIdea.isNotBlank()) {
            appendLine("1. فكرة الحل: $approachIdea")
        }
        if (finalCode.isNotBlank()) {
            val langTag = if (language != ProgrammingLanguage.UNKNOWN) language.displayName else ""
            appendLine("2. الكود النهائي${if (langTag.isNotEmpty()) " ($langTag)" else ""}:")
            appendLine(finalCode.trim())
        }
        if (briefExplanation.isNotBlank()) {
            appendLine("3. شرح مختصر: $briefExplanation")
        }
        if (timeComplexity.isNotBlank() || spaceComplexity.isNotBlank()) {
            val timePart = if (timeComplexity.isNotBlank()) "الزمني $timeComplexity" else ""
            val spacePart = if (spaceComplexity.isNotBlank()) "المكاني $spaceComplexity" else ""
            val combined = listOf(timePart, spacePart).filter { it.isNotEmpty() }.joinToString(" | ")
            appendLine("4. التعقيد: $combined")
        }
        if (testExamples.isNotEmpty()) {
            appendLine("5. أمثلة اختبار:")
            testExamples.take(2).forEach { ex ->
                appendLine("   - دخل: ${ex.input} -> خرج: ${ex.output}")
            }
        }
        append("التحقق: ${verificationReport.verificationDisclosureArabic}")
    }.trim()
}

/**
 * كاشف ذكي تلقائي للغة البرمجة من السياق وبصمات الشيفرة، دون افتراض لغة واحدة أبداً.
 */
object ProgrammingLanguageDetector {

    private val EXPLICIT_PATTERNS: List<Pair<Regex, ProgrammingLanguage>> = listOf(
        Regex("\\b(?:in|using|write\\s+in|lang(?:uage)?\\s*:?|بلغة|لغة)\\s*c\\+\\+", RegexOption.IGNORE_CASE) to ProgrammingLanguage.CPP,
        Regex("\\b(?:c\\+\\+\\d*|cpp)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.CPP,
        Regex("(?:\\b(?:in|using|write\\s+in|lang(?:uage)?\\s*:?|بلغة|لغة)\\s*c#|\\bc#|\\bcsharp\\b)", RegexOption.IGNORE_CASE) to ProgrammingLanguage.CSHARP,
        Regex("\\b(?:in|using|write\\s+in|lang(?:uage)?\\s*:?|بلغة|لغة)\\s*typescript\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.TYPESCRIPT,
        Regex("\\btypescript\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.TYPESCRIPT,
        Regex("\\b(?:in|using|write\\s+in|lang(?:uage)?\\s*:?|بلغة|لغة)\\s*javascript\\b|\\bjavascript\\b|\\bnode\\.js\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.JAVASCRIPT,
        Regex("\\b(?:python3?|بايثون)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.PYTHON,
        Regex("\\b(?:kotlin|كوتلن)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.KOTLIN,
        Regex("\\b(?:swift|سويفت)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.SWIFT,
        Regex("\\b(?:java|جافا)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.JAVA,
        Regex("\\b(?:php|بي\\s*اتش\\s*بي)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.PHP,
        Regex("\\b(?:rust|رست|راست)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.RUST,
        Regex("\\b(?:golang|in\\s+go\\b|using\\s+go\\b|بلغة\\s+go\\b|لغة\\s+go\\b)", RegexOption.IGNORE_CASE) to ProgrammingLanguage.GO,
        Regex("(?:\\bin\\s+c\\b|\\busing\\s+c\\b|\\bwrite\\s+(?:a\\s+)?c\\s+(?:program|function|code)\\b|\\bبلغة\\s+c\\b|\\bلغة\\s+c\\b|\\bc99\\b|\\bc11\\b)", RegexOption.IGNORE_CASE) to ProgrammingLanguage.C,
        Regex("\\b(?:sql|mysql|postgresql|sqlite)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.SQL,
        Regex("\\b(?:html5?|css3?)\\b", RegexOption.IGNORE_CASE) to ProgrammingLanguage.HTML_CSS
    )

    fun detect(
        explicitHint: String? = null,
        text: String,
        codeBlocks: List<String> = emptyList()
    ): ProgrammingLanguage {
        val fromHint = ProgrammingLanguage.fromRaw(explicitHint)
        if (fromHint != ProgrammingLanguage.UNKNOWN) return fromHint

        val combined = buildString {
            appendLine(text)
            codeBlocks.forEach { appendLine(it) }
        }

        // 1. Explicit language mention in prompt
        for ((regex, lang) in EXPLICIT_PATTERNS) {
            if (regex.containsMatchIn(combined)) {
                return lang
            }
        }

        // 2. High-signal syntax signatures across all 12+ languages
        return detectBySyntax(combined)
    }

    fun detectBySyntax(source: String): ProgrammingLanguage {
        if (source.isBlank()) return ProgrammingLanguage.UNKNOWN

        val scores = mutableMapOf<ProgrammingLanguage, Int>()
        fun add(lang: ProgrammingLanguage, weight: Int) {
            scores[lang] = (scores[lang] ?: 0) + weight
        }

        // C++
        if ("#include <iostream>" in source || "std::" in source || "cout <<" in source || "cin >>" in source || "vector<" in source) {
            add(ProgrammingLanguage.CPP, 5)
        }
        // C
        if ("#include <stdio.h>" in source || "#include <stdlib.h>" in source || Regex("\\bprintf\\s*\\(").containsMatchIn(source) || Regex("\\bscanf\\s*\\(").containsMatchIn(source)) {
            add(ProgrammingLanguage.C, 4)
        }
        // C#
        if ("using System;" in source || "Console.WriteLine" in source || "static void Main(" in source || "namespace " in source && "Console." in source) {
            add(ProgrammingLanguage.CSHARP, 5)
        }
        // Java
        if ("System.out.print" in source || "public static void main" in source || "import java." in source || Regex("\\bpublic\\s+class\\s+\\w+").containsMatchIn(source)) {
            add(ProgrammingLanguage.JAVA, 5)
        }
        // Kotlin
        if (Regex("\\bfun\\s+\\w+\\s*\\(").containsMatchIn(source) || "val " in source && "println(" in source || "data class " in source || "fun main(" in source) {
            add(ProgrammingLanguage.KOTLIN, 5)
        }
        // Swift
        if (Regex("\\bfunc\\s+\\w+\\s*\\([^)]*\\)\\s*->").containsMatchIn(source) || "import Foundation" in source || "import SwiftUI" in source || "guard let " in source) {
            add(ProgrammingLanguage.SWIFT, 5)
        }
        // Rust
        if ("fn main()" in source || Regex("\\bfn\\s+\\w+\\s*\\(").containsMatchIn(source) || "println!(" in source || "let mut " in source || "Vec<" in source) {
            add(ProgrammingLanguage.RUST, 5)
        }
        // Go
        if ("package main" in source || "fmt.Print" in source || Regex("\\bfunc\\s+\\w+\\s*\\(").containsMatchIn(source) && ":=" in source) {
            add(ProgrammingLanguage.GO, 5)
        }
        // PHP
        if ("<?php" in source || Regex("\\$[a-zA-Z_]\\w*\\s*=").containsMatchIn(source) && ("echo " in source || "->" in source)) {
            add(ProgrammingLanguage.PHP, 5)
        }
        // Python
        if (Regex("^\\s*def\\s+\\w+\\s*\\([^)]*\\)\\s*:", setOf(RegexOption.MULTILINE)).containsMatchIn(source) ||
            "elif " in source ||
            "if __name__ ==" in source ||
            (Regex("\\bprint\\s*\\(").containsMatchIn(source) && !source.contains(";"))
        ) {
            add(ProgrammingLanguage.PYTHON, 5)
        }
        // TypeScript vs JavaScript
        if (Regex(":\\s*(?:number|string|boolean|void|any|unknown)\\b").containsMatchIn(source) ||
            Regex("\\binterface\\s+\\w+\\s*\\{").containsMatchIn(source) ||
            Regex("\\btype\\s+\\w+\\s*=").containsMatchIn(source)
        ) {
            add(ProgrammingLanguage.TYPESCRIPT, 5)
        }
        if ("console.log(" in source || "=>" in source || "document." in source || Regex("\\b(?:const|let|var)\\s+\\w+\\s*=").containsMatchIn(source)) {
            add(ProgrammingLanguage.JAVASCRIPT, 4)
        }
        // SQL
        if (Regex("\\bSELECT\\b.+\\bFROM\\b", RegexOption.IGNORE_CASE).containsMatchIn(source)) {
            add(ProgrammingLanguage.SQL, 4)
        }
        // HTML/CSS
        if ("<!DOCTYPE html>" in source || Regex("<(?:div|span|html|head|body|table|form)\\b", RegexOption.IGNORE_CASE).containsMatchIn(source)) {
            add(ProgrammingLanguage.HTML_CSS, 4)
        }

        return scores.maxByOrNull { it.value }?.takeIf { it.value >= 3 }?.key ?: ProgrammingLanguage.UNKNOWN
    }
}

/**
 * يحوّل النص الخام أو مخرجات الـ JSON إلى بنية StructuredProgrammingQuestion منظمة ويفحص الاكتمال.
 */
object ProgrammingQuestionStructurer {

    private val CODE_FENCE_REGEX = Regex("```[a-zA-Z0-9_+#-]*\\s*([\\s\\S]*?)```")
    private val CONSTRAINT_LINE_REGEX = Regex("(?:<=|>=|≤|≥|10\\^\\d+|O\\(|constraints?|القيود|الشروط|1\\s*<=)", RegexOption.IGNORE_CASE)

    fun fromExtractedQuestion(
        question: ExtractedQuestion,
        questionId: String,
        needsBetterCapture: Boolean = false,
        structuredJson: JSONObject? = null
    ): StructuredProgrammingQuestion {
        if (structuredJson != null) {
            return parseFromJson(
                json = structuredJson,
                fallbackQuestion = question,
                questionId = questionId,
                needsBetterCapture = needsBetterCapture
            )
        }

        val text = question.questionText.trim()
        val codeBlocks = CODE_FENCE_REGEX.findAll(text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val language = ProgrammingLanguageDetector.detect(text = text, codeBlocks = codeBlocks)
        val inputFormat = extractSection(text, listOf("Input Format", "Input:", "المدخلات:", "المعطيات:"))
        val outputFormat = extractSection(text, listOf("Output Format", "Output:", "المخرجات:", "الناتج المطلوب:"))
        val expectedBehavior = extractSection(text, listOf("Expected Behavior", "Task:", "المطلوب:", "السلوك المتوقع:"))
        val constraints = extractConstraints(text)
        val examples = extractExamples(text)
        val parts = extractPartLabels(text)
        val tables = extractMarkdownTables(text)
        val missing = detectMissingInformation(
            text = text,
            codeBlocks = codeBlocks,
            hasDiagramOrTable = question.hasDiagramOrTable,
            tables = tables,
            needsBetterCapture = needsBetterCapture
        )

        val candidate = StructuredProgrammingQuestion(
            questionId = questionId,
            contentFingerprint = "",
            number = question.number,
            title = extractTitle(text),
            problemStatement = text,
            inputFormat = inputFormat,
            outputFormat = outputFormat,
            constraints = constraints,
            examples = examples,
            expectedBehavior = expectedBehavior.ifBlank { inferExpectedBehavior(text, language) },
            requiredLanguage = language,
            codeBlocks = codeBlocks,
            tables = tables,
            diagramsSummary = if (question.hasDiagramOrTable && tables.isEmpty()) "يحتوي السؤال على صورة أو مخطط مرتبط بالنص" else "",
            isMultiPart = question.isMultiStep || parts.size > 1,
            partsLabels = parts,
            isManualInput = question.isManualInput,
            isComplete = missing.isEmpty() && !needsBetterCapture,
            missingInformation = missing,
            rawQuestionText = text
        )
        return candidate.copy(contentFingerprint = computeFingerprint(candidate))
    }

    private fun parseFromJson(
        json: JSONObject,
        fallbackQuestion: ExtractedQuestion,
        questionId: String,
        needsBetterCapture: Boolean
    ): StructuredProgrammingQuestion {
        val rawText = fallbackQuestion.questionText.trim()
        val problemStatement = json.optString("problemStatement", "").trim().ifBlank { rawText }
        val inputFormat = json.optString("inputFormat", "").trim()
        val outputFormat = json.optString("outputFormat", "").trim()
        val expectedBehavior = json.optString("expectedBehavior", "").trim()
        val explicitLang = json.optString("requiredLanguage", "").trim()
        val diagramsSummary = json.optString("diagramsSummary", "").trim()
        val title = json.optString("title", "").trim().ifBlank { extractTitle(problemStatement) }

        val constraints = mutableListOf<String>()
        val constraintsArr = json.optJSONArray("constraints")
        if (constraintsArr != null) {
            for (i in 0 until constraintsArr.length()) {
                constraintsArr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { constraints.add(it) }
            }
        } else {
            val singleConstraint = json.optString("constraints", "").trim()
            if (singleConstraint.isNotEmpty() && singleConstraint != "[]") {
                constraints.add(singleConstraint)
            }
        }

        val examples = mutableListOf<QuestionExample>()
        val exArr = json.optJSONArray("examples")
        if (exArr != null) {
            for (i in 0 until exArr.length()) {
                val obj = exArr.optJSONObject(i) ?: continue
                val inp = obj.optString("input", "").trim()
                val out = obj.optString("output", "").trim()
                val exp = obj.optString("explanation", "").trim()
                if (inp.isNotEmpty() || out.isNotEmpty()) {
                    examples.add(QuestionExample(inp, out, exp))
                }
            }
        }

        val codeBlocks = mutableListOf<String>()
        val codeArr = json.optJSONArray("codeBlocks")
        if (codeArr != null) {
            for (i in 0 until codeArr.length()) {
                codeArr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { codeBlocks.add(it) }
            }
        }
        if (codeBlocks.isEmpty()) {
            CODE_FENCE_REGEX.findAll(rawText).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }
                .forEach { codeBlocks.add(it) }
        }

        val tables = mutableListOf<QuestionTableData>()
        val tablesArr = json.optJSONArray("tables")
        if (tablesArr != null) {
            for (i in 0 until tablesArr.length()) {
                val tObj = tablesArr.optJSONObject(i) ?: continue
                val caption = tObj.optString("caption", "").trim()
                val headers = readStringList(tObj.optJSONArray("headers"))
                val rows = mutableListOf<List<String>>()
                val rowsArr = tObj.optJSONArray("rows")
                if (rowsArr != null) {
                    for (r in 0 until rowsArr.length()) {
                        val rowArr = rowsArr.optJSONArray(r)
                        if (rowArr != null) {
                            rows.add(readStringList(rowArr))
                        }
                    }
                }
                if (headers.isNotEmpty() || rows.isNotEmpty()) {
                    tables.add(QuestionTableData(headers, rows, caption))
                }
            }
        }
        if (tables.isEmpty()) {
            tables.addAll(extractMarkdownTables(rawText))
        }

        val missing = mutableListOf<String>()
        val missingArr = json.optJSONArray("missingInformation")
        if (missingArr != null) {
            for (i in 0 until missingArr.length()) {
                missingArr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { missing.add(it) }
            }
        }

        val detectedLang = ProgrammingLanguageDetector.detect(
            explicitHint = explicitLang,
            text = "$problemStatement\n$expectedBehavior\n$rawText",
            codeBlocks = codeBlocks
        )

        val heuristicMissing = detectMissingInformation(
            text = rawText,
            codeBlocks = codeBlocks,
            hasDiagramOrTable = fallbackQuestion.hasDiagramOrTable,
            tables = tables,
            needsBetterCapture = needsBetterCapture,
            diagramsSummary = diagramsSummary
        )
        val combinedMissing = (missing + heuristicMissing).distinct()
        val jsonComplete = if (json.has("isComplete")) json.optBoolean("isComplete", true) else true
        val parts = extractPartLabels(rawText)

        val candidate = StructuredProgrammingQuestion(
            questionId = questionId,
            contentFingerprint = "",
            number = fallbackQuestion.number,
            title = title,
            problemStatement = problemStatement,
            inputFormat = inputFormat.ifBlank { extractSection(rawText, listOf("Input Format", "Input:", "المدخلات:")) },
            outputFormat = outputFormat.ifBlank { extractSection(rawText, listOf("Output Format", "Output:", "المخرجات:")) },
            constraints = if (constraints.isNotEmpty()) constraints else extractConstraints(rawText),
            examples = if (examples.isNotEmpty()) examples else extractExamples(rawText),
            expectedBehavior = expectedBehavior.ifBlank { inferExpectedBehavior(problemStatement, detectedLang) },
            requiredLanguage = detectedLang,
            codeBlocks = codeBlocks,
            tables = tables,
            diagramsSummary = diagramsSummary,
            isMultiPart = fallbackQuestion.isMultiStep || parts.size > 1,
            partsLabels = parts,
            isManualInput = fallbackQuestion.isManualInput,
            isComplete = jsonComplete && !needsBetterCapture && combinedMissing.isEmpty(),
            missingInformation = combinedMissing,
            rawQuestionText = rawText
        )
        return candidate.copy(contentFingerprint = computeFingerprint(candidate))
    }

    fun computeFingerprint(q: StructuredProgrammingQuestion): String {
        val normalized = buildString {
            append(q.number)
            append('|').append(q.requiredLanguage.canonicalId)
            append('|').append(normalizeText(q.problemStatement))
            append('|').append(normalizeText(q.inputFormat))
            append('|').append(normalizeText(q.outputFormat))
            append('|').append(q.constraints.joinToString(",") { normalizeText(it) })
            append('|').append(q.codeBlocks.joinToString(";") { it.trim() })
            append('|').append(q.examples.joinToString(";") { "${it.input.trim()}=>${it.output.trim()}" })
            append('|').append(q.tables.joinToString(";") { it.headers.joinToString(",") + ":" + it.rows.flatten().joinToString(",") })
            append('|').append(normalizeText(q.diagramsSummary))
        }
        val hash = normalized.fold(1125899906842597L) { acc, ch -> acc * 31L + ch.code }
        return "cf_${q.number}_${java.lang.Long.toUnsignedString(hash, 36)}"
    }

    internal fun detectMissingInformation(
        text: String,
        codeBlocks: List<String>,
        hasDiagramOrTable: Boolean,
        tables: List<QuestionTableData>,
        needsBetterCapture: Boolean,
        diagramsSummary: String = ""
    ): List<String> {
        val missing = mutableListOf<String>()
        if (needsBetterCapture) {
            missing.add("جزء من نص السؤال أو الكود مقصوص أو غير واضح")
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            missing.add("نص السؤال غير ظاهر")
            return missing
        }
        // Unclosed code fence (truncated code on screen)
        val fenceCount = Regex("```").findAll(trimmed).count()
        if (fenceCount % 2 != 0) {
            missing.add("مقطع الكود مقطوع في أسفل الشاشة")
        }
        // Explicit truncation markers at end of visible text
        if (trimmed.endsWith("...") || trimmed.endsWith("…")) {
            missing.add("نص السؤال منتهٍ بعلامة قطع (...)")
        }
        // Mentions constraints/examples/diagram that aren't included yet
        if (Regex("(?:shown\\s+below|following\\s+table|في\\s+الشكل\\s+التالي|في\\s+الجدول\\s+التالي)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) &&
            hasDiagramOrTable &&
            tables.isEmpty() &&
            diagramsSummary.isBlank()
        ) {
            missing.add("الجدول أو الرسم المرتبط بالسؤال غير مكتمل الظهور")
        }
        for (code in codeBlocks) {
            if (!AnswerValidator().hasBalancedDelimiters(code)) {
                missing.add("مقطع الكود الظاهر غير مكتمل الأقواس")
                break
            }
        }
        return missing.distinct()
    }

    private fun extractTitle(text: String): String {
        val firstLine = text.lines().firstOrNull { it.trim().isNotEmpty() }?.trim().orEmpty()
        return if (firstLine.length <= 72) firstLine else firstLine.take(69) + "..."
    }

    private fun extractSection(text: String, labels: List<String>): String {
        val lines = text.lines()
        for (i in lines.indices) {
            val line = lines[i].trim()
            val matchedLabel = labels.firstOrNull { line.startsWith(it, ignoreCase = true) }
            if (matchedLabel != null) {
                val afterColon = line.substring(matchedLabel.length).trim().trimStart(':').trim()
                if (afterColon.isNotEmpty()) return afterColon
                val nextNonEmpty = lines.drop(i + 1).firstOrNull { it.trim().isNotEmpty() }?.trim().orEmpty()
                if (nextNonEmpty.isNotEmpty()) return nextNonEmpty
            }
        }
        return ""
    }

    private fun extractConstraints(text: String): List<String> {
        return text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && CONSTRAINT_LINE_REGEX.containsMatchIn(it) && it.length <= 160 }
            .distinct()
            .take(6)
    }

    private fun extractExamples(text: String): List<QuestionExample> {
        val examples = mutableListOf<QuestionExample>()
        val ioRegex = Regex(
            "(?:Input|الدخل)\\s*[:=]\\s*([^\\n]+)\\s*(?:\\n|\\s+)(?:Output|Expected|الخرج|الناتج)\\s*[:=]\\s*([^\\n]+)",
            RegexOption.IGNORE_CASE
        )
        for (m in ioRegex.findAll(text)) {
            examples.add(
                QuestionExample(
                    input = m.groupValues[1].trim(),
                    output = m.groupValues[2].trim()
                )
            )
        }
        return examples
    }

    private fun extractPartLabels(text: String): List<String> {
        val regex = Regex("(?:^|\\n)\\s*(?:Part\\s*[A-Z0-9]+|Task\\s*\\d+|الجزء\\s*\\d+|[A-C]\\)|\\d+\\))", RegexOption.IGNORE_CASE)
        return regex.findAll(text).map { it.value.trim() }.distinct().toList()
    }

    private fun extractMarkdownTables(text: String): List<QuestionTableData> {
        val pipeLines = text.lines().map { it.trim() }.filter { it.contains("|") && it.count { ch -> ch == '|' } >= 2 }
        if (pipeLines.size < 2) return emptyList()
        val parsedRows = pipeLines
            .filterNot { line -> line.replace("|", "").replace("-", "").replace(":", "").trim().isEmpty() }
            .map { line ->
                line.trim('|').split('|').map { it.trim() }
            }
        if (parsedRows.isEmpty()) return emptyList()
        return listOf(
            QuestionTableData(
                headers = parsedRows.first(),
                rows = parsedRows.drop(1)
            )
        )
    }

    private fun inferExpectedBehavior(text: String, language: ProgrammingLanguage): String {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            "output" in lower || "print" in lower || "ناتج" in lower || "يطبع" in lower ->
                "تحديد الناتج الدقيق أو تصحيح السلوك البرمجي (${language.displayName})"
            "return" in lower || "function" in lower || "method" in lower || "دالة" in lower ->
                "كتابة دالة/حل صحيح يطابق المطلوب والقيود (${language.displayName})"
            "time complexity" in lower || "big o" in lower || "تعقيد" in lower ->
                "حساب التعقيد أو كتابة الحل الأمثل (${language.displayName})"
            else -> "حل السؤال البرمجي بدقة (${language.displayName})"
        }
    }

    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { idx ->
            arr.optString(idx, "").trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun normalizeText(s: String): String =
        BubbleStateBus.sanitizeAnswerValue(s, preserveNewlines = false)
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
}
