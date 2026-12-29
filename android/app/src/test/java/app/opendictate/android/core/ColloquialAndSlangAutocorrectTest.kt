package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Real-world everyday WhatsApp/chat benchmark against the full production dictionaries
 * (`wortschatz-de.txt` + `wortschatz-de-pairs.txt` + `dach-alltag.txt`).
 *
 * Ensures colloquial German, apostrophe contractions, regional AT/CH terms, uncensored
 * profanity/slang, umlaut/ss digraphs, low-frequency single-key slips, and productive
 * German compounds all work with sub-5ms latency.
 */
class ColloquialAndSlangAutocorrectTest {

    companion object {
        private lateinit var freq: WordFrequency

        @JvmStatic
        @BeforeClass
        fun loadRealDictionaries() {
            val words = locateFile("ios/Keyboard/wortschatz-de.txt")
            val pairs = locateFile("ios/Keyboard/wortschatz-de-pairs.txt")
            val alltag = locateFile("ios/Keyboard/dach-alltag.txt")
            words.inputStream().use { w ->
                pairs.inputStream().use { p ->
                    alltag.inputStream().use { e ->
                        freq = WordFrequency.load(w, p, e)
                    }
                }
            }
        }

        private fun locateFile(relPath: String): File {
            val candidates = listOf(
                File(relPath),
                File("..", relPath),
                File("../..", relPath)
            )
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not locate $relPath from ${File(".").absolutePath}")
        }
    }

    @Test
    fun apostropheContractionsStayIntactAndAutoExpandWhenTypedWithoutApostrophe() {
        val engine = AutocorrectEngine(frequency = freq)

        // Word boundary extraction preserves apostrophes (both ASCII ' and curly ’):
        assertEquals("geht's", AutocorrectEngine.currentWordBefore("Wie geht's"))
        assertEquals("hab’s", AutocorrectEngine.currentWordBefore("Ich hab’s"))
        assertEquals("Wie", AutocorrectEngine.previousWordBefore("Wie geht's"))
        assertEquals("geht's", AutocorrectEngine.previousWordBefore("Wie geht's dir"))

        // Auto-expansion of apostrophe-less contractions (DE + EN):
        val expected = mapOf(
            "gehts" to "geht's",
            "Gehts" to "Geht's",
            "gibts" to "gibt's",
            "habs" to "hab's",
            "machs" to "mach's",
            "kanns" to "kann's",
            "wirds" to "wird's",
            "wars" to "war's",
            "stimmts" to "stimmt's",
            "klappts" to "klappt's",
            "läufts" to "läuft's",
            "dont" to "don't",
            "Dont" to "Don't",
            "cant" to "can't",
            "wont" to "won't",
            "didnt" to "didn't",
            "thats" to "that's",
            "youre" to "you're"
        )
        for ((typed, want) in expected) {
            val sug = engine.suggestions(typed)
            assertEquals("Expected contraction '$want' for '$typed'", want, sug.best)
            assertTrue("Expected auto-replace on Space for '$typed' -> '$want'", sug.replacesOnSpace)
        }

        // Typed WITH apostrophe already -> recognized as valid, never mangled:
        for (ok in listOf("geht's", "gibt's", "hab's", "don't", "can't", "it's", "that's")) {
            val sug = engine.suggestions(ok)
            assertFalse("'$ok' must not be autocorrected away (got ${sug.best})", sug.replacesOnSpace)
        }
    }

    @Test
    fun colloquialSlangRegionalAndUncensoredProfanityAreKnownAndNeverMangled() {
        val engine = AutocorrectEngine(frequency = freq)
        val mustNeverBeAutocorrectedAway = listOf(
            // Colloquial & chat German (note: "nich", "is", "ma" are deliberate typo shortcuts per Dec 27 decision)
            "hab", "nehm", "nix", "ne", "nen", "nem", "ner", "okay", "ok", "jup", "nope",
            "vllt", "moin", "servus", "grüezi", "tschüss", "achso", "naja", "gechillt", "gezockt",
            // Modern slang & regional AT/CH
            "digga", "krass", "geil", "bock", "chillen", "mega", "stabil", "cringe", "safe", "nice",
            "brudi", "bro", "leiwand", "oida", "bissl", "schmarrn", "deppert", "velo",
            // Uncensored profanity & insults
            "scheiße", "scheisse", "scheiß", "ficken", "fick", "gefickt", "verfickt", "abgefuckt",
            "arsch", "arschloch", "kacke", "verkackt", "verdammt", "kotzen", "wichser",
            "hurensohn", "fotze", "bastard", "idiot", "vollidiot", "depp", "trottel",
            "vollpfosten", "verpiss", "verpissen", "angepisst", "bullshit", "fuck", "fucking", "shit",
            // Denglisch & everyday tech
            "WhatsApp", "mindblowing", "laggy", "smooth", "sorry", "feedback", "update", "meeting"
        )

        for (word in mustNeverBeAutocorrectedAway) {
            assertTrue("Expected '$word' in merged dictionary", freq.isKnown(word))
            val sug = engine.suggestions(word)
            // Only legitimate noun capitalization is ever allowed on known words; never replacing with a different word!
            if (sug.replacesOnSpace && sug.best != null) {
                assertTrue(
                    "Word '$word' was mangled into '${sug.best}'!",
                    sug.best.equals(word, ignoreCase = true)
                )
            }
        }

        // Typos in slang & profanity fix cleanly to the real word (not to censored newspaper words!):
        assertEquals("Scheiße", engine.suggestions("scheise").best)
        assertEquals("geil", engine.suggestions("geol").best)
        assertEquals("digga", engine.suggestions("digha").best)
        assertEquals("Kacke", engine.suggestions("kake").best)
    }

    @Test
    fun umlautDigraphsLowFreqSlipsTwoLetterDropsAndCompoundsAllWorkFast() {
        val engine = AutocorrectEngine(frequency = freq)

        // Umlaut / ß digraph rewrites (ae/oe/ue/ss -> ä/ö/ü/ß):
        assertEquals("für", engine.suggestions("fuer").best)
        assertEquals("über", engine.suggestions("ueber").best)
        assertEquals("können", engine.suggestions("koennen").best)
        assertEquals("müssen", engine.suggestions("muessen").best)
        assertEquals("Straße", engine.suggestions("strasse").best)
        assertEquals("außerdem", engine.suggestions("ausserdem").best)
        assertEquals("größer", engine.suggestions("groesser").best)

        // Direct single-key QWERTZ slips & missing double letters (previously missed by bucket quotas!):
        assertEquals("spazieren", engine.suggestions("spazueren").best)
        assertEquals("probieren", engine.suggestions("proboeren").best)
        assertEquals("schreiben", engine.suggestions("schreuben").best)
        assertEquals("vielleicht", engine.suggestions("vileicht").best)
        assertEquals("kommen", engine.suggestions("komen").best)
        assertEquals("wahrscheinlich", engine.suggestions("wahrschinlich").best)
        assertEquals("eigentlich", engine.suggestions("eigntlich").best)

        // Productive German compounds absent from 50k list must NOT be mangled into garbage:
        for (compound in listOf("Parkplatzproblem", "Fahrradkeller", "Wochenendplanung", "Krankenkassenkarte")) {
            val sug = engine.suggestions(compound)
            assertFalse("Valid German compound '$compound' was mangled into '${sug.best}'!", sug.replacesOnSpace)
        }

        // Tapping a capitalized non-noun (e.g. dictation wrote "... Vor 7 Uhr") offers lowercase "vor" as 1-tap chip.
        val vorSug = engine.suggestions("Vor")
        val vorChips = listOfNotNull(vorSug.best, vorSug.second)
        assertTrue("Expected lowercase 'vor' in $vorChips", "vor" in vorChips)
        assertFalse("Lowercase chip must not auto-replace on Space", vorSug.replacesOnSpace)
        val hundeChips = listOfNotNull(engine.suggestions("Hunde").best, engine.suggestions("Hunde").second)
        assertFalse("True noun 'Hunde' should not offer lowercase 'hunde'", "hunde" in hundeChips)

        // Latency guard across 120 realistic WhatsApp typos & slang lookups (< 5 ms average):
        val probes = listOf(
            "gehts", "dont", "scheise", "geol", "digha", "fuer", "ueber", "strasse",
            "spazueren", "proboeren", "vileicht", "wahrschinlich", "beranrwortung",
            "Parkplatzproblem", "hab", "digga", "scheiße", "ficken", "kake", "eigntlich"
        )
        // Warm up JIT
        for (p in probes) engine.suggestions(p, previousWord = "ich", useNeuralLm = false)
        val startNs = System.nanoTime()
        repeat(6) {
            for (p in probes) engine.suggestions(p, previousWord = "ich", useNeuralLm = false)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / (probes.size * 6)
        assertTrue("Expected < 5.0 ms average per lookup, got ${"%.2f".format(avgMs)} ms", avgMs < 5.0)
    }
}
