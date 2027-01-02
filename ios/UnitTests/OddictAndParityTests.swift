import UIKit
import XCTest

@testable import OpenDictateiOS

@MainActor
final class OddictAndParityTests: XCTestCase {
    private struct EmptyChecker: SpellChecking {
        func isWord(_ word: String, language: String) -> Bool { false }
        func guesses(for word: String, language: String) -> [String] { [] }
        func completions(for prefix: String, language: String) -> [String] { [] }
    }

    func testBundled210kOddictLoadsViaMemoryMapAndServesDachIntelligence() throws {
        let freq = WordFrequency.bundled()
        XCTAssertTrue(freq.isMemoryMappedOddict, "Expected bundled dach-v3.oddict mmap store")
        XCTAssertGreaterThanOrEqual(freq.size, 200_000)

        // Core frequencies, shortcuts, colloquial non-pollution, and strict nouns.
        XCTAssertGreaterThan(freq.count("nicht"), 50_000)
        XCTAssertEqual(freq.shortcutTarget("gehts"), "geht's")
        XCTAssertEqual(freq.shortcutTarget("nich"), "nicht")
        XCTAssertTrue(freq.isColloquial("nehm"))
        XCTAssertTrue(freq.isColloquial("digga"))
        XCTAssertFalse(
            freq.completions(prefix: "nehm", maxResults: 5).contains("nehm"),
            "Clipped colloquial apocope must never pollute standard completions")
        XCTAssertTrue(freq.completions(prefix: "entschul", maxResults: 5).contains("Entschuldigung"))
        XCTAssertTrue(freq.isStrictCapitalNoun("wochenende"))

        // Sentence starters (^bos), bigrams, and conversational trigrams.
        let starters = freq.sentenceStartWords(maxResults: 3)
        XCTAssertEqual(starters.count, 3)
        XCTAssertTrue(starters.allSatisfy { $0.first?.isUppercase == true })

        var engine = Autocorrect()
        engine.checker = EmptyChecker()
        engine.frequency = freq

        // Next-word suggestions including German Mittelfeld particle skipping ("ich nehme mir auch ___").
        let nextAfterGuten = engine.nextWordSuggestions(before: "Guten ", maxResults: 3)
        XCTAssertFalse(nextAfterGuten.isEmpty)
        let nextAfterNehmeMirAuch = engine.nextWordSuggestions(before: "Ich nehme mir auch ", maxResults: 3)
        XCTAssertTrue(
            !Set(nextAfterNehmeMirAuch).isDisjoint(with: ["frei", "Zeit", "Urlaub"]),
            "Expected idiomatic frame prediction, got \(nextAfterNehmeMirAuch)")

        // Productive 2-/3-stem German compounds stay intact instead of being mangled or split.
        for compound in ["Feierabendbier", "Parkplatzproblem", "Wochenendplanung"] {
            XCTAssertNotNil(engine.recognizeGermanCompound(compound), "Compound not recognized: \(compound)")
            let sug = engine.suggestions(for: compound)
            XCTAssertFalse(sug.replacesOnSpace, "Valid compound \(compound) must not be replaced on Space")
        }

        // Dominant umlaut/ß digraph upgrades.
        let ueber = engine.suggestions(for: "ueber")
        XCTAssertEqual(ueber.best, "über")
        XCTAssertTrue(ueber.replacesOnSpace)
    }

    func testSwipeDecoderDecodesNoisyGermanQwertzTraces() {
        let freq = WordFrequency.bundled()
        var decoder = SwipeDecoder(frequency: freq)
        XCTAssertFalse(decoder.frequency.isEmpty)

        func trace(for word: String, jitter: Double = 0.14) -> [SwipeDecoder.TracePoint] {
            let anchors = word.compactMap { Autocorrect.keyPosition($0) }
            var pts: [SwipeDecoder.TracePoint] = []
            for idx in 0..<anchors.count {
                let a = anchors[idx]
                let jx = (idx.isMultiple(of: 2) ? 1.0 : -1.0) * jitter
                let jy = (idx.isMultiple(of: 3) ? -0.08 : 0.08)
                pts.append(SwipeDecoder.TracePoint(col: a.col + jx, row: a.row + jy))
                if idx + 1 < anchors.count {
                    let b = anchors[idx + 1]
                    for step in 1...3 {
                        let t = Double(step) / 4.0
                        pts.append(
                            SwipeDecoder.TracePoint(
                                col: a.col + (b.col - a.col) * t,
                                row: a.row + (b.row - a.row) * t))
                    }
                }
            }
            return pts
        }

        for target in ["hallo", "danke", "morgen", "wochenende"] {
            let decoded = decoder.decode(points: trace(for: target), maxResults: 3)
            XCTAssertTrue(
                decoded.map { $0.lowercased() }.contains(target),
                "Expected \(target) in top-3 swipe results, got \(decoded)")
        }
        XCTAssertEqual(decoder.decode(points: trace(for: "hallo"), maxResults: 3).first?.lowercased(), "hallo")

        // Personal vocabulary word in ownWords is decoded cleanly via swipe too.
        let custom = decoder.decode(
            points: trace(for: "opendictate", jitter: 0.06),
            maxResults: 3,
            ownWords: ["OpenDictate"])
        XCTAssertEqual(custom.first, "OpenDictate")
    }

    func testRetroactiveRepairFixesPreviousWordAndSupportsOneTapUndo() {
        let freq = WordFrequency(
            words: "ich\t90000\nkam\t12000\nvom\t25000\nvon\t95000\nder\t180000\n",
            pairs: "kam vom\t400\nkam von\t450\nvom der\t2\nvon der\t6400\n")
        let repair = RetroactiveRepair()
        repair.frequency = freq

        repair.recordCommittedWord(
            prefixBeforeWord: "ich kam ",
            committedWord: "vom",
            candidates: ["von"],
            now: 100)

        let action = repair.evaluate(
            currentTextBeforeCursor: "ich kam vom der ",
            nextWord: "der",
            trailingSeparator: " ",
            now: 101)
        XCTAssertNotNil(action)
        XCTAssertEqual(action?.deleteChars, "vom der ".count)
        XCTAssertEqual(action?.replacement, "von der ")

        // 1-tap Backspace undo restores "vom der " and suppresses ("vom" -> "von") for the session.
        let undo = repair.consumeUndoIfApplicable(currentTextBeforeCursor: "ich kam von der ")
        XCTAssertNotNil(undo)
        XCTAssertEqual(undo?.restoreText, "vom der ")

        repair.recordCommittedWord(
            prefixBeforeWord: "ich kam ",
            committedWord: "vom",
            candidates: ["von"],
            now: 102)
        XCTAssertNil(
            repair.evaluate(
                currentTextBeforeCursor: "ich kam vom der ",
                nextWord: "der",
                trailingSeparator: " ",
                now: 103),
            "Undone retroactive pair must stay suppressed in session")
    }

    func testLearnedCorrectionsPairSuppressionAndFourGateDictationFilter() {
        let store = LearnedCorrectionsStore()

        // First undo immediately suppresses the unwanted pair, promotes only on second confirmation.
        XCTAssertFalse(store.recordAutocorrectUndo(originalTyped: "servs", unwantedReplacement: "servus"))
        XCTAssertTrue(store.isPairSuppressed(typedWord: "servs", candidateReplacement: "servus"))
        XCTAssertFalse(store.isPairSuppressed(typedWord: "servs", candidateReplacement: "Server"))
        XCTAssertTrue(store.recordAutocorrectUndo(originalTyped: "servs", unwantedReplacement: "servus"))

        // Gate 3 rejects semantic/time rewrites ("heute" -> "morgen").
        store.recordFreshDictation(
            prefixBeforeInsert: "",
            dictatedText: "Wir treffen uns heute um acht",
            now: 200)
        XCTAssertNil(
            store.evaluatePostDictationEdit(
                currentTextBeforeCursor: "Wir treffen uns morgen um acht",
                now: 205))

        // Gate 1+2 accept phonetic name repair ("Sigi" -> "Siggi") and compound join ("Open Dictate" -> "OpenDictate").
        store.recordFreshDictation(
            prefixBeforeInsert: "Hallo, ",
            dictatedText: "ich schreibe Sigi gleich",
            now: 300)
        let firstEdit = store.evaluatePostDictationEdit(
            currentTextBeforeCursor: "Hallo, ich schreibe Siggi gleich",
            now: 304)
        XCTAssertEqual(firstEdit?.spokenWrong, "Sigi")
        XCTAssertEqual(firstEdit?.userRight, "Siggi")
        XCTAssertEqual(firstEdit?.autoPromoted, false)

        store.confirmDictationReplacement(spokenWrong: "Sigi", userRight: "Siggi")
        XCTAssertEqual(store.learnedReplacementsSnapshot()["sigi"], "Siggi")

        store.recordFreshDictation(
            prefixBeforeInsert: "",
            dictatedText: "Das ist Open Dictate auf dem iPhone",
            now: 400)
        let joinEdit = store.evaluatePostDictationEdit(
            currentTextBeforeCursor: "Das ist OpenDictate auf dem iPhone",
            now: 403)
        XCTAssertEqual(joinEdit?.spokenWrong, "Open Dictate")
        XCTAssertEqual(joinEdit?.userRight, "OpenDictate")
    }

    func testLocalClipboardBoundsAndPersonalVocabularyParsing() {
        final class ClockBox: @unchecked Sendable {
            var now: TimeInterval = 1_000
        }
        let clock = ClockBox()
        let store = LocalClipboardStore(clock: { clock.now })

        store.record("geheim", isSensitive: true)
        XCTAssertTrue(store.listValid().isEmpty, "Sensitive clips must never be stored")

        for idx in 1...18 {
            clock.now += 1
            store.record("Clip \(idx)")
        }
        XCTAssertEqual(store.listValid().count, LocalClipboardStore.maxItems)
        XCTAssertEqual(store.listValid().first?.text, "Clip 18")

        clock.now += LocalClipboardStore.ttlSeconds + 10
        XCTAssertTrue(store.listValid().isEmpty, "Clips older than 60 minutes must expire automatically")

        let parsed = KeyboardPersonalVocabulary.parse(
            "OpenDictate, Zürich\nsigi -> Siggi; mfg => Mit freundlichen Grüßen")
        XCTAssertEqual(parsed.biasingWords, ["OpenDictate", "Zürich", "Siggi", "Mit freundlichen Grüßen"])
        XCTAssertTrue(parsed.ownWords.contains("OpenDictate"))
        XCTAssertTrue(parsed.ownWords.contains("Siggi"))
        XCTAssertEqual(parsed.shortcuts["sigi"], "Siggi")
        XCTAssertEqual(parsed.shortcuts["mfg"], "Mit freundlichen Grüßen")
    }
}
