package com.example

import com.example.ai.ExtractedQuestion
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.ModelRouter
import com.example.ai.ModelRouterConfig
import com.example.ai.ModelTier
import com.example.ai.PipelineMetrics
import com.example.ai.PipelineTimingSample
import com.example.ai.QuestionCategory
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuickDetectionResult
import com.example.ai.ScreenScanResult
import com.example.ai.UserAnswerCheck
import com.example.service.BubbleDisplayMode
import com.example.service.BubbleStateBus
import com.example.service.FloatingBubbleService
import com.example.service.OrderedBubbleAnswer
import androidx.test.core.app.ApplicationProvider
import com.example.service.PipelinePhase
import com.example.service.SessionPreferences
import com.google.firebase.ai.type.ThinkingLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AssistantRegressionTest {

    @Before
    fun resetBus() {
        BubbleStateBus.hideForNoQuestion()
    }

    // 1 + 2 + 3: تسلسل المراحل الثلاث (اكتشاف قبل الحل -> تأكيد القراءة -> الحل النهائي)
    @Test
    fun `two-stage pipeline shows detected and reading confirmation BEFORE solve completes`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        val events = mutableListOf<String>()
        var modeDuringSolve: BubbleDisplayMode? = null

        val result = assistant.runTwoStagePipeline(
            detectFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = true,
                    isKeyboardOpen = false,
                    questionId = "q_js_1",
                    questions = listOf(ExtractedQuestion(1, "let x = 2 + 3; console.log(x);"))
                )
            },
            solveFn = {
                modeDuringSolve = BubbleStateBus.state.value.displayMode
                events.add("solving_in_progress")
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.NONE,
                    detectedUserInput = "",
                    answers = listOf(OrderedBubbleAnswer(1, "5")),
                    questionFingerprint = "q_js_1"
                )
            },
            onDetected = { id ->
                events.add("detected:$id")
                BubbleStateBus.showQuestionDetected(id)
            },
            onReadingSucceeded = { id ->
                events.add("reading:$id")
                BubbleStateBus.showQuestionReadingSucceeded(id)
            },
            onSolving = { id ->
                events.add("solving:$id")
                BubbleStateBus.showSolving(id)
            },
            onAnswerReady = { id, solved ->
                events.add("answer:$id")
                BubbleStateBus.showOrderedAnswers(solved.answers, id)
            },
            onError = { id, msg ->
                events.add("error:$id:$msg")
                BubbleStateBus.showError(msg, id)
            },
            isCurrent = { true }
        )

        assertEquals(
            listOf("detected:q_js_1", "reading:q_js_1", "solving:q_js_1", "solving_in_progress", "answer:q_js_1"),
            events
        )
        assertEquals(BubbleDisplayMode.HIDDEN, modeDuringSolve)
        assertEquals(BubbleDisplayMode.ANSWER_READY, BubbleStateBus.state.value.displayMode)
        assertEquals(PipelinePhase.SOLUTION_READY, BubbleStateBus.state.value.pipelinePhase)
        assertEquals("الحل: س1 5", BubbleStateBus.state.value.shortAnswerText)
        assertEquals("5", result?.answers?.first()?.shortText)
    }

    // 4: سؤال جديد يلغي معالجة السؤال القديم ولا يعرض نتيجته متأخراً
    @Test
    fun `newer question prevents stale older result from overwriting bubble`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        var currentGen = 1

        // إظهار السؤال الأحدث أولاً (الجيل 2)
        currentGen = 2
        BubbleStateBus.showQuestionDetected("q_new")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "NEW_ANSWER")), "q_new")

        // محاولة إكمال معالجة السؤال الأقدم (الجيل 1) — يجب إلغاؤها وعدم استبدال q_new
        val staleResult = assistant.runTwoStagePipeline(
            detectFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = true,
                    isKeyboardOpen = false,
                    questionId = "q_old",
                    questions = listOf(ExtractedQuestion(1, "old question"))
                )
            },
            solveFn = {
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.NONE,
                    detectedUserInput = "",
                    answers = listOf(OrderedBubbleAnswer(1, "OLD_STALE_ANSWER")),
                    questionFingerprint = "q_old"
                )
            },
            onDetected = { if (currentGen == 1) BubbleStateBus.showQuestionDetected(it) },
            onReadingSucceeded = { if (currentGen == 1) BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { if (currentGen == 1) BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> if (currentGen == 1) BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { id, msg -> if (currentGen == 1) BubbleStateBus.showError(msg, id) },
            isCurrent = { currentGen == 1 }
        )

        assertEquals(null, staleResult)
        assertEquals("q_new", BubbleStateBus.state.value.activeQuestionId)
        assertEquals("الحل: س1 NEW_ANSWER", BubbleStateBus.state.value.shortAnswerText)
    }

    // 5: عدم تكرار مراحل الفقاعة للسؤال نفسه
    @Test
    fun `showQuestionDetected is idempotent for same active questionId`() {
        BubbleStateBus.showQuestionDetected("q_same")
        val tick1 = BubbleStateBus.state.value.updateTick
        BubbleStateBus.showQuestionDetected("q_same")
        val tick2 = BubbleStateBus.state.value.updateTick
        assertEquals(tick1, tick2)
        assertEquals(BubbleDisplayMode.QUESTION_DETECTED, BubbleStateBus.state.value.displayMode)
    }

    // 6: فشل قراءة السؤال لا ينتج إجابة مختلقة
    @Test
    fun `failed question reading shows ERROR and never fabricates an answer`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        var solveCalled = false

        val result = assistant.runTwoStagePipeline(
            detectFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = false,
                    isKeyboardOpen = false,
                    questionId = "q_blurry",
                    questions = emptyList(),
                    errorMessage = "تعذّر قراءة نص السؤال بوضوح"
                )
            },
            solveFn = {
                solveCalled = true
                error("solve should not be called when read failed")
            },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { id, msg -> BubbleStateBus.showError(msg, id) },
            isCurrent = { true }
        )

        assertFalse(solveCalled)
        assertEquals(null, result)
        assertEquals(BubbleDisplayMode.ERROR, BubbleStateBus.state.value.displayMode)
        assertEquals("", BubbleStateBus.state.value.copyPayload)
    }

    // 7: الإجابات الطويلة والأكواد متعددة الأسطر لا تُقتطع
    @Test
    fun `showOrderedAnswers preserves full long and multi-line code answers`() {
        val code = "const items = [1, 2, 3];\nitems.push(4);\nconsole.log(items.length);"
        BubbleStateBus.showOrderedAnswers(
            listOf(
                OrderedBubbleAnswer(
                    number = 1,
                    shortText = code,
                    codeSnippet = code,
                    isManualInput = true,
                    copyValue = code
                )
            ),
            questionId = "q_code"
        )
        val state = BubbleStateBus.state.value
        assertEquals("الحل: س1 $code", state.shortAnswerText)
        assertEquals(code, state.copyPayload)
    }

    // 8: الأسئلة المتجاورة تظهر مرتبة (حتى لو وصلت غير مرتبة أو أكثر من 4)
    @Test
    fun `showOrderedAnswers sorts side-by-side questions and preserves all of them`() {
        val unordered = listOf(
            OrderedBubbleAnswer(3, "30"),
            OrderedBubbleAnswer(1, "10"),
            OrderedBubbleAnswer(5, "50"),
            OrderedBubbleAnswer(2, "20"),
            OrderedBubbleAnswer(4, "40")
        )
        BubbleStateBus.showOrderedAnswers(unordered, "q_multi")
        val state = BubbleStateBus.state.value
        assertEquals("الحل: س1 10 | س2 20 | س3 30 | س4 40 | س5 50", state.shortAnswerText)
        assertEquals("س1 10 | س2 20 | س3 30 | س4 40 | س5 50", state.copyPayload)
    }

    // 9: أخطاء الشبكة وTimeout لا تسبب حلقات إعادة محاولة لا نهائية
    @Test
    fun `executeWithRetryAndFallback bounds retries with exponential backoff and stops on permanent error`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        val delays = mutableListOf<Long>()
        var primaryCalls = 0
        var fallbackCalls = 0

        val recovered = assistant.executeWithRetryAndFallback(
            maxPrimaryAttempts = 3,
            baseRetryDelayMs = 400L,
            primaryCall = {
                primaryCalls++
                throw IllegalStateException("503 overloaded")
            },
            fallbackCall = {
                fallbackCalls++
                "fallback-ok"
            },
            delayFn = { delays.add(it) },
            isTransient = { true }
        )
        assertEquals("fallback-ok", recovered)
        assertEquals(3, primaryCalls)
        assertEquals(1, fallbackCalls)
        assertEquals(listOf(400L, 800L), delays)

        // Permanent error fails fast with zero retries/fallback
        primaryCalls = 0
        fallbackCalls = 0
        var failedFast = false
        try {
            assistant.executeWithRetryAndFallback(
                maxPrimaryAttempts = 3,
                baseRetryDelayMs = 400L,
                primaryCall = {
                    primaryCalls++
                    throw IllegalArgumentException("403 forbidden")
                },
                fallbackCall = {
                    fallbackCalls++
                    "never"
                },
                delayFn = {},
                isTransient = { false }
            )
        } catch (_: IllegalArgumentException) {
            failedFast = true
        }
        assertTrue(failedFast)
        assertEquals(1, primaryCalls)
        assertEquals(0, fallbackCalls)

        // CancellationException rethrown immediately
        primaryCalls = 0
        fallbackCalls = 0
        var cancelled = false
        try {
            assistant.executeWithRetryAndFallback(
                maxPrimaryAttempts = 3,
                baseRetryDelayMs = 400L,
                primaryCall = {
                    primaryCalls++
                    throw CancellationException("cancelled")
                },
                fallbackCall = {
                    fallbackCalls++
                    "never"
                },
                delayFn = {},
                isTransient = { true }
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(1, primaryCalls)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun `sanitizeAnswerValue preserves decimals arrays and arithmetic values`() {
        assertEquals("0.25", BubbleStateBus.sanitizeAnswerValue("0.25"))
        assertEquals("3.60", BubbleStateBus.sanitizeAnswerValue("3.60"))
        assertEquals("1.25", BubbleStateBus.sanitizeAnswerValue("1.25"))
        assertEquals("[1, 2, 3]", BubbleStateBus.sanitizeAnswerValue("[1, 2, 3]"))
        assertEquals("-12", BubbleStateBus.sanitizeAnswerValue("-12"))
        assertEquals("60", BubbleStateBus.sanitizeAnswerValue("3 • 60"))
        assertEquals("60", BubbleStateBus.sanitizeAnswerValue("الاختيار 3 (60)"))
    }

    @Test
    fun `verifyUserAnswer independently classifies CORRECT WRONG and UNKNOWN`() {
        val assistant = GeminiTrainingAssistant()
        assertEquals(UserAnswerCheck.CORRECT, assistant.verifyUserAnswer("Alex_9", "Alex_9", UserAnswerCheck.WRONG, isManualCodeInput = true))
        assertEquals(UserAnswerCheck.CORRECT, assistant.verifyUserAnswer("3.60", "3.6", UserAnswerCheck.WRONG))
        assertEquals(UserAnswerCheck.WRONG, assistant.verifyUserAnswer("Alex_9", "alex_9", UserAnswerCheck.CORRECT, isManualCodeInput = true))
        assertEquals(UserAnswerCheck.CORRECT, assistant.verifyUserAnswer("Paris", "  paris ", UserAnswerCheck.WRONG, isManualCodeInput = false))
        assertEquals(UserAnswerCheck.UNKNOWN, assistant.verifyUserAnswer("60", "", UserAnswerCheck.UNKNOWN))
    }

    @Test
    fun `parseDetectionResponse and parseScreenScanResponse handle invalid JSON safely`() {
        val assistant = GeminiTrainingAssistant()
        val badDetect = assistant.parseDetectionResponse("{bad json")
        assertFalse(badDetect.readSucceeded)
        assertFalse(badDetect.hasProgrammingQuestion)

        val badSolve = assistant.parseScreenScanResponse("{bad json")
        assertEquals(UserAnswerCheck.UNKNOWN, badSolve.userAnswerCheck)
        assertTrue(badSolve.answers.isEmpty())
    }

    @Test
    fun `computeExponentialBackoffMs grows exponentially and caps at 32s`() {
        assertEquals(1_000L, FloatingBubbleService.computeExponentialBackoffMs(1))
        assertEquals(2_000L, FloatingBubbleService.computeExponentialBackoffMs(2))
        assertEquals(4_000L, FloatingBubbleService.computeExponentialBackoffMs(3))
        assertEquals(8_000L, FloatingBubbleService.computeExponentialBackoffMs(4))
        assertEquals(16_000L, FloatingBubbleService.computeExponentialBackoffMs(5))
        assertEquals(32_000L, FloatingBubbleService.computeExponentialBackoffMs(6))
        assertEquals(32_000L, FloatingBubbleService.computeExponentialBackoffMs(10))
    }

    // 10: مرحلة الاكتشاف تظهر فوراً قبل اكتمال قراءة نص السؤال
    @Test
    fun `three-stage pipeline shows QUESTION_DETECTED BEFORE question text reading completes`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        var modeDuringRead: BubbleDisplayMode? = null
        var modeDuringSolve: BubbleDisplayMode? = null
        val order = mutableListOf<String>()

        val quick = QuickDetectionResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            questionId = "q_instant_1",
            quickDetectDurationMs = 120L
        )

        val result = assistant.runThreeStagePipeline(
            quickDetection = quick,
            readFn = { q ->
                modeDuringRead = BubbleStateBus.state.value.displayMode
                order.add("reading_text:${q.questionId}")
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = true,
                    isKeyboardOpen = false,
                    questionId = q.questionId,
                    questions = listOf(ExtractedQuestion(1, "console.log(2 * 4);"))
                )
            },
            solveFn = { d ->
                modeDuringSolve = BubbleStateBus.state.value.displayMode
                order.add("solving_text_only:${d.questionId}")
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.NONE,
                    detectedUserInput = "",
                    answers = listOf(OrderedBubbleAnswer(1, "8")),
                    questionFingerprint = d.questionId
                )
            },
            onDetected = { id ->
                order.add("detected:$id")
                BubbleStateBus.showQuestionDetected(id)
            },
            onReadingSucceeded = { id ->
                order.add("read_ok:$id")
                BubbleStateBus.showQuestionReadingSucceeded(id)
            },
            onSolving = { id ->
                order.add("solving_stage:$id")
                BubbleStateBus.showSolving(id)
            },
            onAnswerReady = { id, solved ->
                order.add("answer:$id")
                BubbleStateBus.showOrderedAnswers(solved.answers, id)
            },
            onError = { id, msg ->
                order.add("error:$id:$msg")
                BubbleStateBus.showError(msg, id)
            },
            isCurrent = { true }
        )

        assertEquals(BubbleDisplayMode.QUESTION_DETECTED, modeDuringRead)
        assertEquals(BubbleDisplayMode.HIDDEN, modeDuringSolve)
        assertEquals(
            listOf(
                "detected:q_instant_1",
                "reading_text:q_instant_1",
                "read_ok:q_instant_1",
                "solving_stage:q_instant_1",
                "solving_text_only:q_instant_1",
                "answer:q_instant_1"
            ),
            order
        )
        assertEquals("8", result?.answers?.first()?.shortText)
    }

    // 11: جميع المراحل المتتابعة تصل بالترتيب عبر BubbleStateBus.events دون تخطي ومع إخفاء الفقاعة تماماً أثناء الحل
    @Test
    fun `BubbleStateBus events enforce exact visibility lifecycle and hide completely while solving`() = runBlocking {
        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            BubbleStateBus.events.take(4).toList()
        }

        BubbleStateBus.showQuestionDetected("q_stream_1")
        BubbleStateBus.showQuestionReadingSucceeded("q_stream_1")
        BubbleStateBus.showSolving("q_stream_1")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "42")), "q_stream_1")

        val states = collected.await()
        assertEquals(
            listOf(
                BubbleDisplayMode.QUESTION_DETECTED,
                BubbleDisplayMode.QUESTION_READING,
                BubbleDisplayMode.HIDDEN,
                BubbleDisplayMode.ANSWER_READY
            ),
            states.map { it.displayMode }
        )
        assertEquals(
            listOf(
                PipelinePhase.DETECTED,
                PipelinePhase.READING_CONFIRMED,
                PipelinePhase.SOLVING,
                PipelinePhase.SOLUTION_READY
            ),
            states.map { it.pipelinePhase }
        )
        assertEquals(listOf(true, true, false, true), states.map { it.isQuestionVisible })
        assertEquals("تم اكتشاف سؤال برمجة", states[0].shortAnswerText)
        assertEquals("تمت قراءة السؤال بنجاح", states[1].shortAnswerText)
        assertEquals("", states[2].shortAnswerText)
        assertEquals("الحل: س1 42", states[3].shortAnswerText)
    }

    // 12: إطار غير مهم بدون سؤال برمجة لا يلغي سؤالاً نشطاً صالحاً
    @Test
    fun `non-question frame does not cancel active valid question`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "ACTIVE_VALID")), "q_active")

        var readCalled = false
        var solveCalled = false
        val result = assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(
                hasProgrammingQuestion = false,
                isKeyboardOpen = false,
                questionId = "",
                quickDetectDurationMs = 50L
            ),
            readFn = {
                readCalled = true
                error("read should not run for non-question frame")
            },
            solveFn = {
                solveCalled = true
                error("solve should not run for non-question frame")
            },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { id, msg -> BubbleStateBus.showError(msg, id) },
            isCurrent = { true }
        )

        assertEquals(null, result)
        assertFalse(readCalled)
        assertFalse(solveCalled)
        assertEquals("q_active", BubbleStateBus.state.value.activeQuestionId)
        assertEquals("الحل: س1 ACTIVE_VALID", BubbleStateBus.state.value.shortAnswerText)

        assertFalse(
            FloatingBubbleService.shouldCancelActiveQuestion(
                hasProgrammingQuestion = false,
                newQuestionId = "",
                activeQuestionId = "q_active"
            )
        )
        assertFalse(
            FloatingBubbleService.shouldCancelActiveQuestion(
                hasProgrammingQuestion = true,
                newQuestionId = "q_active",
                activeQuestionId = "q_active"
            )
        )
        assertTrue(
            FloatingBubbleService.shouldCancelActiveQuestion(
                hasProgrammingQuestion = true,
                newQuestionId = "q_different",
                activeQuestionId = "q_active"
            )
        )
    }

    // 13: الإخفاء بعد عرض الحل يُبقي المراقبة الخلفية نشطة، وتنبيه الخطأ مؤقت بدون تكرار لنفس المحاولة
    @Test
    fun `hideAndMonitorAnswer keeps background monitoring active and wrong alert avoids duplicates`() {
        BubbleStateBus.showQuestionDetected("q_mon_1")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "42")), "q_mon_1")
        BubbleStateBus.hideAndMonitorAnswer("q_mon_1")

        val monitoringState = BubbleStateBus.state.value
        assertEquals(BubbleDisplayMode.HIDDEN, monitoringState.displayMode)
        assertFalse(monitoringState.isQuestionVisible)
        assertEquals(PipelinePhase.MONITORING_ANSWER, monitoringState.pipelinePhase)
        assertEquals("q_mon_1", monitoringState.activeQuestionId)
        assertEquals("", monitoringState.shortAnswerText)

        // منع تكرار نفس الإجابة الخاطئة والسماح بالإجابة الجديدة فقط
        assertFalse(FloatingBubbleService.shouldShowWrongAnswerAlert("", ""))
        assertTrue(FloatingBubbleService.shouldShowWrongAnswerAlert("24", ""))
        assertFalse(FloatingBubbleService.shouldShowWrongAnswerAlert("24", "24"))
        assertTrue(FloatingBubbleService.shouldShowWrongAnswerAlert("40", "24"))

        // نص تنبيه الخطأ المؤقت
        BubbleStateBus.showWrongAnswerAlert(
            expectedDisplay = "42",
            copyPayload = "42",
            isManualInput = false,
            explanation = "الناتج من جمع 40 + 2",
            questionId = "q_mon_1"
        )
        val alertState = BubbleStateBus.state.value
        assertEquals(BubbleDisplayMode.WRONG_ALERT, alertState.displayMode)
        assertTrue(alertState.isQuestionVisible)
        assertEquals(PipelinePhase.MONITORING_ANSWER, alertState.pipelinePhase)
        assertEquals("إجابتك غلط، الإجابة الصحيحة هي: 42\nالناتج من جمع 40 + 2", alertState.shortAnswerText)

        // إخفاء تنبيه الخطأ يعيد الحالة للمراقبة الخفية
        BubbleStateBus.hideAndMonitorAnswer("q_mon_1")
        assertEquals(BubbleDisplayMode.HIDDEN, BubbleStateBus.state.value.displayMode)
        assertEquals(PipelinePhase.MONITORING_ANSWER, BubbleStateBus.state.value.pipelinePhase)
    }

    // 14: الإجابة الصحيحة تُكمل السؤال داخلياً بصمت دون إظهار الفقاعة أو أي رسالة نجاح
    @Test
    fun `markQuestionCompleted hides bubble silently with no success message`() {
        BubbleStateBus.showQuestionDetected("q_done_1")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "true")), "q_done_1")
        BubbleStateBus.markQuestionCompleted("q_done_1")

        val doneState = BubbleStateBus.state.value
        assertEquals(BubbleDisplayMode.HIDDEN, doneState.displayMode)
        assertFalse(doneState.isQuestionVisible)
        assertEquals(PipelinePhase.COMPLETED, doneState.pipelinePhase)
        assertEquals("", doneState.shortAnswerText)
        assertEquals("", doneState.stageMessage)
        assertEquals("", doneState.copyPayload)
    }

    // 15: ModelRouter يختار النماذج المُتحقق منها ويمنع MINIMAL غير المدعوم على hydrogen/argon
    @Test
    fun `ModelRouter selects verified models enforces safe thinking levels and routes adaptively`() {
        val router = ModelRouter()
        val quick = router.selectForQuickDetection()
        assertEquals(ModelTier.LIGHTWEIGHT, quick.tier)
        assertEquals(ModelRouterConfig.MODEL_FLASH_LITE, quick.primary.modelId)
        assertEquals(ThinkingLevel.MINIMAL, quick.primary.thinkingLevel)

        val extract = router.selectForExtraction()
        assertEquals(ModelTier.PRIMARY_MULTIMODAL, extract.tier)
        assertEquals(ModelRouterConfig.MODEL_HYDROGEN, extract.primary.modelId)
        assertEquals(ThinkingLevel.LOW, extract.primary.thinkingLevel)

        val standard = router.selectForSolving(QuestionCategory.MULTIPLE_CHOICE)
        assertEquals(ModelTier.PRIMARY_MULTIMODAL, standard.tier)
        assertEquals(ModelRouterConfig.MODEL_HYDROGEN, standard.primary.modelId)
        assertFalse(standard.shouldVerify)

        val debug = router.selectForSolving(QuestionCategory.CODE_DEBUGGING)
        assertEquals(ModelTier.ADVANCED_REASONING, debug.tier)
        assertTrue(debug.shouldVerify)
        assertEquals(ThinkingLevel.MEDIUM, debug.primary.thinkingLevel)

        // منع ThinkingLevel.MINIMAL على النماذج التي ترفضه بـ HTTP 400
        assertEquals(ThinkingLevel.LOW, router.safeThinkingLevel(ModelRouterConfig.MODEL_HYDROGEN, ThinkingLevel.MINIMAL))
        assertEquals(ThinkingLevel.LOW, router.safeThinkingLevel(ModelRouterConfig.MODEL_ARGON, ThinkingLevel.MINIMAL))
        assertEquals(ThinkingLevel.MINIMAL, router.safeThinkingLevel(ModelRouterConfig.MODEL_FLASH_LITE, ThinkingLevel.MINIMAL))

        // تفعيل Blaze يوجّه التصعيد إلى gemini-4-argon
        val blazeRouter = ModelRouter(ModelRouterConfig(enableBlazeReasoningModel = true))
        val blazeDecision = blazeRouter.selectForSolving(QuestionCategory.MATHEMATICS, isMultiStep = true)
        assertEquals(ModelRouterConfig.MODEL_ARGON, blazeDecision.primary.modelId)
        assertTrue(blazeDecision.primary.requiresBlazeBilling)

        // تأكيد أن gemini-4-neon ليس ضمن القائمة المعتمدة
        assertFalse("gemini-4-neon" in ModelRouterConfig.VERIFIED_FIREBASE_AI_MODELS)
    }

    // 16: قواعد التصعيد الحتمية لا تعتمد على درجة ثقة عشوائية
    @Test
    fun `ModelRouter shouldEscalate uses deterministic signals only`() {
        val router = ModelRouter()
        val good = ScreenScanResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            isCurrentQuestionAnswered = false,
            userAnswerCheck = UserAnswerCheck.NONE,
            detectedUserInput = "",
            answers = listOf(OrderedBubbleAnswer(1, "42")),
            questionFingerprint = "q1"
        )
        assertFalse(router.shouldEscalate(good, QuestionCategory.MATHEMATICS))
        assertTrue(router.shouldEscalate(good.copy(hasUncertainInfo = true), QuestionCategory.MATHEMATICS))
        assertTrue(router.shouldEscalate(good.copy(answers = emptyList()), QuestionCategory.PROGRAMMING))
        assertFalse(router.shouldEscalate(good.copy(answers = emptyList(), escalated = true), QuestionCategory.PROGRAMMING))
    }

    // 17: PipelineMetrics يحسب المتوسط والوسيط وp95 بدقة
    @Test
    fun `PipelineMetrics calculates average median p95 and counters accurately`() {
        val metrics = PipelineMetrics()
        listOf(1000L, 2000L, 3000L, 4000L, 10000L).forEachIndexed { idx, ms ->
            metrics.recordSample(
                PipelineTimingSample(
                    totalDurationMs = ms,
                    modelUsed = if (idx < 4) ModelRouterConfig.MODEL_HYDROGEN else ModelRouterConfig.MODEL_FLASH_LITE,
                    usedFallback = idx == 4
                )
            )
        }
        metrics.recordDuplicateSkip()
        metrics.recordExtractionFailure()
        metrics.recordVerificationFailure()

        val snap = metrics.snapshot()
        assertEquals(5, snap.sampleCount)
        assertEquals(4000.0, snap.averageMs, 0.01)
        assertEquals(3000L, snap.medianMs)
        assertEquals(10000L, snap.p95Ms)
        assertEquals(4, snap.modelUsage[ModelRouterConfig.MODEL_HYDROGEN])
        assertEquals(1, snap.fallbackCount)
        assertEquals(1, snap.duplicateSkips)
        assertEquals(1, snap.extractionFailures)
        assertEquals(1, snap.verificationFailures)
    }

    // 18: استخراج متعدد الفئات وكشف الصورة غير الواضحة دون اختلاق إجابة
    @Test
    fun `parseDetectionResponse handles math diagram categories and unreadable questions safely`() {
        val assistant = GeminiTrainingAssistant()
        val unreadableJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_blurry_math",
              "primaryCategory": "MATHEMATICS",
              "needsBetterCapture": true,
              "questions": [
                {"number": 1, "questionText": "Solve 2x + ? = 10", "isManualInput": true, "hasDiagramOrTable": true, "isMultiStep": true}
              ]
            }
        """.trimIndent()
        val unreadable = assistant.parseDetectionResponse(unreadableJson)
        assertFalse(unreadable.readSucceeded)
        assertTrue(unreadable.needsBetterCapture)
        assertEquals(QuestionCategory.MATHEMATICS, unreadable.primaryCategory)
        assertTrue(unreadable.questions.first().hasDiagramOrTable)
        assertTrue(unreadable.questions.first().isMultiStep)

        val solveJson = """
            {
              "traceCheck": "2x + 4 = 10 => x = 3",
              "explanation": "بطرح 4 ثم القسمة على 2",
              "hasUncertainInfo": false,
              "userAnswerCheck": "WRONG",
              "detectedUserInput": "5",
              "isCurrentQuestionAnswered": true,
              "answers": [{"number": 1, "shortAnswer": "3", "isManualInput": true, "copyValue": "3"}]
            }
        """.trimIndent()
        val solved = assistant.parseScreenScanResponse(solveJson, "q_math_1")
        assertEquals("بطرح 4 ثم القسمة على 2", solved.explanation)
        assertFalse(solved.hasUncertainInfo)
        assertEquals(UserAnswerCheck.WRONG, solved.userAnswerCheck)
        assertEquals("3", solved.answers.first().shortText)
    }

    // 19: لا يُطلق تنبيه الخطأ قبل تأكيد الإرسال وثبات الإجابة عبر فحصين متتاليين
    @Test
    fun `isReliableWrongSubmission prevents premature alerts during typing and requires confirmation`() {
        // إجابة غير مرسلة / قيد الكتابة
        val unsubmitted = FloatingBubbleService.isReliableWrongSubmission(
            isCurrentQuestionAnswered = false,
            detectedUserInput = "12",
            lastAlertedAttempt = "",
            pendingAttempt = "12"
        )
        assertFalse(unsubmitted.first)
        assertEquals("", unsubmitted.second)

        // أول رصد لإجابة مرسلة خاطئة -> انتظار تأكيد ثاني قبل التنبيه
        val firstSeen = FloatingBubbleService.isReliableWrongSubmission(
            isCurrentQuestionAnswered = true,
            detectedUserInput = "12",
            lastAlertedAttempt = "",
            pendingAttempt = ""
        )
        assertFalse(firstSeen.first)
        assertEquals("12", firstSeen.second)

        // ثاني رصد متطابق -> تأكيد وإظهار تنبيه الخطأ
        val confirmed = FloatingBubbleService.isReliableWrongSubmission(
            isCurrentQuestionAnswered = true,
            detectedUserInput = "12",
            lastAlertedAttempt = "",
            pendingAttempt = "12"
        )
        assertTrue(confirmed.first)
        assertEquals("", confirmed.second)

        // نفس الإجابة بعد التنبيه -> عدم التكرار
        val duplicate = FloatingBubbleService.isReliableWrongSubmission(
            isCurrentQuestionAnswered = true,
            detectedUserInput = "12",
            lastAlertedAttempt = "12",
            pendingAttempt = "12"
        )
        assertFalse(duplicate.first)
        assertEquals("", duplicate.second)

        // إجابة جديدة مختلفة -> بدء تأكيد جديد لها
        val newAttempt = FloatingBubbleService.isReliableWrongSubmission(
            isCurrentQuestionAnswered = true,
            detectedUserInput = "99",
            lastAlertedAttempt = "12",
            pendingAttempt = ""
        )
        assertFalse(newAttempt.first)
        assertEquals("99", newAttempt.second)
    }

    // 20: حفظ الجلسة المستمرة، تطبيع المدة (1..72 ساعة)، ومنع إعادة تشغيل جلسة منتهية
    @Test
    fun `SessionPreferences supports configurable durations and clears expired sessions safely`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        assertEquals(1, SessionPreferences.normalizeDurationHours(0))
        assertEquals(12, SessionPreferences.normalizeDurationHours(12))
        assertEquals(24, SessionPreferences.normalizeDurationHours(24))
        assertEquals(48, SessionPreferences.normalizeDurationHours(48))
        assertEquals(72, SessionPreferences.normalizeDurationHours(120))

        val now = 1_000_000L
        assertTrue(SessionPreferences.isSessionExpired(null, now))
        assertTrue(SessionPreferences.isSessionExpired(0L, now))
        assertTrue(SessionPreferences.isSessionExpired(now - 1L, now))
        assertTrue(SessionPreferences.isSessionExpired(now, now))
        assertFalse(SessionPreferences.isSessionExpired(now + 60_000L, now))

        // جلسة منتهية مخزنة -> يجب تنظيفها عند إعادة فتح التطبيق وعدم تفعيل المراقبة تلقائياً
        SessionPreferences.saveSessionDurationHours(context, 48)
        SessionPreferences.saveSessionEndsAtMillis(context, System.currentTimeMillis() - 5_000L)
        SessionPreferences.saveMonitoringActive(context, true)

        BubbleStateBus.initFromPrefs(context)
        assertEquals(48, BubbleStateBus.state.value.sessionDurationHours)
        assertEquals(null, BubbleStateBus.state.value.sessionEndsAtMillis)
        assertFalse(BubbleStateBus.state.value.isAutoWatchActive)
        assertFalse(SessionPreferences.loadMonitoringActive(context))
        assertEquals(0L, SessionPreferences.loadRawSessionEndsAtMillis(context))

        // جلسة نشطة غير منتهية -> يجب استعادة حالتها كاملة
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)

        BubbleStateBus.initFromPrefs(context)
        assertEquals(futureEndsAt, BubbleStateBus.state.value.sessionEndsAtMillis)
        assertTrue(BubbleStateBus.state.value.isAutoWatchActive)
    }

    // 21: Bug A — معالجة 5 أسئلة متتالية دون تجمّد أو تصادم حتى لو أعاد النموذج نفس المعرّف العام "q1"
    @Test
    fun `five sequential distinct questions with generic model id q1 do not collide or freeze`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        val seenIds = mutableSetOf<String>()
        val completedIds = mutableSetOf<String>()

        val questionTexts = listOf(
            "What is the output of console.log(1 + 2)?",
            "Which loop runs at least once in JavaScript?",
            "Fix the syntax error in: if x == 5 { print(x) }",
            "Calculate the value of 3 * (4 + 2) - 5.",
            "What does arr.push(9) return in JavaScript?"
        )

        questionTexts.forEachIndexed { index, qText ->
            val frameHash = 1000L + index
            val scopedQuickId = FloatingBubbleService.resolveQuickQuestionId("q1", frameHash)
            assertFalse("Frame-scoped quick ID must not collide for q${index + 1}", scopedQuickId in completedIds)

            val detectionJson = """
                {
                  "hasProgrammingQuestion": true,
                  "isKeyboardOpen": false,
                  "questionId": "q1",
                  "primaryCategory": "PROGRAMMING",
                  "needsBetterCapture": false,
                  "questions": [
                    {"number": 1, "questionText": "$qText", "isManualInput": false}
                  ]
                }
            """.trimIndent()
            val parsedDetection = assistant.parseDetectionResponse(detectionJson)
            assertTrue(parsedDetection.readSucceeded)
            assertTrue("Content fingerprint should use cf_ prefix", parsedDetection.questionId.startsWith("cf_"))
            assertFalse("Distinct question must get unique content fingerprint", parsedDetection.questionId in seenIds)
            seenIds.add(parsedDetection.questionId)

            val solved = assistant.runThreeStagePipeline(
                quickDetection = QuickDetectionResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    questionId = scopedQuickId,
                    quickDetectDurationMs = 50L
                ),
                readFn = { parsedDetection },
                solveFn = { d ->
                    ScreenScanResult(
                        hasProgrammingQuestion = true,
                        isKeyboardOpen = false,
                        isCurrentQuestionAnswered = false,
                        userAnswerCheck = UserAnswerCheck.NONE,
                        detectedUserInput = "",
                        answers = listOf(OrderedBubbleAnswer(1, "ANS_${index + 1}")),
                        questionFingerprint = d.questionId
                    )
                },
                onDetected = { BubbleStateBus.showQuestionDetected(it) },
                onQuestionIdResolved = { p, c -> BubbleStateBus.promoteQuestionId(p, c) },
                onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
                onSolving = { BubbleStateBus.showSolving(it) },
                onAnswerReady = { id, r ->
                    BubbleStateBus.showOrderedAnswers(r.answers, id)
                },
                onError = { _, _ ->
                    BubbleStateBus.hideForNoQuestion()
                },
                isCurrent = { true }
            )

            assertEquals("ANS_${index + 1}", solved?.answers?.first()?.shortText)
            assertEquals("الحل: س1 ANS_${index + 1}", BubbleStateBus.state.value.shortAnswerText)
            completedIds.add(parsedDetection.questionId)
            completedIds.add(scopedQuickId)
            BubbleStateBus.markQuestionCompleted(parsedDetection.questionId)
        }

        assertEquals(5, seenIds.size)
        assertEquals(BubbleDisplayMode.HIDDEN, BubbleStateBus.state.value.displayMode)
        assertEquals(PipelinePhase.COMPLETED, BubbleStateBus.state.value.pipelinePhase)
    }

    // 22: Bug B — رفض الدردشات والأكواد المعزولة بدون سؤال والإطارات أثناء الكتابة
    @Test
    fun `parseQuickDetectionResponse rejects chats isolated code snippets and keyboard frames`() {
        val assistant = GeminiTrainingAssistant()

        val chatJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_chat",
              "hasQuestionPrompt": true,
              "hasAnswerAreaOrChoices": false,
              "isChatOrMessagingOrFeed": true
            }
        """.trimIndent()
        val chatResult = assistant.parseQuickDetectionResponse(chatJson)
        assertFalse(chatResult.hasProgrammingQuestion)
        assertFalse(assistant.isValidDetectedQuestion(chatResult))

        val isolatedCodeJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_snippet",
              "hasQuestionPrompt": false,
              "hasAnswerAreaOrChoices": false,
              "isChatOrMessagingOrFeed": false
            }
        """.trimIndent()
        val snippetResult = assistant.parseQuickDetectionResponse(isolatedCodeJson)
        assertFalse(snippetResult.hasProgrammingQuestion)
        assertFalse(assistant.isValidDetectedQuestion(snippetResult))

        val keyboardJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": true,
              "questionId": "q_typing",
              "hasQuestionPrompt": true,
              "hasAnswerAreaOrChoices": true,
              "isChatOrMessagingOrFeed": false
            }
        """.trimIndent()
        val keyboardResult = assistant.parseQuickDetectionResponse(keyboardJson)
        assertFalse(assistant.isValidDetectedQuestion(keyboardResult))

        val validQuestionJson = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "questionId": "q_valid",
              "hasQuestionPrompt": true,
              "hasAnswerAreaOrChoices": true,
              "isChatOrMessagingOrFeed": false
            }
        """.trimIndent()
        val validResult = assistant.parseQuickDetectionResponse(validQuestionJson)
        assertTrue(validResult.hasProgrammingQuestion)
        assertTrue(assistant.isValidDetectedQuestion(validResult))
    }

    // 23: Bug A — التعافي بعد فشل القراءة يعيد الحالة إلى IDLE لاستقبال السؤال التالي
    @Test
    fun `error recovery returns pipelinePhase to IDLE and allows next question immediately`() = runBlocking {
        val assistant = GeminiTrainingAssistant()

        assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(
                hasProgrammingQuestion = true,
                isKeyboardOpen = false,
                questionId = "q_fail_1",
                quickDetectDurationMs = 30L
            ),
            readFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = false,
                    isKeyboardOpen = false,
                    questionId = "q_fail_1",
                    questions = emptyList(),
                    errorMessage = "فشل مؤقت"
                )
            },
            solveFn = { error("Should not solve after failed read") },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { _, _ -> BubbleStateBus.hideForNoQuestion() },
            isCurrent = { true }
        )

        assertEquals(BubbleDisplayMode.HIDDEN, BubbleStateBus.state.value.displayMode)
        assertEquals(PipelinePhase.IDLE, BubbleStateBus.state.value.pipelinePhase)

        // السؤال التالي يجب أن يبدأ ويُحل بشكل طبيعي فوراً
        val next = assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(
                hasProgrammingQuestion = true,
                isKeyboardOpen = false,
                questionId = "q_after_fail",
                quickDetectDurationMs = 30L
            ),
            readFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = true,
                    isKeyboardOpen = false,
                    questionId = "cf_after_fail",
                    questions = listOf(ExtractedQuestion(1, "console.log(10);"))
                )
            },
            solveFn = { d ->
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.NONE,
                    detectedUserInput = "",
                    answers = listOf(OrderedBubbleAnswer(1, "10")),
                    questionFingerprint = d.questionId
                )
            },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onQuestionIdResolved = { p, c -> BubbleStateBus.promoteQuestionId(p, c) },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { _, _ -> BubbleStateBus.hideForNoQuestion() },
            isCurrent = { true }
        )

        assertEquals("10", next?.answers?.first()?.shortText)
        assertEquals(BubbleDisplayMode.ANSWER_READY, BubbleStateBus.state.value.displayMode)
        assertEquals(PipelinePhase.SOLUTION_READY, BubbleStateBus.state.value.pipelinePhase)
    }

    // 24: resolveQuickQuestionId يمنع تصادم المعرّفات العامة ويحافظ على البصمات الفريدة
    @Test
    fun `resolveQuickQuestionId scopes generic ids by frameHash and preserves content fingerprints`() {
        assertEquals("q_101", FloatingBubbleService.resolveQuickQuestionId("", 101L))
        assertEquals("q_102", FloatingBubbleService.resolveQuickQuestionId("q1", 102L))
        assertEquals("q_103", FloatingBubbleService.resolveQuickQuestionId("question_2", 103L))
        assertEquals("q_104", FloatingBubbleService.resolveQuickQuestionId("3", 104L))
        assertEquals("cf_abc987", FloatingBubbleService.resolveQuickQuestionId("cf_abc987", 105L))
    }

    // 25: Bug E — السياسة الموحّدة لاكتشاف السؤال (ترفض وجود منطقة إجابة بدون نص سؤال، وتقبل السؤال الصريح بدون اختيارات)
    @Test
    fun `unified detection policy requires explicit question prompt and allows open-ended questions`() {
        val assistant = GeminiTrainingAssistant()

        // منطقة إجابة فقط بدون نص سؤال -> مرفوض
        val answerBoxOnly = QuickDetectionResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            questionId = "q_empty_box",
            hasQuestionPrompt = false,
            hasAnswerAreaOrChoices = true,
            isChatOrMessagingOrFeed = false
        )
        assertFalse(assistant.isValidDetectedQuestion(answerBoxOnly))

        // سؤال تعليمي صريح ومكتمل بدون حقل اختيارات مرئي -> مقبول
        val openEndedQuestion = QuickDetectionResult(
            hasProgrammingQuestion = true,
            isKeyboardOpen = false,
            questionId = "q_open_ended",
            hasQuestionPrompt = true,
            hasAnswerAreaOrChoices = false,
            isChatOrMessagingOrFeed = false
        )
        assertTrue(assistant.isValidDetectedQuestion(openEndedQuestion))
    }

    // 26: Bug F — ترقية المعرّف المؤقت (q_<hash>) إلى بصمة المحتوى الدلالية الحقيقية (cf_...) داخل runThreeStagePipeline
    @Test
    fun `runThreeStagePipeline promotes provisional frame hash id to canonical content fingerprint`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        var resolvedPair: Pair<String, String>? = null
        val canonical = "cf_1_semantichash99"

        assistant.runThreeStagePipeline(
            quickDetection = QuickDetectionResult(
                hasProgrammingQuestion = true,
                isKeyboardOpen = false,
                questionId = "q_999111",
                quickDetectDurationMs = 40L
            ),
            readFn = {
                QuestionDetectionResult(
                    hasProgrammingQuestion = true,
                    readSucceeded = true,
                    isKeyboardOpen = false,
                    questionId = canonical,
                    questions = listOf(ExtractedQuestion(1, "console.log(2 + 2);"))
                )
            },
            solveFn = { d ->
                assertEquals(canonical, d.questionId)
                ScreenScanResult(
                    hasProgrammingQuestion = true,
                    isKeyboardOpen = false,
                    isCurrentQuestionAnswered = false,
                    userAnswerCheck = UserAnswerCheck.NONE,
                    detectedUserInput = "",
                    answers = listOf(OrderedBubbleAnswer(1, "4")),
                    questionFingerprint = d.questionId
                )
            },
            onDetected = { BubbleStateBus.showQuestionDetected(it) },
            onQuestionIdResolved = { provisionalId, newCanonicalId ->
                resolvedPair = provisionalId to newCanonicalId
                BubbleStateBus.promoteQuestionId(provisionalId, newCanonicalId)
            },
            onReadingSucceeded = { BubbleStateBus.showQuestionReadingSucceeded(it) },
            onSolving = { BubbleStateBus.showSolving(it) },
            onAnswerReady = { id, r -> BubbleStateBus.showOrderedAnswers(r.answers, id) },
            onError = { _, _ -> BubbleStateBus.hideForNoQuestion() },
            isCurrent = { true }
        )

        assertEquals("q_999111" to canonical, resolvedPair)
        assertEquals(canonical, BubbleStateBus.state.value.activeQuestionId)
        assertEquals("الحل: س1 4", BubbleStateBus.state.value.shortAnswerText)
    }

    // 27: Bug C — تنبيه إجابة خاطئة قديم لمعرّف سؤال سابق لا يستبدل السؤال النشط الجديد
    @Test
    fun `stale wrong-answer alert for older questionId cannot override active newer question`() {
        BubbleStateBus.showQuestionDetected("q_new_active")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "NEW_42")), "q_new_active")

        BubbleStateBus.showWrongAnswerAlert(
            expectedDisplay = "OLD_10",
            copyPayload = "OLD_10",
            isManualInput = false,
            explanation = "قديم",
            questionId = "q_old_stale"
        )

        val current = BubbleStateBus.state.value
        assertEquals("q_new_active", current.activeQuestionId)
        assertEquals(BubbleDisplayMode.ANSWER_READY, current.displayMode)
        assertEquals("الحل: س1 NEW_42", current.shortAnswerText)
    }

    // 28: Post-fix hardening — رفض جميع الاستدعاءات المتأخرة أو فارغة المعرّف لجميع انتقالات السؤال النشط
    @Test
    fun `stale and blank question callbacks cannot mutate or complete an active question`() {
        BubbleStateBus.showQuestionDetected("q_active_100")
        BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "KEEP_ME")), "q_active_100")
        val baseline = BubbleStateBus.state.value

        listOf("q_old_99", "").forEach { badId ->
            BubbleStateBus.markQuestionCompleted(badId)
            BubbleStateBus.showError("خطأ قديم", badId)
            BubbleStateBus.showWrongAnswerAlert("OLD", "OLD", false, "قديم", badId)
            BubbleStateBus.hideAndMonitorAnswer(badId)
            BubbleStateBus.showQuestionReadingSucceeded(badId)
            BubbleStateBus.showSolving(badId)
            BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "WRONG_OLD")), badId)
        }

        val after = BubbleStateBus.state.value
        assertEquals(baseline.activeQuestionId, after.activeQuestionId)
        assertEquals(baseline.displayMode, after.displayMode)
        assertEquals(baseline.pipelinePhase, after.pipelinePhase)
        assertEquals(baseline.shortAnswerText, after.shortAnswerText)
        assertEquals(baseline.updateTick, after.updateTick)
    }

    // 29: Post-fix hardening — تشبّع تدفق الأحداث المرحلية يحافظ على أحدث حالة سليمة داخل StateFlow
    @Test
    fun `rapid event saturation keeps latest authoritative state in BubbleStateBus state`() {
        repeat(100) { idx ->
            val qId = "q_burst_$idx"
            BubbleStateBus.showQuestionDetected(qId)
            BubbleStateBus.showQuestionReadingSucceeded(qId)
            BubbleStateBus.showSolving(qId)
            BubbleStateBus.showOrderedAnswers(listOf(OrderedBubbleAnswer(1, "VAL_$idx")), qId)
        }

        val finalState = BubbleStateBus.state.value
        assertEquals("q_burst_99", finalState.activeQuestionId)
        assertEquals(BubbleDisplayMode.ANSWER_READY, finalState.displayMode)
        assertEquals(PipelinePhase.SOLUTION_READY, finalState.pipelinePhase)
        assertEquals("الحل: س1 VAL_99", finalState.shortAnswerText)
    }

    // 30: Part 1 — سؤالان مختلفان لهما نفس الإجابة ("4" و"true") يحصلان على بصمتين مختلفتين تماماً
    @Test
    fun `distinct questions with identical answers produce unique content fingerprints`() {
        val assistant = GeminiTrainingAssistant()
        val fpA = assistant.buildContentFingerprint(listOf(ExtractedQuestion(1, "What does 2 + 2 equal?")))
        val fpB = assistant.buildContentFingerprint(listOf(ExtractedQuestion(1, "What does 1 + 3 equal?")))
        assertTrue(fpA.isNotBlank() && fpB.isNotBlank())
        assertFalse("2+2 and 1+3 must not collide even though both answer 4", fpA == fpB)

        val fpTrueA = assistant.buildContentFingerprint(listOf(ExtractedQuestion(1, "Is JavaScript single-threaded?")))
        val fpTrueB = assistant.buildContentFingerprint(listOf(ExtractedQuestion(1, "Does const prevent reassignment?")))
        assertFalse("Two distinct true questions must not collide", fpTrueA == fpTrueB)

        // نفس السؤال مع تغيّر المسافات/حالة الأحرف يظل بنفس البصمة
        val fpSame = assistant.buildContentFingerprint(listOf(ExtractedQuestion(1, "  what  does   2 + 2 equal? ")))
        assertEquals(fpA, fpSame)
    }

    // 31: Part 2 — تصنيف أخطاء الذكاء الاصطناعي (404 و400 غير المدعوم -> fallback فوري، 401/403 -> fail fast، 429/503/408/IO -> retry+fallback)
    @Test
    fun `classifyAiFailure and executeWithRetryAndFallback handle 404 400 401 403 408 429 503 and IO correctly`() = runBlocking {
        val assistant = GeminiTrainingAssistant()

        assertEquals(
            com.example.ai.AiFailureAction.IMMEDIATE_FALLBACK,
            assistant.classifyAiFailure(IllegalStateException("404 model not found"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.IMMEDIATE_FALLBACK,
            assistant.classifyAiFailure(IllegalStateException("400 thinking level not supported"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.FAIL_FAST,
            assistant.classifyAiFailure(IllegalStateException("400 malformed json schema"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.FAIL_FAST,
            assistant.classifyAiFailure(IllegalStateException("401 unauthorized"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.FAIL_FAST,
            assistant.classifyAiFailure(IllegalStateException("403 forbidden"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.RETRY_THEN_FALLBACK,
            assistant.classifyAiFailure(IllegalStateException("408 request timeout"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.RETRY_THEN_FALLBACK,
            assistant.classifyAiFailure(IllegalStateException("429 rate limit exceeded"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.RETRY_THEN_FALLBACK,
            assistant.classifyAiFailure(IllegalStateException("503 service unavailable"))
        )
        assertEquals(
            com.example.ai.AiFailureAction.RETRY_THEN_FALLBACK,
            assistant.classifyAiFailure(java.io.IOException("network reset"))
        )

        // 404 يجب أن ينتقل للـ fallback فوراً بعد محاولة واحدة فقط ودون أي تأخير retry
        var primaryCalls = 0
        var fallbackCalls = 0
        val delays = mutableListOf<Long>()
        val result = assistant.executeWithRetryAndFallback(
            maxPrimaryAttempts = 3,
            baseRetryDelayMs = 500L,
            primaryCall = {
                primaryCalls++
                throw IllegalStateException("404 model not found")
            },
            fallbackCall = {
                fallbackCalls++
                "fallback-from-404"
            },
            delayFn = { delays.add(it) }
        )
        assertEquals("fallback-from-404", result)
        assertEquals(1, primaryCalls)
        assertEquals(1, fallbackCalls)
        assertTrue(delays.isEmpty())
    }

    // 34: quickDetect يمنح ميزانية كافية لرموز التفكير + JSON ووقت انتظار مناسب للأجهزة الحقيقية
    @Test
    fun `quickDetect routing provides adequate token budget and real-device timeouts`() {
        val router = ModelRouter()
        val decision = router.selectForQuickDetection()
        assertTrue(decision.primary.maxOutputTokens >= 1024)
        assertTrue(decision.fallback.maxOutputTokens >= 1024)
        assertTrue(decision.primary.timeoutMs >= 10_000L)
        assertTrue(decision.fallback.timeoutMs >= 12_000L)
    }

    // 35: تراجع الأخطاء في المرحلة 1 مسقوف عند 8 ثوانٍ لمنع صمت طويل يمتد لـ 32 ثانية
    @Test
    fun `computeQuickDetectBackoffMs caps backoff at 8 seconds`() {
        assertEquals(1_000L, FloatingBubbleService.computeQuickDetectBackoffMs(1))
        assertEquals(2_000L, FloatingBubbleService.computeQuickDetectBackoffMs(2))
        assertEquals(4_000L, FloatingBubbleService.computeQuickDetectBackoffMs(3))
        assertEquals(8_000L, FloatingBubbleService.computeQuickDetectBackoffMs(4))
        assertEquals(8_000L, FloatingBubbleService.computeQuickDetectBackoffMs(10))
    }

    // 36: تصغير نسخة المرحلة 1 يقلل العرض مع الحفاظ على نسبة الأبعاد وعدم تعديل الصور الصغيرة
    @Test
    fun `createScaledCopy downscales wide bitmaps and leaves smaller bitmaps unchanged`() {
        val wide = android.graphics.Bitmap.createBitmap(1080, 2160, android.graphics.Bitmap.Config.ARGB_8888)
        val scaled = FloatingBubbleService.createScaledCopy(wide, 540)
        assertEquals(540, scaled.width)
        assertEquals(1080, scaled.height)
        assertTrue(scaled !== wide)

        val small = android.graphics.Bitmap.createBitmap(400, 800, android.graphics.Bitmap.Config.ARGB_8888)
        val unchanged = FloatingBubbleService.createScaledCopy(small, 540)
        assertTrue(unchanged === small)

        scaled.recycle()
        wide.recycle()
        small.recycle()
    }

    // 37: CancellationException لا يُعامل كخطأ AI أبداً بل يُعاد رميه
    @Test(expected = CancellationException::class)
    fun `classifyAiFailure rethrows CancellationException instead of treating it as AI failure`() {
        val assistant = GeminiTrainingAssistant()
        assistant.classifyAiFailure(CancellationException("job cancelled"))
    }

    // 38: فحص cause المغلّف لاستثناءات الشبكة والمهلة المؤقتة
    @Test
    fun `classifyAiFailure inspects wrapped IOException cause for transient retry`() {
        val assistant = GeminiTrainingAssistant()
        val wrapped = RuntimeException("wrapper error", java.io.IOException("connection dropped"))
        assertEquals(
            com.example.ai.AiFailureAction.RETRY_THEN_FALLBACK,
            assistant.classifyAiFailure(wrapped)
        )
    }
}
