package com.example

import com.example.offline.LocalOfflineProgrammingProvider
import com.example.offline.OfflineOutputSanitizer
import com.example.offline.StreamingOutputSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineOutputSanitizerTest {

    @Test
    fun sanitize_stripsCompleteThinkBlockAndPreservesAnswer() {
        val raw = "<think>\nOkay, 15 * 4 = 60, 60 - 18 = 42.\n</think>\n\n42"
        assertEquals("42", OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun sanitize_stripsUnclosedThinkBlockFromTruncatedOutput() {
        val raw = ":<think>Okay, let's see. The user wants to calculate 15 * 4 - 18"
        assertEquals(":", OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun sanitize_stripsReasoningBeforeStrayClosingThinkTagWhenAnswerFollows() {
        // Exact pattern observed from Qwen3-0.6B-UD-IQ3_XXS on English capital of France
        val raw = "Okay, I need to figure out the capital of France. The capital of France is Paris.</think>Paris."
        assertEquals("Paris.", OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun sanitize_stripsStrayClosingThinkTagWhenNoTextFollows() {
        val raw = "The capital of Egypt is Cairo.</think>"
        assertEquals("The capital of Egypt is Cairo.", OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun sanitize_stripsControlTokensAndPreservesArabic() {
        val raw = "</think>عاصمة مصر هي القاهرة.<|im_end|>"
        assertEquals("عاصمة مصر هي القاهرة.", OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun sanitize_removesTrailingDuplicateEmptyCodeFence() {
        // Exact pattern observed from P5_programming_python
        val raw = "```python\ndef is_palindrome(s: str) -> bool:\n    return s == s[::-1]\n```\n```"
        val expected = "```python\ndef is_palindrome(s: str) -> bool:\n    return s == s[::-1]\n```"
        assertEquals(expected, OfflineOutputSanitizer.sanitize(raw))
    }

    @Test
    fun streamingSanitizer_suppressesSplitThinkTagsAcrossChunks() {
        val sanitizer = StreamingOutputSanitizer()
        val chunks = listOf("<thi", "nk>internal ", "chain of thought</th", "ink>\n\nThe capital ", "of Egypt is Cairo.<|im_", "end|>")
        val emitted = StringBuilder()
        for (c in chunks) {
            emitted.append(sanitizer.push(c))
        }
        emitted.append(sanitizer.flush())
        assertEquals("The capital of Egypt is Cairo.", emitted.toString())
    }

    @Test
    fun streamingSanitizer_preservesArabicAndCodeWithoutCorruptingPartialBrackets() {
        val sanitizer = StreamingOutputSanitizer()
        val chunks = listOf("إذا كان a < ", "b فإن النتيجة ", "True.")
        val emitted = StringBuilder()
        for (c in chunks) {
            emitted.append(sanitizer.push(c))
        }
        emitted.append(sanitizer.flush())
        assertEquals("إذا كان a < b فإن النتيجة True.", emitted.toString())
    }

    @Test
    fun streamingSanitizer_dropsUnclosedThinkTailOnFlush() {
        val sanitizer = StreamingOutputSanitizer()
        val out = sanitizer.push("Result: ") + sanitizer.push("<think>still thinking") + sanitizer.flush()
        assertEquals("Result: ", out)
    }

    @Test
    fun defaultSystemPrompt_isLanguageNeutral() {
        val prompt = LocalOfflineProgrammingProvider.DEFAULT_SYSTEM_PROMPT
        assertFalse(
            "DEFAULT_SYSTEM_PROMPT must not mention 'Arabic' explicitly because it biases quantized 0.6B English answers into Arabic",
            prompt.contains("Arabic", ignoreCase = true)
        )
        assertTrue(prompt.contains("same language", ignoreCase = true))
    }
}
