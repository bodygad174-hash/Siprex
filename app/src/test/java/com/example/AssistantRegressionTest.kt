package com.example

import com.example.ai.GeminiTrainingAssistant
import com.example.ai.UserAnswerCheck
import com.example.service.BubbleStateBus
import com.example.service.FloatingBubbleService
import com.example.service.OrderedBubbleAnswer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AssistantRegressionTest {

    @Test
    fun `sanitizeAnswerValue preserves decimal numbers like 3_60 and 1_25`() {
        assertEquals("3.60", BubbleStateBus.sanitizeAnswerValue("3.60"))
        assertEquals("1.25", BubbleStateBus.sanitizeAnswerValue("1.25"))
        assertEquals("2.50", BubbleStateBus.sanitizeAnswerValue("2.50"))
    }

    @Test
    fun `sanitizeAnswerValue strips explicit choice prefixes only`() {
        assertEquals("60", BubbleStateBus.sanitizeAnswerValue("3 • 60"))
        assertEquals("60", BubbleStateBus.sanitizeAnswerValue("3. 60"))
        assertEquals("60", BubbleStateBus.sanitizeAnswerValue("الاختيار 3 (60)"))
        assertEquals("42", BubbleStateBus.sanitizeAnswerValue("Option 2: 42"))
        assertEquals("true", BubbleStateBus.sanitizeAnswerValue("B • true"))
    }

    @Test
    fun `sanitizeAnswerValue does not truncate long answers`() {
        val longAnswer = "JavaScript_Array_Slice_Result_2026_Final"
        assertEquals(longAnswer, BubbleStateBus.sanitizeAnswerValue(longAnswer))
    }

    @Test
    fun `showOrderedAnswers keeps more than 4 answers and full text without truncation`() {
        val answers = (1..6).map { i ->
            OrderedBubbleAnswer(
                number = i,
                shortText = "Value_${i}_LongResult",
                isManualInput = (i == 1),
                copyValue = if (i == 1) "VeryLongManualAnswer_2026_Exact" else null
            )
        }
        BubbleStateBus.showOrderedAnswers(answers)
        val state = BubbleStateBus.state.value

        // Must include all 6 questions (no take(4))
        assertTrue(state.shortAnswerText.contains("س1 VeryLongManualAnswer_2026_Exact"))
        assertTrue(state.shortAnswerText.contains("س5 Value_5_LongResult"))
        assertTrue(state.shortAnswerText.contains("س6 Value_6_LongResult"))
        assertFalse(state.shortAnswerText.contains("…"))

        // copyPayload must keep ALL answers, not only the first
        assertEquals(state.shortAnswerText, state.copyPayload)
    }

    @Test
    fun `showOrderedAnswers preserves full single manual answer`() {
        val exact = "Alex_9_Complete_CaseSensitive_Output"
        BubbleStateBus.showOrderedAnswers(
            listOf(
                OrderedBubbleAnswer(
                    number = 1,
                    shortText = exact,
                    codeSnippet = exact,
                    isManualInput = true,
                    copyValue = exact
                )
            )
        )
        val state = BubbleStateBus.state.value
        assertEquals("س1 $exact", state.shortAnswerText)
        assertEquals(exact, state.copyPayload)
    }

    @Test
    fun `parseScreenScanResponse maps unconfirmed answered state to UNKNOWN not CORRECT`() {
        val assistant = GeminiTrainingAssistant()
        val json = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "isCurrentQuestionAnswered": true,
              "userAnswerCheck": "NONE",
              "detectedUserInput": "60",
              "questionFingerprint": "q1",
              "answers": [
                {"number": 1, "shortAnswer": "3.60", "isManualInput": false}
              ]
            }
        """.trimIndent()

        val result = assistant.parseScreenScanResponse(json)
        assertEquals(UserAnswerCheck.UNKNOWN, result.userAnswerCheck)
        assertEquals("3.60", result.answers.first().shortText)
    }

    @Test
    fun `parseScreenScanResponse preserves full copyValue when shortAnswer is empty`() {
        val assistant = GeminiTrainingAssistant()
        val longCopy = "ExactCaseSensitive_LongOutput_12345"
        val json = """
            {
              "hasProgrammingQuestion": true,
              "isKeyboardOpen": false,
              "isCurrentQuestionAnswered": false,
              "userAnswerCheck": "NONE",
              "detectedUserInput": "",
              "questionFingerprint": "q1",
              "answers": [
                {"number": 1, "shortAnswer": "", "isManualInput": true, "copyValue": "$longCopy"}
              ]
            }
        """.trimIndent()

        val result = assistant.parseScreenScanResponse(json)
        assertEquals(1, result.answers.size)
        assertEquals(longCopy, result.answers.first().shortText)
        assertEquals(longCopy, result.answers.first().copyValue)
    }

    @Test
    fun `parseScreenScanResponse returns safe UNKNOWN on invalid or blank JSON`() {
        val assistant = GeminiTrainingAssistant()

        val malformed = assistant.parseScreenScanResponse("{not valid json")
        assertEquals(UserAnswerCheck.UNKNOWN, malformed.userAnswerCheck)
        assertFalse(malformed.hasProgrammingQuestion)
        assertTrue(malformed.answers.isEmpty())

        val blank = assistant.parseScreenScanResponse("   ")
        assertEquals(UserAnswerCheck.UNKNOWN, blank.userAnswerCheck)
        assertTrue(blank.answers.isEmpty())
    }

    @Test
    fun `executeWithRetryAndFallback applies exponential backoff and falls back on transient error`() = runBlocking {
        val assistant = GeminiTrainingAssistant()
        val delays = mutableListOf<Long>()
        var primaryCalls = 0
        var fallbackCalls = 0

        val value = assistant.executeWithRetryAndFallback(
            maxPrimaryAttempts = 3,
            baseRetryDelayMs = 500L,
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

        assertEquals("fallback-ok", value)
        assertEquals(3, primaryCalls)
        assertEquals(1, fallbackCalls)
        assertEquals(listOf(500L, 1000L), delays)
    }

    @Test
    fun `computeExponentialBackoffMs grows exponentially and respects max cap`() {
        assertEquals(1_000L, FloatingBubbleService.computeExponentialBackoffMs(1))
        assertEquals(2_000L, FloatingBubbleService.computeExponentialBackoffMs(2))
        assertEquals(4_000L, FloatingBubbleService.computeExponentialBackoffMs(3))
        assertEquals(8_000L, FloatingBubbleService.computeExponentialBackoffMs(4))
        assertEquals(16_000L, FloatingBubbleService.computeExponentialBackoffMs(5))
        assertEquals(32_000L, FloatingBubbleService.computeExponentialBackoffMs(6))
        assertEquals(32_000L, FloatingBubbleService.computeExponentialBackoffMs(10))
    }
}
