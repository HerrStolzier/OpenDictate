import Foundation
import Testing

@testable import OpenDictateCore

@Suite("Dictation post-check")
struct DictationPostCheckTests {
    private struct StubScorer: SequenceLogProbScorer {
        let maxContextTokens: Int = 128
        let preferredSnippets: [String: Double]

        func encode(_ text: String) -> [Int32] {
            // Deterministic reversible encoding for unit tests: store UTF-8 bytes as token IDs.
            Array(text.utf8).map { Int32($0) }
        }

        func score(tokens: [Int32]) -> Double? {
            let bytes = tokens.compactMap { UInt8(exactly: $0) }
            guard let text = String(bytes: bytes, encoding: .utf8) else { return nil }
            var total = -10.0
            for (needle, value) in preferredSnippets where text.contains(needle) {
                total += value
            }
            return total
        }
    }

    @Test("Personal vocabulary aligns exact casing without touching surrounding words")
    func personalVocabularyAlignsCasing() {
        let vocab = PersonalVocabulary.parse(prompt: "OpenDictate, Basti; Parakeet\nFluidAudio\nmehrere Wörter")
        let checker = DictationPostCheck(scorer: nil)
        let input = "Hallo basti, opendictate nutzt parakeet und fluidaudio lokal."
        let expected = "Hallo Basti, OpenDictate nutzt Parakeet und FluidAudio lokal."
        #expect(checker.verify(input, vocabulary: vocab) == expected)
    }

    @Test("Personal vocabulary protects terms from LM homophone flips")
    func personalVocabularyProtectsTerms() {
        let vocab = PersonalVocabulary(terms: ["Seit"])
        let scorer = StubScorer(preferredSnippets: ["Seid": -1.0, "Seit": -9.0])
        let checker = DictationPostCheck(scorer: scorer)
        #expect(checker.verify("Seit ihr schon da?", vocabulary: vocab) == "Seit ihr schon da?")
    }

    @Test("Confident homophone gain flips single token and preserves punctuation and sentence start")
    func flipsConfidentHomophonesOnly() {
        let scorer = StubScorer(preferredSnippets: [
            "dass es regnet": -2.0,
            "das es regnet": -7.5,
            "Seid ihr": -2.0,
            "Seit ihr": -6.0
        ])
        let checker = DictationPostCheck(scorer: scorer)
        #expect(
            checker.verify("Ich glaube, das es regnet. Seit ihr schon da?")
                == "Ich glaube, dass es regnet. Seid ihr schon da?")
    }

    @Test("Ambiguous margin below threshold leaves original transcript untouched")
    func leavesAmbiguousHomophonesUnchanged() {
        let scorer = StubScorer(preferredSnippets: [
            "dass": -4.0,
            "das": -5.5  // delta = 1.5 < default 2.0
        ])
        let checker = DictationPostCheck(scorer: scorer)
        let input = "Ich sehe das Haus."
        #expect(checker.verify(input) == input)
    }

    @Test("Sentence-internal nominalization flips only with strong margin; acronyms stay intact")
    func flipsSentenceInternalCapitalizationAndProtectsAcronyms() {
        let scorer = StubScorer(preferredSnippets: [
            "Das Essen war": 8.0,
            "Das essen war": 2.0,
            "Dass ": -5.0,
            "ihm": 5.0,
            "IM": -5.0
        ])
        let checker = DictationPostCheck(scorer: scorer)
        #expect(checker.verify("Das essen war gut, IM bleibt gleich.") == "Das Essen war gut, IM bleibt gleich.")
    }

    @Test("Never alters non-candidate words, whitespace, or line breaks")
    func neverRewritesNonCandidateSentences() {
        let scorer = StubScorer(preferredSnippets: [:])
        let checker = DictationPostCheck(scorer: scorer)
        let input = "Hallo Welt!\n  Zwei   Leerzeichen bleiben exakt."
        #expect(checker.verify(input) == input)
    }

    @Test("ByteLevel BPE tokenizer handles UTF-8 umlauts, spaces, and both merge formats")
    func byteLevelBPETokenizerEncodesGerman() throws {
        let json: [String: Any] = [
            "model": [
                "type": "BPE",
                "vocab": [
                    "<|endoftext|>": 0,
                    "<|pad|>": 1,
                    "d": 2,
                    "a": 3,
                    "s": 4,
                    "da": 5,
                    "das": 6,
                    "dass": 7,
                    "Ġ": 8,
                    "Ġd": 9,
                    "Ġdas": 10,
                    "Ã": 11,
                    "Ł": 12,
                    "ß": 13,
                    "ÃŁ": 14
                ],
                "merges": [
                    ["d", "a"],
                    ["da", "s"],
                    ["das", "s"],
                    "Ġ d",
                    ["Ã", "Ł"]
                ]
            ]
        ]
        let data = try JSONSerialization.data(withJSONObject: json)
        let tokenizer = try ByteLevelBPETokenizer(jsonData: data)
        #expect(tokenizer.encode("dass") == [7])
        #expect(tokenizer.encode("ß") == [14])
        #expect(tokenizer.padTokenID == 1)
        #expect(tokenizer.eosTokenID == 0)
    }

    @Test("Missing Core ML model directory falls back cleanly without crashing")
    func missingModelDirectoryIsSafeNoOp() async {
        let engine = DictationPostCheckEngine()
        let missing = FileManager.default.temporaryDirectory
            .appendingPathComponent("opendictate-missing-\(UUID().uuidString)", isDirectory: true)
        let out = await engine.check(
            "Hallo basti, ich glaube, das klappt.",
            vocabularyPrompt: "Basti",
            modelDirectory: missing
        )
        #expect(out == "Hallo Basti, ich glaube, das klappt.")
    }
}
