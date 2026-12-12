package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class RetroactiveRepairTest {
    private class StubTypingLM(private val scores: Map<String, Double>) : TypingLanguageModel {
        override val isReady: Boolean = true
        override fun scoreClause(text: String): Double? = scores[text]
    }

    @Test
    fun repairsPreviousWordWithNeuralLmAndSupportsUndoAndSuppression() {
        val lm = StubTypingLM(
            mapOf(
                "I came form the" to -14.0,
                "I came from the" to -8.0
            )
        )
        val repair = RetroactiveRepair(typingLM = lm, lmMarginNats = 3.0)
        repair.recordCommittedWord(
            prefixBeforeWord = "I came ",
            committedWord = "form",
            candidates = listOf("from", "for"),
            nowMs = 1_000L
        )

        val action = repair.evaluate(
            currentTextBeforeCursor = "I came form the ",
            nextWord = "the",
            trailingSeparator = " ",
            nowMs = 1_500L
        )
        assertNotNull(action)
        assertEquals("form the ".length, action!!.deleteChars)
        assertEquals("from the ", action.replacement)

        // Immediate Backspace triggers 1-tap undo and suppresses ("form" -> "from").
        val undo = repair.consumeUndoIfApplicable("I came from the ")
        assertNotNull(undo)
        assertEquals("form the ", undo!!.restoreText)

        // Repeating the same mistake in the same session must stay suppressed.
        repair.recordCommittedWord(
            prefixBeforeWord = "I came ",
            committedWord = "form",
            candidates = listOf("from"),
            nowMs = 2_000L
        )
        val secondAttempt = repair.evaluate(
            currentTextBeforeCursor = "I came form the ",
            nextWord = "the",
            trailingSeparator = " ",
            nowMs = 2_500L
        )
        assertNull(secondAttempt)
    }

    @Test
    fun repairsGermanPrepositionViaBigramFallback() {
        val words = """
            ich	100000
            kam	15000
            von	90000
            vom	25000
            der	150000
        """.trimIndent()
        val pairs = """
            kam	von	1200
            kam	vom	900
            von	der	18000
            vom	der	15
        """.trimIndent()
        val freq = WordFrequency.load(
            ByteArrayInputStream(words.toByteArray(Charsets.UTF_8)),
            ByteArrayInputStream(pairs.toByteArray(Charsets.UTF_8))
        )
        val repair = RetroactiveRepair(frequency = freq)
        repair.recordCommittedWord(
            prefixBeforeWord = "ich kam ",
            committedWord = "vom",
            candidates = listOf("von"),
            nowMs = 1_000L
        )
        val action = repair.evaluate(
            currentTextBeforeCursor = "ich kam vom der ",
            nextWord = "der",
            trailingSeparator = " ",
            nowMs = 1_200L
        )
        assertNotNull(action)
        assertEquals("von der ", action!!.replacement)
    }

    @Test
    fun rejectsRepairWhenHostTextDoesNotMatchPreflight() {
        val lm = StubTypingLM(
            mapOf(
                "I came form the" to -14.0,
                "I came from the" to -8.0
            )
        )
        val repair = RetroactiveRepair(typingLM = lm)
        repair.recordCommittedWord(
            prefixBeforeWord = "I came ",
            committedWord = "form",
            candidates = listOf("from"),
            nowMs = 1_000L
        )
        val action = repair.evaluate(
            currentTextBeforeCursor = "completely different text ",
            nextWord = "the",
            trailingSeparator = " ",
            nowMs = 1_200L
        )
        assertNull(action)
    }

    @Test
    fun cachesWrongClauseScoreAndCapsLmCandidates() {
        val calls = mutableListOf<String>()
        val lm = object : TypingLanguageModel {
            override val isReady: Boolean = true
            override fun scoreClause(text: String): Double {
                calls.add(text)
                return if (text.contains("from")) -5.0 else -12.0
            }
        }
        val repair = RetroactiveRepair(typingLM = lm, lmMarginNats = 3.0)
        repair.recordCommittedWord(
            prefixBeforeWord = "I came ",
            committedWord = "form",
            candidates = listOf("from", "fort", "fork", "ford", "farm", "firm"),
            nowMs = 1_000L
        )
        val action = repair.evaluate(
            currentTextBeforeCursor = "I came form the ",
            nextWord = "the",
            trailingSeparator = " ",
            nowMs = 1_200L
        )
        assertNotNull(action)
        assertEquals(1, calls.count { it == "I came form the" })
        assertTrue(calls.size <= 1 + RetroactiveRepair.MAX_LM_CANDIDATES)
    }
}
