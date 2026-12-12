package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Comprehensive DACH typing replay benchmark against the real bundled 50k Wortschatz
 * unigram + 100k bigram tables. Enforces both suggestion quality (including exact
 * regressions reported on the Pixel 11 Pro XL) and strict per-keystroke latency.
 */
class DachTypingReplayBenchmarkTest {

    companion object {
        private lateinit var freq: WordFrequency
        private lateinit var engine: AutocorrectEngine

        @BeforeClass
        @JvmStatic
        fun loadWortschatz() {
            val wordsFile = resolveSharedAsset("wortschatz-de.txt")
            val pairsFile = resolveSharedAsset("wortschatz-de-pairs.txt")
            freq = wordsFile.inputStream().use { w ->
                pairsFile.inputStream().use { p ->
                    WordFrequency.load(w, p)
                }
            }
            engine = AutocorrectEngine(frequency = freq)
        }

        private fun resolveSharedAsset(name: String): File {
            val candidates = listOf(
                File("../../ios/Keyboard/$name"),
                File("../ios/Keyboard/$name"),
                File("ios/Keyboard/$name")
            )
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not locate shared asset $name from ${File(".").absolutePath}")
        }
    }

    @Test
    fun pixelRegressionBeranrwortungSuggestsVerantwortungNotBrandstiftung() {
        val result = engine.suggestions("beranrwortung", previousWord = "die")
        assertEquals("Verantwortung", result.best)
        assertNotEquals("Brandstiftung", result.best)
        assertNotEquals("Brandstiftung", result.second)
    }

    @Test
    fun pixelRegressionKeinProbenOffersProblem() {
        val result = engine.suggestions("Proben", previousWord = "kein")
        assertEquals("Problem", result.best)
        // Known valid word: offer as 1-tap chip without forcibly hijacking intentional typing.
        assertFalse(result.replacesOnSpace)
    }

    @Test
    fun pixelRegressionHeiltnOffersHeilt() {
        val result = engine.suggestions("heiltn", previousWord = "pala")
        val offered = listOfNotNull(result.best, result.second).map { it.lowercase() }
        assertTrue("Expected 'heilt' in $offered", "heilt" in offered)
    }

    @Test
    fun prefixCompletionWorksForLongGermanWords() {
        val result = engine.suggestions("Verant")
        val offered = listOfNotNull(result.best, result.second)
        assertTrue("Expected Verantwortung in $offered", "Verantwortung" in offered)
        assertFalse("Prefix completion must never auto-replace on Space", result.replacesOnSpace)
    }

    @Test
    fun nextWordPredictionPopulatesAfterSpace() {
        val afterVielen = engine.suggestions("", previousWord = "vielen")
        assertTrue(afterVielen.isNextWordPrediction)
        val offered = listOfNotNull(afterVielen.typed, afterVielen.best, afterVielen.second)
            .map { it.lowercase() }
        assertTrue("Expected 'dank' after 'vielen', got $offered", "dank" in offered)
    }

    @Test
    fun dachReplaySuiteHitsHighAccuracyAcrossFiftyRealCases() {
        // Pair of (typed, previousWord) -> expected word in top-2 suggestions.
        val cases = listOf(
            Triple("beranrwortung", "die", "Verantwortung"),
            Triple("Proben", "kein", "Problem"),
            Triple("heiltn", "pala", "heilt"),
            Triple("heutw", "ich", "heute"),
            Triple("morgwn", "bis", "morgen"),
            Triple("wichtug", "sehr", "wichtig"),
            Triple("zusammem", "wir", "zusammen"),
            Triple("eigentluch", "das", "eigentlich"),
            Triple("vielleucht", "und", "vielleicht"),
            Triple("Deutscjland", "in", "Deutschland"),
            Triple("Oesterreich", "in", "Österreich"),
            Triple("Wochenendr", "am", "Wochenende"),
            Triple("Gespraech", "ein", "Gespräch"),
            Triple("Nachrichr", "eine", "Nachricht"),
            Triple("Telefin", "am", "Telefon"),
            Triple("Termim", "einen", "Termin"),
            Triple("Arbeir", "zur", "Arbeit"),
            Triple("Wasswr", "ein", "Wasser"),
            Triple("Kaffew", "einen", "Kaffee"),
            Triple("Fruehstueck", "zum", "Frühstück"),
            Triple("Geburtstsg", "zum", "Geburtstag"),
            Triple("Urlsaub", "im", "Urlaub"),
            Triple("Bahnhif", "am", "Bahnhof"),
            Triple("Flughafem", "zum", "Flughafen"),
            Triple("Rechnumg", "die", "Rechnung"),
            Triple("Vertrsg", "der", "Vertrag"),
            Triple("Unternehnen", "das", "Unternehmen"),
            Triple("Entwicklumg", "die", "Entwicklung"),
            Triple("Tastatue", "die", "Tastatur"),
            Triple("Problen", "kein", "Problem"),
            Triple("kommem", "wir", "kommen"),
            Triple("macheb", "wir", "machen"),
            Triple("schreibem", "ich", "schreiben"),
            Triple("sprechem", "wir", "sprechen"),
            Triple("verstehem", "ich", "verstehen"),
            Triple("arbwiten", "wir", "arbeiten"),
            Triple("versuchem", "wir", "versuchen"),
            Triple("natuerlich", "ja", "natürlich"),
            Triple("wirklixh", "das", "wirklich"),
            Triple("einfacj", "ganz", "einfach"),
            Triple("schnellw", "eine", "schnelle"),
            Triple("besswr", "viel", "besser"),
            Triple("immwr", "wie", "immer"),
            Triple("wiedwr", "mal", "wieder"),
            Triple("schom", "ich", "schon"),
            Triple("warun", "aber", "warum"),
            Triple("darun", "es", "darum"),
            Triple("stunde", "eine", "Stunde"),
            Triple("zeit", "keine", "Zeit"),
            Triple("frage", "eine", "Frage")
        )

        var hits = 0
        val misses = mutableListOf<String>()
        for ((typed, prev, expected) in cases) {
            val res = engine.suggestions(typed, previousWord = prev)
            val top2 = listOfNotNull(res.best, res.second)
            if (top2.any { it.equals(expected, ignoreCase = true) }) {
                hits++
            } else {
                misses.add("$typed (after '$prev') -> got $top2, expected $expected")
            }
        }
        val accuracy = hits.toDouble() / cases.size
        assertTrue(
            "DACH replay accuracy ${(accuracy * 100).toInt()}% ($hits/${cases.size}) below 90%! Misses: $misses",
            accuracy >= 0.90
        )
    }

    @Test
    fun distantNonsenseNeverTriggersAbsurdAutocorrect() {
        val res = engine.suggestions("xkqzvblmnpqr")
        assertFalse(res.replacesOnSpace)
        assertTrue("Expected no absurd match for nonsense, got ${res.best}", res.best == null)
    }

    @Test
    fun twoHundredKeystrokesStayWellUnderLatencyBudget() {
        val sampleWords = listOf(
            "beranrwortung", "Verant", "Proben", "heutw", "morgwn",
            "wichtug", "vielleucht", "Tastatue", "Nachrichr", "Problen"
        )
        // Warm up JIT.
        repeat(20) { engine.suggestions(sampleWords[it % sampleWords.size], previousWord = "kein") }

        val startNs = System.nanoTime()
        val iterations = 200
        for (i in 0 until iterations) {
            val w = sampleWords[i % sampleWords.size]
            val res = engine.suggestions(w, previousWord = "kein", useNeuralLm = false)
            assertNotNull(res)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / iterations
        assertTrue(
            "Average suggestion latency ${"%.2f".format(avgMs)} ms exceeded 5.0 ms budget!",
            avgMs < 5.0
        )
    }
}
