package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationPostProcessorTest {

    private fun stubHomophoneLm(preferredPhrases: Set<String>, margin: Double = 3.5): TypingLanguageModel =
        object : TypingLanguageModel {
            override val isReady: Boolean = true
            override fun scoreClause(text: String): Double? = null

            override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> {
                return candidates.map { cand ->
                    val clause = "$prefix$cand$suffix".lowercase()
                    val hits = preferredPhrases.count { clause.contains(it.lowercase()) }
                    -10.0 + hits * margin
                }
            }
        }

    @Test
    fun fixesClassicGermanHomophonesWhenLmIsConfident() {
        val lm = stubHomophoneLm(
            setOf(
                "hoffe, dass ihr",
                "alle seit 14:30",
                "im meeting seid",
                "wieder da",
                "er isst gern",
                "es fiel mir",
                "das ist wahr",
                "wenn du zeit"
            )
        )
        val processor = DictationPostProcessor(typingLM = lm, minLmGainNats = 2.0)

        val r1 = processor.refine("Ich hoffe, das ihr alle seid 14:30 Uhr im Meeting seit.")
        assertEquals("Ich hoffe, dass ihr alle seit 14:30 Uhr im Meeting seid.", r1.text)
        assertEquals(3, r1.homophoneFixes)

        val r2 = processor.refine("Er ist gern Pizza und es viel mir schwer, wider da zu sein.")
        assertEquals("Er isst gern Pizza und es fiel mir schwer, wieder da zu sein.", r2.text)
        assertEquals(3, r2.homophoneFixes)

        val r3 = processor.refine("Das ist war, wen du Zeit hast.")
        assertEquals("Das ist wahr, wenn du Zeit hast.", r3.text)
        assertEquals(2, r3.homophoneFixes)
    }

    @Test
    fun preservesSentenceStartCapitalizationAndNounCasingOnSwap() {
        val lm = stubHomophoneLm(setOf("dass du kommst", "seit gestern", "der mann steht"))
        val processor = DictationPostProcessor(typingLM = lm, minLmGainNats = 2.0)

        assertEquals("Dass du kommst, freut mich.", processor.refine("Das du kommst, freut mich.").text)
        assertEquals("Hallo! Seit gestern regnet es.", processor.refine("Hallo! Seid gestern regnet es.").text)
        assertEquals("Der Mann steht dort.", processor.refine("Der man steht dort.").text)
    }

    @Test
    fun conservativeMarginNeverRewritesOnWeakLmPreference() {
        val weakLm = stubHomophoneLm(setOf("hoffe, dass du"), margin = 1.2)
        val processor = DictationPostProcessor(typingLM = weakLm, minLmGainNats = 2.0)

        val input = "Ich hoffe, das du kommst."
        val res = processor.refine(input)
        assertEquals(input, res.text)
        assertEquals(0, res.replacements)
    }

    @Test
    fun privacyFlagDisablesNeuralLmPostProcessing() {
        var lmCalled = false
        val spyLm = object : TypingLanguageModel {
            override val isReady: Boolean = true
            override fun scoreClause(text: String): Double? {
                lmCalled = true
                return -1.0
            }

            override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> {
                lmCalled = true
                return candidates.map { -1.0 }
            }
        }
        val processor = DictationPostProcessor(typingLM = spyLm)
        val res = processor.refine("Ich hoffe, das klappt.", allowLm = false)
        assertEquals("Ich hoffe, das klappt.", res.text)
        assertTrue(!lmCalled)
    }

    @Test
    fun personalVocabularyRestoresCaseJoinsSplitBrandsAndFixesPhoneticNearMatches() {
        val freq = WordFrequency.load(
            wordsStream = "Haus\t50000\nProblem\t30000\nheute\t40000\nStraße\t25000\n".byteInputStream()
        )
        val processor = DictationPostProcessor(frequency = freq, typingLM = NoOpTypingLanguageModel)
        val vocab = setOf("OpenDictate", "Pull-Request", "Claessens", "FluidAudio", "Haushalt")

        // 2-word split brand & hyphenated Denglisch join:
        assertEquals(
            "Ich teste OpenDictate für meinen Pull-Request.",
            processor.refine("Ich teste Open Dictate für meinen Pull Request.", personalWords = vocab).text
        )

        // Exact case-insensitive restoration:
        assertEquals(
            "Mit OpenDictate und FluidAudio läuft alles lokal.",
            processor.refine("Mit opendictate und fluidaudio läuft alles lokal.", personalWords = vocab).text
        )

        // Close phonetic / spelling match for rare/OOV names:
        assertEquals(
            "Hallo Herr Claessens, Opendictate-Update: OpenDictate läuft!",
            processor.refine("Hallo Herr Claessen, Opendictate-Update: Opendiktat läuft!", personalWords = vocab).text
        )

        // Common German words must NEVER be clobbered by a similar personal word:
        assertEquals(
            "Das Haus hat heute kein Problem an der Straße.",
            processor.refine("Das Haus hat heute kein Problem an der Straße.", personalWords = setOf("Hause", "Probleme", "heutig")).text
        )
    }

    @Test
    fun fiftySentenceDachFaithfulTranscriptionAndLatencyGuard() {
        val sentences = listOf(
            "Guten Morgen, ich bin gleich im Büro.",
            "Die Straße 89 aus dem 19. Jahrhundert heißt wirklich so.",
            "Um 14:30 Uhr startet unser Meeting mit dem Team aus Wien.",
            "In Zürich kostet der Kaffee heute 5,50 Franken.",
            "Schick mir bitte kurz das Update für meine Einkaufsliste!",
            "Mein Pull-Request für die Krankenkasse-App ist größer als gedacht.",
            "Können wir das morgen Vormittag noch einmal durchgehen?",
            "Bitte vergiss die Rechnung für die Steuerberatung nicht.",
            "Der Zug nach München hat leider 15 Minuten Verspätung.",
            "Grüezi miteinander, passt euch Donnerstag um 10:00 Uhr?",
            "Servus, ich schau mir das nach dem Mittagessen an.",
            "Alle Daten bleiben zu 100 Prozent lokal auf dem Gerät.",
            "Wir brauchen weder ein Konto noch einen API-Schlüssel.",
            "Die Tastatur reagiert jetzt ohne jede Verzögerung.",
            "Bei der Adresse fehlt noch die Postleitzahl 80331.",
            "Ich habe den Termin auf Dienstag verschoben.",
            "Kannst du mir die PDF-Datei per E-Mail schicken?",
            "Das neue Release läuft auf iPhone 15 und Pixel stabil.",
            "Achtung: Die Baustelle auf der Autobahn dauert bis Freitag.",
            "Wir treffen uns am Hauptbahnhof direkt vor dem Ausgang.",
            "Das Rezept braucht 250 Gramm Mehl und drei Eier.",
            "Nach dem Training trinke ich erstmal ein großes Glas Wasser.",
            "Die Sicherung löscht alte Aufnahmen nach 24 Stunden automatisch.",
            "Im Dunkelmodus ist der Kontrast jetzt deutlich angenehmer.",
            "Bitte trag den Namen korrekt ins Formular ein.",
            "Am Wochenende fahren wir wahrscheinlich an den Bodensee.",
            "Der Akku hält problemlos bis zum Abend durch.",
            "Für den Urlaub müssen wir noch die Pässe kontrollieren.",
            "Die Lieferung kommt voraussichtlich zwischen 9:00 und 12:00 Uhr.",
            "Ich rufe dich zurück, sobald ich aus dem Gespräch raus bin.",
            "Das Wetter in Hamburg wird morgen wieder etwas sonniger.",
            "Der Arzttermin in Graz wurde auf nächste Woche verlegt.",
            "Unser Server läuft komplett im eigenen Heimnetz.",
            "Die Qualität der Spracherkennung hat sich spürbar verbessert.",
            "Kannst du kurz prüfen, ob die Heizung ausgeschaltet ist?",
            "Der Schlüssel liegt auf der Kommode im Flur.",
            "Wir sollten die Präsentation noch einmal gemeinsam testen.",
            "Zum Geburtstag schenken wir ihr ein neues Fahrrad.",
            "Der Artikel beschreibt die Unterschiede sehr verständlich.",
            "Am Freitagabend gehen wir mit Freunden italienisch essen.",
            "Die neue Version spart über 140 Megabyte Speicherplatz.",
            "Bitte achte auf die richtige Schreibweise mit ß.",
            "Nach dem Neustart war das Problem sofort behoben.",
            "Das Paket wurde beim Nachbarn im zweiten Stock abgegeben.",
            "Ich habe gerade noch kurz im Kalender nachgeschaut.",
            "Die Anleitung ist kurz, klar und gut lesbar.",
            "Falls noch Fragen auftauchen, melde dich einfach direkt.",
            "Der Hund freut sich jeden Morgen auf den Spaziergang.",
            "Die Musik im Café war heute angenehm leise.",
            "Vielen Dank für deine schnelle Rückmeldung!"
        )
        assertEquals(50, sentences.size)

        // Neutral LM (equal scores for all candidates): must produce ZERO unwanted rewrites on all 50 sentences!
        val neutralLm = object : TypingLanguageModel {
            override val isReady: Boolean = true
            override fun scoreClause(text: String): Double = -3.0
            override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> =
                candidates.map { -3.0 }
        }
        val processor = DictationPostProcessor(typingLM = neutralLm)

        val startNs = System.nanoTime()
        for (sentence in sentences) {
            val res = processor.refine(sentence, personalWords = setOf("OpenDictate", "Pull-Request"))
            assertEquals("Faithful transcription must not rewrite: $sentence", sentence, res.text)
            assertEquals(0, res.replacements)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / sentences.size
        assertTrue("Expected < 5 ms average post-processing overhead, got ${avgMs}ms", avgMs < 5.0)
    }
}
