package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class AutocorrectEngineTest {
    private fun fixtureEngine(): AutocorrectEngine {
        val words = """
            nicht	50000
            müde	8000
            über	35000
            Stunde	12000
            und	120000
            was	45000
            gehen	18000
            von	90000
            vom	25000
            der	150000
            eine	60000
            Haus	20000
        """.trimIndent()
        val pairs = """
            und	was	4000
            eine	Stunde	1200
            von	der	15000
            vom	Haus	500
        """.trimIndent()
        val freq = WordFrequency.load(
            ByteArrayInputStream(words.toByteArray(Charsets.UTF_8)),
            ByteArrayInputStream(pairs.toByteArray(Charsets.UTF_8))
        )
        return AutocorrectEngine(frequency = freq)
    }

    @Test
    fun fixesTranspositionAndUmlautFolding() {
        val engine = fixtureEngine()

        val trans = engine.suggestions("nciht")
        assertEquals("nicht", trans.best)
        assertTrue(trans.replacesOnSpace)

        val mude = engine.suggestions("mude")
        assertEquals("müde", mude.best)
        assertTrue(mude.replacesOnSpace)

        val uber = engine.suggestions("uber")
        assertEquals("über", uber.best)
        assertTrue(uber.replacesOnSpace)
    }

    @Test
    fun qwertzNeighbourHasHalfSubstitutionCost() {
        assertTrue(AutocorrectEngine.areNeighbours('a', 's'))
        assertTrue(AutocorrectEngine.areNeighbours('q', 'w'))
        assertEquals(0.5, AutocorrectEngine.substitutionCost('a', 's'), 1e-9)
        assertEquals(0.25, AutocorrectEngine.substitutionCost('u', 'ü'), 1e-9)
        assertEquals(1.0, AutocorrectEngine.substitutionCost('q', 'm'), 1e-9)
    }

    @Test
    fun splitsMissedSpaceBetweenFrequentWords() {
        val engine = fixtureEngine()
        val res = engine.suggestions("undwas")
        assertEquals("und was", res.best)
        assertTrue(res.replacesOnSpace)
    }

    @Test
    fun capitalisesGermanNounAfterArticle() {
        val engine = fixtureEngine()
        val res = engine.suggestions("stunde", previousWord = "eine")
        assertEquals("Stunde", res.best)
        assertTrue(res.replacesOnSpace)
    }

    @Test
    fun respectsOwnWordsAndSkipsStructuralTokens() {
        val engine = fixtureEngine()
        engine.rememberOwnWord("OpenDictate")
        val own = engine.suggestions("OpenDictate")
        assertNull(own.best)
        assertFalse(own.replacesOnSpace)

        val trap = engine.suggestions("snake_case")
        assertNull(trap.best)
        assertFalse(trap.replacesOnSpace)

        val url = engine.suggestions("https://opendictate.app")
        assertNull(url.best)
        assertFalse(url.replacesOnSpace)
    }
}
