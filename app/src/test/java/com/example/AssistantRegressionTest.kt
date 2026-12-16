package com.example

import com.example.ai.ExtractedQuestion
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuickDetectionResult
import com.example.ai.ScreenScanResult
import com.example.ai.UserAnswerCheck
import com.example.service.BubbleDisplayMode
import com.example.service.BubbleStateBus
import com.example.service.FloatingBubbleService
import com.example.service.OrderedBubbleAnswer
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
        assertEquals(BubbleDisplayMode.SOLVING, modeDuringSolve)
        assertEquals(BubbleDisplayMode.ANSWER_READY, BubbleStateBus.state.value.displayMode)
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
        assertEquals(UserAnswerCheck.CORRECT, assistant.verifyUserAnswer("Alex_9", "Alex_9", UserAnswerCheck.WRONG))
        assertEquals(UserAnswerCheck.CORRECT, assistant.verifyUserAnswer("3.60", "3.6", UserAnswerCheck.WRONG))
        assertEquals(UserAnswerCheck.WRONG, assistant.verifyUserAnswer("Alex_9", "alex_9", UserAnswerCheck.CORRECT))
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
        assertEquals(BubbleDisplayMode.SOLVING, modeDuringSolve)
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

    // 11: جميع المراحل المتتابعة تصل بالترتيب عبر BubbleStateBus.events دون تخطي
    @Test
    fun `BubbleStateBus events deliver all four stages in order without skipping during rapid updates`() = runBlocking {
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
                BubbleDisplayMode.SOLVING,
                BubbleDisplayMode.ANSWER_READY
            ),
            states.map { it.displayMode }
        )
        assertEquals("تم اكتشاف سؤال برمجة", states[0].shortAnswerText)
        assertEquals("تمت قراءة السؤال بنجاح", states[1].shortAnswerText)
        assertEquals("جارٍ تحليل السؤال وحله...", states[2].shortAnswerText)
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
}
