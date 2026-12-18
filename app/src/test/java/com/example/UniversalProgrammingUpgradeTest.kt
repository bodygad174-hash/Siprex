package com.example

import android.graphics.Bitmap
import com.example.ai.AIErrorClassifier
import com.example.ai.AIOrchestrator
import com.example.ai.AiProviderError
import com.example.ai.AnswerDecisionEngine
import com.example.ai.AnswerValidator
import com.example.ai.CodeSandboxRunner
import com.example.ai.CodeSolutionVerifier
import com.example.ai.DecisionOutcome
import com.example.ai.ExtractedQuestion
import com.example.ai.FormattedProgrammingSolution
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.IndependentVerifier
import com.example.ai.MultiFrameQuestionAssembler
import com.example.ai.OpenRouterChatRequest
import com.example.ai.OpenRouterChatResponse
import com.example.ai.OpenRouterHttpException
import com.example.ai.OpenRouterProvider
import com.example.ai.OpenRouterTransport
import com.example.ai.OpenRouterUsage
import com.example.ai.ParallelCandidate
import com.example.ai.ParallelFallbackExecution
import com.example.ai.ParallelFallbackFailedException
import com.example.ai.PipelineMetrics
import com.example.ai.PrimaryVisionAndSolveClient
import com.example.ai.ProgrammingLanguage
import com.example.ai.ProgrammingLanguageDetector
import com.example.ai.ProgrammingQuestionStructurer
import com.example.ai.ProviderKind
import com.example.ai.QuestionCategory
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuestionExample
import com.example.ai.QuestionLifecycleState
import com.example.ai.QuestionSessionManager
import com.example.ai.QuestionStateDecision
import com.example.ai.QuickDetectionResult
import com.example.ai.SandboxExecutionResult
import com.example.ai.ScreenImagePreprocessor
import com.example.ai.ScreenScanResult
import com.example.ai.SessionTransitionPolicy
import com.example.ai.UserAnswerCheck
import com.example.ai.VerificationMode
import com.example.service.BubbleDisplayMode
import com.example.service.BubbleStateBus
import com.example.service.OrderedBubbleAnswer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UniversalProgrammingUpgradeTest {

    private val assistant = GeminiTrainingAssistant()

    @Before
    fun resetBus() {
        BubbleStateBus.hideForNoQuestion()
    }

    // 1. سؤال قصير بلغة C++
    @Test
    fun `scenario 01 short C++ question auto-detects language and verifies solution`() = runBlocking {
        val detectionJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_cpp_sum",
              "primaryCategory": "PROGRAMMING",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": "Write a C++ function int add(int a, int b) that returns the sum of two integers.",
                  "isManualInput": true,
                  "requiredLanguage": "C++",
                  "inputFormat": "Two integers a and b",
                  "outputFormat": "Integer sum a + b",
                  "examples": [{"input": "2 3", "output": "5"}]
                }
              ]
            }
        """.trimIndent()
        val detection = assistant.parseDetectionResponse(detectionJson)
        assertTrue(detection.readSucceeded)
        val structured = detection.questions.first().structured
        assertNotNull(structured)
        assertEquals(ProgrammingLanguage.CPP, structured?.requiredLanguage)

        val cppSolution = """
            int add(int a, int b) {
                return a + b;
            }
        """.trimIndent()
        val solveJson = """
            {
              "traceCheck": "Syntax valid, returns exact sum.",
              "approachIdea": "جمع العددين مباشرة وإرجاع النتيجة",
              "briefExplanation": "الدالة تجمع المعاملين وتعيد الناتج.",
              "timeComplexity": "O(1)",
              "spaceComplexity": "O(1)",
              "language": "C++",
              "hasUncertainInfo": false,
              "userAnswerCheck": "NONE",
              "isCurrentQuestionAnswered": false,
              "answers": [{"number": 1, "shortAnswer": ${org.json.JSONObject.quote(cppSolution)}, "isManualInput": true, "copyValue": ${org.json.JSONObject.quote(cppSolution)}}]
            }
        """.trimIndent()
        val scan = assistant.parseScreenScanResponse(solveJson, detection.questionId)
        val (report, codeReport) = AnswerValidator().verifyProgrammingCandidate(detection.questions, scan)

        assertTrue(report.isValid)
        assertNotNull(codeReport)
        assertTrue(codeReport!!.passed)
        assertEquals(ProgrammingLanguage.CPP, codeReport.detectedLanguage)
        assertEquals(VerificationMode.ANALYTICAL, codeReport.verificationMode)

        BubbleStateBus.showOrderedAnswers(scan.answers, detection.questionId, scan.formattedSolution)
        val bubble = BubbleStateBus.state.value
        assertTrue(bubble.shortAnswerText.contains("1. فكرة الحل:"))
        assertTrue(bubble.shortAnswerText.contains("2. الكود النهائي (C++):"))
        assertTrue(bubble.shortAnswerText.contains("تحليلياً"))
        assertEquals(cppSolution, bubble.copyPayload)
    }

    // 2. سؤال طويل بلغة Python مع قيود وأمثلة متعددة
    @Test
    fun `scenario 02 long Python question validates indentation and O(n) efficiency against 10^5 constraint`() = runBlocking {
        val longPrompt = buildString {
            appendLine("Given an array of integers nums and an integer target in Python 3,")
            appendLine("return indices of the two numbers such that they add up to target.")
            appendLine("Input Format: nums list and target integer")
            appendLine("Output Format: list of two indices")
            appendLine("Constraints: 2 <= len(nums) <= 10^5")
            appendLine("Input: [2, 7, 11, 15], target = 9")
            appendLine("Output: [0, 1]")
        }
        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_py_twosum",
              "primaryCategory": "PROGRAMMING",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": ${org.json.JSONObject.quote(longPrompt)},
                  "isManualInput": true,
                  "hasDiagramOrTable": false,
                  "isMultiStep": true
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(detection.readSucceeded)
        val structured = detection.questions.first().structured!!
        assertEquals(ProgrammingLanguage.PYTHON, structured.requiredLanguage)
        assertTrue(structured.constraints.any { it.contains("10^5") })

        val optimalPython = """
            def two_sum(nums, target):
                seen = {}
                for i, val in enumerate(nums):
                    need = target - val
                    if need in seen:
                        return [seen[need], i]
                    seen[val] = i
                return []
        """.trimIndent()
        val scan = ScreenScanResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            isCurrentQuestionAnswered = false,
            userAnswerCheck = UserAnswerCheck.NONE,
            detectedUserInput = "",
            answers = listOf(OrderedBubbleAnswer(1, optimalPython, optimalPython, true, optimalPython)),
            questionFingerprint = detection.questionId
        )
        val (report, codeReport) = AnswerValidator().verifyProgrammingCandidate(detection.questions, scan)
        assertTrue(report.isValid)
        assertTrue(codeReport!!.passed)
        assertTrue(codeReport.syntaxOk)
        assertTrue(codeReport.constraintsEfficiencyOk)
    }

    // 3. سؤال Java مع كود وناتج
    @Test
    fun `scenario 03 Java question with code block and output trace detects JAVA and solves accurately`() = runBlocking {
        val javaCode = """
            public class Main {
                public static void main(String[] args) {
                    int[] arr = {1, 2, 3, 4};
                    int sum = 0;
                    for (int n : arr) {
                        sum += n;
                    }
                    System.out.println(sum);
                }
            }
        """.trimIndent()
        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_java_trace",
              "primaryCategory": "PROGRAMMING",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": ${org.json.JSONObject.quote("What is printed by the following code?\n```java\n$javaCode\n```")},
                  "isManualInput": false,
                  "requiredLanguage": "Java",
                  "codeBlocks": [${org.json.JSONObject.quote(javaCode)}]
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(detection.readSucceeded)
        assertEquals(ProgrammingLanguage.JAVA, detection.questions.first().structured?.requiredLanguage)

        val outputAnswer = ScreenScanResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            isCurrentQuestionAnswered = false,
            userAnswerCheck = UserAnswerCheck.NONE,
            detectedUserInput = "",
            answers = listOf(OrderedBubbleAnswer(1, "10", null, false, "10")),
            questionFingerprint = detection.questionId
        )
        val (report, codeReport) = AnswerValidator().verifyProgrammingCandidate(detection.questions, outputAnswer)
        assertTrue(report.isValid)
        assertTrue(codeReport!!.passed)
        assertEquals("10", outputAnswer.answers.first().shortText)
    }

    // 4. سؤال متعدد الأجزاء (تجميع إطارات التمرير دون تكرار أو قطع)
    @Test
    fun `scenario 04 multi-part scrolled question assembles in order without duplicate lines`() {
        val assembler = MultiFrameQuestionAssembler()

        val part1 = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_multi_part",
              "needsBetterCapture": true,
              "questions": [
                {
                  "number": 1,
                  "questionText": "Array Partition Challenge\nPart 1: Sort the array in ascending order.\nPart 2: Sum elements at even indices...",
                  "isManualInput": true,
                  "isMultiStep": true,
                  "requiredLanguage": "Kotlin",
                  "isComplete": false,
                  "missingInformation": ["أمثلة الاختبار والقيود"]
                }
              ]
            }
            """.trimIndent()
        )
        val step1 = assembler.assemble(previous = null, incoming = part1)
        assertFalse(step1.completeness.isComplete)
        assertTrue(step1.completeness.userPromptArabic?.contains("تمرير الشاشة") == true)

        val part2 = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_multi_part",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": "Part 2: Sum elements at even indices\nConstraints: 1 <= n <= 10^4\nInput: [1, 4, 3, 2]\nOutput: 4",
                  "isManualInput": true,
                  "isMultiStep": true,
                  "requiredLanguage": "Kotlin",
                  "constraints": ["1 <= n <= 10^4"],
                  "examples": [{"input": "[1, 4, 3, 2]", "output": "4"}],
                  "isComplete": true
                }
              ]
            }
            """.trimIndent()
        )

        val step2 = assembler.assemble(previous = step1.detection, incoming = part2)
        assertTrue(step2.isContinuationOfPrevious)
        assertTrue(step2.completeness.isComplete)
        assertTrue(step2.detection.readSucceeded)
        val mergedText = step2.detection.questions.first().questionText
        assertTrue(mergedText.contains("Array Partition Challenge"))
        assertTrue(mergedText.contains("Constraints: 1 <= n <= 10^4"))
        // يجب ألا يتكرر السطر المتداخل مرتين
        assertEquals(1, Regex("Sum elements at even indices").findAll(mergedText).count())
    }

    // 5. سؤال يحتوي على صورة أو رسم تخطيطي
    @Test
    fun `scenario 05 question with diagram or image preserves diagramsSummary in structured prompt`() {
        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_tree_diagram",
              "primaryCategory": "DIAGRAM_IMAGE",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": "Find the inorder traversal of the binary tree shown in the diagram.",
                  "isManualInput": false,
                  "hasDiagramOrTable": true,
                  "diagramsSummary": "Binary tree: root=4, left=2(left=1,right=3), right=6(left=5,right=7)",
                  "requiredLanguage": "C++"
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(detection.readSucceeded)
        val q = detection.questions.first()
        assertTrue(q.hasDiagramOrTable)
        val prompt = AIOrchestrator.buildSolvePromptText(detection, activeQuestionHint = null)
        assertTrue(prompt.contains("Diagram / Image Context: Binary tree: root=4"))
        assertTrue(prompt.contains("Required Programming Language: C++"))
    }

    // 6. سؤال يحتوي على جدول
    @Test
    fun `scenario 06 question with markdown table parses table structure and includes it in prompt and fingerprint`() {
        val tableQuestion = """
            Given the complexity table below, determine the output of algorithm B for N=1000:
            | Algorithm | Time | Space |
            | --- | --- | --- |
            | Algo A | O(n^2) | O(1) |
            | Algo B | O(n log n) | O(n) |
        """.trimIndent()
        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_table_1",
              "primaryCategory": "DIAGRAM_IMAGE",
              "needsBetterCapture": false,
              "questions": [
                {
                  "number": 1,
                  "questionText": ${org.json.JSONObject.quote(tableQuestion)},
                  "isManualInput": false,
                  "hasDiagramOrTable": true
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(detection.readSucceeded)
        val structured = detection.questions.first().structured!!
        assertEquals(1, structured.tables.size)
        assertEquals(listOf("Algorithm", "Time", "Space"), structured.tables.first().headers)
        assertEquals(2, structured.tables.first().rows.size)

        val promptBlock = structured.toStructuredPromptBlock()
        assertTrue(promptBlock.contains("Table 1"))
        assertTrue(promptBlock.contains("Algo B | O(n log n) | O(n)"))
    }

    // 7. سؤال تتغيّر فيه الشاشة أثناء القراءة (إلغاء النتيجة القديمة ومنع الكتابة فوق الأحدث)
    @Test
    fun `scenario 07 screen changing mid-read cancels old pipeline and prevents stale overwrite`() = runBlocking {
        var generation = 1
        val readStarted = CompletableDeferred<Unit>()
        val allowReadFinish = CompletableDeferred<Unit>()
        var solveInvokedForStale = false

        val jobOld = CoroutineScope(Dispatchers.Unconfined).let { scope ->
            var res: ScreenScanResult? = null
            val j = scope.launch {
                res = assistant.runThreeStagePipeline(
                    quickDetection = QuickDetectionResult(true, false, "q_old_screen"),
                    readFn = {
                        readStarted.complete(Unit)
                        allowReadFinish.await()
                        QuestionDetectionResult(
                            hasProgrammingQuestion = true,
                            readSucceeded = true,
                            isKeyboardOpen = false,
                            questionId = "q_old_screen",
                            questions = listOf(ExtractedQuestion(1, "Old screen question?"))
                        )
                    },
                    solveFn = {
                        solveInvokedForStale = true
                        error("Should never solve stale generation")
                    },
                    onDetected = { if (generation == 1) BubbleStateBus.showQuestionDetected(it) },
                    onReadingSucceeded = { if (generation == 1) BubbleStateBus.showQuestionReadingSucceeded(it) },
                    onSolving = { if (generation == 1) BubbleStateBus.showSolving(it) },
                    onAnswerReady = { id, r -> if (generation == 1) BubbleStateBus.showOrderedAnswers(r.answers, id) },
                    onError = { id, msg -> if (generation == 1) BubbleStateBus.showError(msg, id) },
                    isCurrent = { generation == 1 }
                )
            }
            readStarted.await()
            // المستخدم انتقل لشاشة سؤال أحدث أثناء قراءة السؤال القديم
            generation = 2
            BubbleStateBus.showQuestionDetected("q_new_screen")
            BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "NEW_RES")), "q_new_screen")
            allowReadFinish.complete(Unit)
            j.join()
            res
        }

        assertNull(jobOld)
        assertFalse(solveInvokedForStale)
        assertEquals("q_new_screen", BubbleStateBus.state.value.activeQuestionId)
        assertEquals("الحل: س1 NEW_RES", BubbleStateBus.state.value.shortAnswerText)
    }

    // 8. سؤالان متتاليان مختلفان — عدم خلطهما أبداً
    @Test
    fun `scenario 08 two consecutive different questions never mix in assembler or session manager`() {
        val assembler = MultiFrameQuestionAssembler()
        val session = QuestionSessionManager()

        val q1 = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q1",
              "needsBetterCapture": false,
              "questions": [
                {"number": 1, "questionText": "Reverse a linked list in Go\npackage main", "isManualInput": true, "requiredLanguage": "Go"}
              ]
            }
            """.trimIndent()
        )
        val a1 = assembler.assemble(null, q1)
        assertFalse(a1.isContinuationOfPrevious)
        val d1 = session.evaluateIncomingQuestion(
            questionId = a1.detection.questionId,
            contentFingerprint = a1.detection.questions.first().structured!!.contentFingerprint,
            isComplete = true
        )
        assertTrue(d1 is QuestionStateDecision.ProceedNewQuestion)
        session.markCompleted(a1.detection.questionId, a1.detection.questions.first().structured!!.contentFingerprint)

        val q2 = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q1",
              "needsBetterCapture": false,
              "questions": [
                {"number": 1, "questionText": "Check palindrome string in Rust\nfn is_pal(s: &str) -> bool", "isManualInput": true, "requiredLanguage": "Rust"}
              ]
            }
            """.trimIndent()
        )
        val a2 = assembler.assemble(a1.detection, q2)
        assertFalse("Completely different second question must not be merged", a2.isContinuationOfPrevious)
        assertFalse(a2.detection.questions.first().questionText.contains("linked list"))
        assertEquals(ProgrammingLanguage.RUST, a2.detection.questions.first().structured?.requiredLanguage)

        val d2 = session.evaluateIncomingQuestion(
            questionId = a2.detection.questionId,
            contentFingerprint = a2.detection.questions.first().structured!!.contentFingerprint,
            isComplete = true
        )
        assertTrue(d2 is QuestionStateDecision.ProceedNewQuestion)
    }

    // 9. سؤال مكرر نفس المحتوى — وإعادة المعالجة عند تغيّر المحتوى الحقيقي فقط
    @Test
    fun `scenario 09 duplicate question is skipped while genuine content change reprocesses cleanly`() {
        val manager = QuestionSessionManager(transitionPolicy = SessionTransitionPolicy.CANCEL_SUPERSEDED)
        val qA = ProgrammingQuestionStructurer.fromExtractedQuestion(
            ExtractedQuestion(1, "Print factorial of 5 in C#"),
            questionId = "q_csharp_1"
        )
        val firstDecision = manager.evaluateIncomingQuestion(
            questionId = "q_csharp_1",
            contentFingerprint = qA.contentFingerprint,
            isComplete = true
        )
        assertTrue(firstDecision is QuestionStateDecision.ProceedNewQuestion)
        assertEquals(QuestionLifecycleState.SOLVING, manager.currentLifecycleState())

        val cached = ScreenScanResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            isCurrentQuestionAnswered = false,
            userAnswerCheck = UserAnswerCheck.NONE,
            detectedUserInput = "",
            answers = listOf(OrderedBubbleAnswer(1, "120")),
            questionFingerprint = qA.contentFingerprint
        )
        manager.cacheVerifiedSolution("q_csharp_1", cached)

        // تكرار نفس السؤال تماماً -> SkipDuplicateOrCompleted مع إرجاع النتيجة المخزنة
        val dupDecision = manager.evaluateIncomingQuestion(
            questionId = "q_csharp_1",
            contentFingerprint = qA.contentFingerprint,
            isComplete = true
        )
        assertTrue(dupDecision is QuestionStateDecision.SkipDuplicateOrCompleted)
        assertEquals("120", (dupDecision as QuestionStateDecision.SkipDuplicateOrCompleted).cachedResult?.answers?.first()?.shortText)

        // تغيّر فعلي في نص السؤال تحت نفس رقم الـ ID -> ReprocessContentChanged
        val qAModified = ProgrammingQuestionStructurer.fromExtractedQuestion(
            ExtractedQuestion(1, "Print factorial of 6 in C#"),
            questionId = "q_csharp_1"
        )
        val changedDecision = manager.evaluateIncomingQuestion(
            questionId = "q_csharp_1",
            contentFingerprint = qAModified.contentFingerprint,
            isComplete = true
        )
        assertTrue(changedDecision is QuestionStateDecision.ReprocessContentChanged)
    }

    // 10. سؤال بمعلومات ناقصة — يرفض الحل ويطلب إظهار الجزء الناقص بدلاً من الاختراع
    @Test
    fun `scenario 10 incomplete question blocks solving and shows missing-info prompt without fabrication`() = runBlocking {
        var solveCalled = false
        var missingPromptShown: String? = null

        val result = assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(true, false, "q_cut_off"),
            readFn = {
                assistant.parseDetectionResponse(
                    """
                    {
                      "hasProgrammingQuestion": true,
                      "isKeyboardOpen": false,
                      "questionId": "q_cut_off",
                      "needsBetterCapture": true,
                      "questions": [
                        {
                          "number": 1,
                          "questionText": "Write a Swift function to compute:\n```swift\nfunc solve(arr: [Int]) -> Int {\n  // cut off...",
                          "isManualInput": true,
                          "requiredLanguage": "Swift",
                          "isComplete": false,
                          "missingInformation": ["نهاية تعريف الدالة والقيود مقصوصة"]
                        }
                      ]
                    }
                    """.trimIndent()
                )
            },
            solveFn = {
                solveCalled = true
                error("Must not solve incomplete question")
            },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id, r.formattedSolution) },
            onError = { id, msg -> BubbleStateBus.showError(msg, id) },
            onMissingInfo = { id, msg ->
                missingPromptShown = msg
                BubbleStateBus.showMissingInfoPrompt(id, msg)
            },
            isCurrent = { true }
        )

        assertNull(result)
        assertFalse(solveCalled)
        val promptText = missingPromptShown.orEmpty()
        assertTrue(promptText.contains("غير مكتمل") || promptText.contains("تمرير الشاشة"))
        assertEquals(BubbleDisplayMode.QUESTION_READING, BubbleStateBus.state.value.displayMode)
        assertEquals("", BubbleStateBus.state.value.copyPayload)
    }

    // 11. انقطاع الشبكة أثناء الحل — تصنيف NetworkError وتحويل/معالجة آمنة دون انهيار
    @Test
    fun `scenario 11 network loss during solve triggers NetworkError failover gracefully`() = runBlocking {
        val networkErr = AIErrorClassifier.classifyBlocking(IOException("Software caused connection abort"))
        assertTrue(networkErr is AiProviderError.NetworkError)
        assertTrue(AIErrorClassifier.isEligibleForParallelFailover(networkErr))

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw IOException("Network unreachable during primary solve")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    throw IOException("Network unreachable during fallback solve")
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val detection = QuestionDetectionResult(
            hasProgrammingQuestion = true,
            readSucceeded = true,
            isKeyboardOpen = false,
            questionId = "cf_net_loss",
            questions = listOf(ExtractedQuestion(1, "What is 5 + 5 in PHP? echo 5 + 5;"))
        )

        var caughtFailure: ParallelFallbackFailedException? = null
        try {
            orchestrator.solveQuestions(detection)
        } catch (e: ParallelFallbackFailedException) {
            caughtFailure = e
        }
        assertNotNull(caughtFailure)
        assertTrue(caughtFailure!!.primaryError is AiProviderError.NetworkError)
        assertTrue(caughtFailure.hydrogenError is AiProviderError.NetworkError)
        assertTrue(caughtFailure.astraError is AiProviderError.NetworkError)
        assertTrue(orchestrator.status.value.lastPrimaryError is AiProviderError.NetworkError)
        assertTrue(AIErrorClassifier.diagnosticMessageArabic(caughtFailure.primaryError).contains("الشبكة"))
    }

    // 12. تعطل أحد النماذج المتوازية — استمرار النظام بالنموذج السليم بعد التحقق
    @Test
    fun `scenario 12 when one parallel model fails surviving model solution is verified and returned`() = runBlocking {
        val phpCode = """
            <?php
            function square(int ${'$'}n): int {
                return ${'$'}n * ${'$'}n;
            }
            ?>
        """.trimIndent()

        val orchestrator = AIOrchestrator(
            primaryClient = object : PrimaryVisionAndSolveClient {
                override suspend fun quickDetect(screenshot: Bitmap) = error("unused")
                override suspend fun readQuestions(screenshot: Bitmap, knownQuestionId: String) = error("unused")
                override suspend fun solveQuestions(detection: QuestionDetectionResult, activeQuestionHint: String?): ScreenScanResult {
                    throw OpenRouterHttpException(429, null, "QUOTA", "Quota exhausted")
                }
            },
            openRouterTransport = object : OpenRouterTransport {
                override suspend fun chatCompletion(request: OpenRouterChatRequest, multimodalImageDataUrl: String?, timeoutMs: Long): OpenRouterChatResponse {
                    if (request.model == OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN) {
                        throw OpenRouterHttpException(503, null, "UPSTREAM_DOWN", "Hydrogen unavailable")
                    }
                    val json = """
                        {
                          "traceCheck": "PHP 8 syntax and types verified",
                          "approachIdea": "تربيع العدد وإرجاعه مباشرة",
                          "briefExplanation": "تستقبل الدالة عدداً صحيحاً وتعيد مربعه.",
                          "timeComplexity": "O(1)",
                          "spaceComplexity": "O(1)",
                          "language": "PHP",
                          "hasUncertainInfo": false,
                          "userAnswerCheck": "NONE",
                          "isCurrentQuestionAnswered": false,
                          "answers": [{"number": 1, "shortAnswer": ${org.json.JSONObject.quote(phpCode)}, "isManualInput": true, "copyValue": ${org.json.JSONObject.quote(phpCode)}}]
                        }
                    """.trimIndent()
                    return OpenRouterChatResponse(request.model, json, OpenRouterUsage(15, 30, 45, 0.002))
                }
            },
            parseQuickFn = assistant::parseQuickDetectionResponse,
            parseDetectFn = assistant::parseDetectionResponse,
            parseSolveFn = assistant::parseScreenScanResponse,
            metrics = PipelineMetrics()
        )

        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_php_sq",
              "primaryCategory": "PROGRAMMING",
              "needsBetterCapture": false,
              "questions": [
                {"number": 1, "questionText": "Write a PHP function square(int ${'$'}n): int", "isManualInput": true, "requiredLanguage": "PHP"}
              ]
            }
            """.trimIndent()
        )

        val res = orchestrator.solveQuestions(detection)
        assertTrue(res.verified)
        assertEquals(phpCode, res.answers.first().copyValue)
        assertEquals(ProgrammingLanguage.PHP, res.verificationReport?.detectedLanguage)
    }

    // 13. اختلاف نموذجين في الحل — الحسم التحقيقي وعرض إجابة نهائية واحدة فقط
    @Test
    fun `scenario 13 disagreement between parallel models triggers verifier and returns exactly ONE final answer`() = runBlocking {
        val detection = assistant.parseDetectionResponse(
            """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_ts_disagree",
              "primaryCategory": "PROGRAMMING",
              "needsBetterCapture": false,
              "questions": [
                {"number": 1, "questionText": "What does const x: number = [1,2,3].reduce((a,b)=>a+b, 0); log in TypeScript?", "isManualInput": false, "requiredLanguage": "TypeScript"}
              ]
            }
            """.trimIndent()
        )

        val candA = ParallelCandidate(
            modelId = OpenRouterProvider.MODEL_OPENROUTER_HYDROGEN,
            providerKind = ProviderKind.OPENROUTER_HYDROGEN,
            rawResponse = "{}",
            parsedResult = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "5")), detection.questionId),
            latencyMs = 100L,
            usage = OpenRouterUsage()
        )
        val candB = ParallelCandidate(
            modelId = OpenRouterProvider.MODEL_OPENROUTER_GPT_ASTRA,
            providerKind = ProviderKind.OPENROUTER_GPT_ASTRA,
            rawResponse = "{}",
            parsedResult = ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "6")), detection.questionId),
            latencyMs = 120L,
            usage = OpenRouterUsage()
        )

        var verifierCalled = false
        val engine = AnswerDecisionEngine(
            validator = AnswerValidator(),
            independentVerifier = IndependentVerifier { _, _, _ ->
                verifierCalled = true
                ScreenScanResult(true, false, false, UserAnswerCheck.NONE, "", listOf(OrderedBubbleAnswer(1, "6")), detection.questionId, explanation = "1+2+3=6")
            }
        )

        val outcome = engine.decide(
            questions = detection.questions,
            execution = ParallelFallbackExecution(candA, candB, hydrogenError = null, astraError = null)
        )
        assertTrue(verifierCalled)
        assertTrue(outcome is DecisionOutcome.VerifiedSingleAnswer)
        val verified = outcome as DecisionOutcome.VerifiedSingleAnswer
        assertEquals(1, verified.answers.size)
        assertEquals("6", verified.answers.first().shortText)
        assertEquals("INDEPENDENT_TIEBREAKER_VERIFIED", verified.confidenceLabel)
    }

    // 14. فحص الكود قبل الاعتماد: نجاح + فشل + التحقق من الـ 12 لغة + التمييز بين التحقق التحليلي وSandbox
    @Test
    fun `scenario 14 code verification passes valid code across 12 languages rejects broken or inefficient code and distinguishes Sandbox mode`() = runBlocking {
        // أ) كشف تلقائي لـ 12 لغة برمجة على الأقل
        val languageSamples = mapOf(
            ProgrammingLanguage.C to "Write in C: #include <stdio.h>\nint main(){ printf(\"hi\"); return 0; }",
            ProgrammingLanguage.CPP to "Solve in C++: #include <iostream>\nstd::cout << 1;",
            ProgrammingLanguage.CSHARP to "Write in C#: Console.WriteLine(42);",
            ProgrammingLanguage.JAVA to "In Java: public class Test { public static void main(String[] args){} }",
            ProgrammingLanguage.PYTHON to "In Python:\ndef solve(x):\n    return x + 1",
            ProgrammingLanguage.JAVASCRIPT to "In JavaScript: console.log([1,2].length);",
            ProgrammingLanguage.TYPESCRIPT to "In TypeScript: interface Node { val: number; }",
            ProgrammingLanguage.KOTLIN to "In Kotlin: fun sum(a: Int, b: Int) = a + b",
            ProgrammingLanguage.SWIFT to "In Swift: func greet(name: String) -> String { return name }",
            ProgrammingLanguage.PHP to "<?php \$x = 5; echo \$x; ?>",
            ProgrammingLanguage.GO to "package main\nfunc main() { fmt.Println(1) }",
            ProgrammingLanguage.RUST to "fn main() { println!(\"hello\"); }"
        )
        assertTrue(languageSamples.size >= 12)
        languageSamples.forEach { (expectedLang, prompt) ->
            assertEquals(expectedLang, ProgrammingLanguageDetector.detect(text = prompt))
        }

        val verifier = CodeSolutionVerifier()
        val structuredQ = ProgrammingQuestionStructurer.fromExtractedQuestion(
            ExtractedQuestion(
                1,
                "Given array of size n <= 10^5, return max pair sum in Python.\nConstraints: 1 <= n <= 10^5\nOutput: integer",
                isManualInput = true
            ),
            questionId = "cf_verify_py"
        )

        // ب) نجاح التحقق التحليلي لكود سليم + تصريح صريح بعدم توفر Sandbox
        val goodPython = """
            def max_pair_sum(nums):
                nums.sort()
                return nums[-1] + nums[-2]
        """.trimIndent()
        val goodReport = verifier.verifySolution(structuredQ, goodPython, isCodeAnswer = true)
        assertTrue(goodReport.passed)
        assertEquals(VerificationMode.ANALYTICAL, goodReport.verificationMode)
        assertTrue(goodReport.verificationDisclosureArabic.contains("تحليلياً"))

        // ج) رفض كود بقوس غير متوازن أو كود بـ TODO أو لغة خاطئة أو O(n^2) مع قيد 10^5
        val syntaxBroken = "def f(nums):\n    return (nums[0] + nums[1]"
        val repSyntax = verifier.verifySolution(structuredQ, syntaxBroken, isCodeAnswer = true)
        assertFalse(repSyntax.passed)
        assertFalse(repSyntax.syntaxOk)
        assertTrue("unbalanced_syntax_delimiters" in repSyntax.issues)

        val stubCode = "def max_pair_sum(nums):\n    # TODO implement\n    pass"
        val repStub = verifier.verifySolution(structuredQ, stubCode, isCodeAnswer = true)
        assertFalse(repStub.passed)
        assertTrue("incomplete_code_stub" in repStub.issues)

        val wrongLangCode = "#include <iostream>\nint solve() { return 0; }"
        val repWrongLang = verifier.verifySolution(structuredQ, wrongLangCode, isCodeAnswer = true)
        assertFalse(repWrongLang.passed)
        assertTrue(repWrongLang.issues.any { it.startsWith("language_mismatch") })

        val slowQuadraticPython = """
            def max_pair_sum(nums):
                best = 0
                for i in range(len(nums)):
                    for j in range(i + 1, len(nums)):
                        best = max(best, nums[i] + nums[j])
                return best
        """.trimIndent()
        val repSlow = verifier.verifySolution(structuredQ, slowQuadraticPython, isCodeAnswer = true)
        assertFalse(repSlow.passed)
        assertFalse(repSlow.constraintsEfficiencyOk)
        assertTrue("complexity_exceeds_constraints" in repSlow.issues)

        // د) وضع Server Sandbox عند تفعيله يتحول صراحة إلى SANDBOX
        val sandboxVerifier = CodeSolutionVerifier(
            sandboxRunner = object : CodeSandboxRunner {
                override suspend fun runTestsInServerSandbox(
                    language: ProgrammingLanguage,
                    code: String,
                    examples: List<QuestionExample>
                ): SandboxExecutionResult = SandboxExecutionResult.Executed(allTestsPassed = true, details = "2/2 passed")
            }
        )
        val qWithEx = structuredQ.copy(examples = listOf(QuestionExample("[1, 2, 3]", "5")))
        val sandboxReport = sandboxVerifier.verifySolution(qWithEx, goodPython, isCodeAnswer = true)
        assertTrue(sandboxReport.passed)
        assertEquals(VerificationMode.SANDBOX, sandboxReport.verificationMode)
        assertTrue(sandboxReport.verificationDisclosureArabic.contains("Sandbox"))

        // هـ) التحقق من أن قص الشاشة يحفظ الخصوصية بقص شريط الحالة/التنقل ولا يتعطل
        val rawBmp = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        val cropped = ScreenImagePreprocessor.cropContentViewport(rawBmp)
        assertNotEquals(rawBmp.height, cropped.height)
        assertTrue(cropped.height < rawBmp.height)
        cropped.recycle()
        rawBmp.recycle()
    }
}
