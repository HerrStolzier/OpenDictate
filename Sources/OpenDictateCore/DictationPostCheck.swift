import Foundation

/// Causal language-model scorer for short token windows (e.g. `OpenDictate-DE-38M`
/// running locally on CPU in ~2.6 ms). Returns the total log-probability of the
/// token sequence, or `nil` when scoring is unavailable.
public protocol SequenceLogProbScorer: Sendable {
    var maxContextTokens: Int { get }
    func encode(_ text: String) -> [Int32]
    func score(tokens: [Int32]) -> Double?
}

/// User-defined terms (from macOS "Vokabular und Kontext" or iOS settings).
///
/// Personal vocabulary plays two strict roles in post-dictation verification:
/// 1. Protection: a word in the personal vocabulary is never flipped by the LM.
/// 2. Exact spelling/casing: when a dictated single word matches a personal
///    vocabulary entry case-insensitively (e.g. "opendictate" -> "OpenDictate"),
///    its casing is aligned without touching surrounding words.
public struct PersonalVocabulary: Sendable, Equatable {
    private let canonicalByLower: [String: String]

    public var isEmpty: Bool { canonicalByLower.isEmpty }

    public init(terms: [String]) {
        var map: [String: String] = [:]
        for raw in terms {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, !trimmed.contains(where: { $0.isWhitespace }) else { continue }
            let key = trimmed.lowercased()
            if map[key] == nil {
                map[key] = trimmed
            }
        }
        self.canonicalByLower = map
    }

    /// Parses comma-, semicolon-, or newline-separated terms from a settings prompt.
    public static func parse(prompt: String?) -> PersonalVocabulary {
        guard let prompt, !prompt.isEmpty else { return PersonalVocabulary(terms: []) }
        let separators = CharacterSet(charactersIn: ",;\n\r")
        let rawTerms = prompt.components(separatedBy: separators).map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return PersonalVocabulary(terms: rawTerms)
    }

    public func canonicalForm(for word: String) -> String? {
        canonicalByLower[word.lowercased()]
    }

    public func contains(_ word: String) -> Bool {
        canonicalByLower[word.lowercased()] != nil
    }
}

/// Strictly non-rewriting post-dictation verifier for German/DACH transcripts.
///
/// Product contract (`PROJECT.md` — "Treue Abschrift"):
/// - Never paraphrases, inserts, deletes, or reorders words.
/// - Only checks a small, auditable set of German homophone confusion pairs
///   (`das/dass`, `seid/seit`, `wider/wieder`, etc.) and sentence-internal
///   nominalization capitalization pairs (`essen/Essen`, `recht/Recht`, etc.).
/// - Requires a clear log-probability advantage from the local 38M LM before
///   flipping a single token; ambiguous contexts always stay unchanged.
/// - Respects the user's personal vocabulary (exact casing alignment and full
///   protection from LM overrides).
public struct DictationPostCheck: Sendable {
    public struct Configuration: Sendable {
        /// Minimum log-probability gain (in nats) required to flip a homophone pair.
        /// 2.0 nats corresponds to ~7.4x higher probability in context.
        public var homophoneMargin: Double
        /// Minimum log-probability gain (in nats) required to flip sentence-internal capitalization.
        /// 2.5 nats corresponds to ~12.2x higher probability in context.
        public var capitalizationMargin: Double
        /// Words of left and right context fed to the local 32-token LM window.
        public var leftContextWords: Int
        public var rightContextWords: Int

        public init(
            homophoneMargin: Double = 2.0,
            capitalizationMargin: Double = 2.5,
            leftContextWords: Int = 12,
            rightContextWords: Int = 6
        ) {
            self.homophoneMargin = homophoneMargin
            self.capitalizationMargin = capitalizationMargin
            self.leftContextWords = leftContextWords
            self.rightContextWords = rightContextWords
        }
    }

    /// Curated German homophone and spoken boundary-assimilation confusion groups.
    private static let homophoneAlternates: [String: [String]] = [
        "das": ["dass"],
        "dass": ["das"],
        "seid": ["seit"],
        "seit": ["seid"],
        "wider": ["wieder"],
        "wieder": ["wider"],
        "wen": ["wenn"],
        "wenn": ["wen"],
        "den": ["dem", "denn"],
        "dem": ["den"],
        "denn": ["den"],
        "im": ["ihm"],
        "ihm": ["im", "ihn"],
        "in": ["ihn"],
        "ihn": ["in", "ihm"],
        "ihr": ["dir"],
        "dir": ["ihr"],
        "mich": ["mir"],
        "mir": ["mich"],
        "tot": ["Tod"],
        "tod": ["tot"],
        "viel": ["fiel"],
        "fiel": ["viel"],
        "weiß": ["weis"],
        "weis": ["weiß"],
        "man": ["Mann"],
        "mann": ["man"]
    ]

    /// Unambiguous German everyday nouns that ASR sometimes emits in lowercase
    /// (for example after clock times: "um 18 Uhr abfahrt?" -> "um 18 Uhr Abfahrt?").
    private static let strictGermanNouns: Set<String> = [
        "abfahrt", "ankunft", "feierabend", "urlaub", "wochenende", "bahnhof",
        "hauptbahnhof", "flughafen", "geburtstag", "frühstück", "termin", "nachricht",
        "tastatur", "rechnung", "vertrag", "problem", "entscheidung", "verantwortung",
        "entschuldigung", "besprechung"
    ]

    private static let subordinatingConjunctions: Set<String> = [
        "dass", "wenn", "weil", "ob", "wann", "wo", "sobald", "bevor", "nachdem", "falls", "damit"
    ]

    private static let secondPersonPluralVerbs: Set<String> = [
        "seid", "wart", "habt", "könnt", "wollt", "müsst", "sollt", "dürft", "wisst"
    ]

    private static let caseAssimilationPairs: Set<String> = [
        "ihr", "dir", "mich", "mir", "den", "dem", "ihn", "ihm"
    ]

    /// Frequent German words whose lowercase verb/adverb form and capitalized
    /// noun form are both valid and commonly confused by ASR.
    private static let capitalizationStems: Set<String> = [
        "abend", "anfang", "angst", "antwort", "arbeiten", "diktieren", "ende",
        "essen", "fahren", "fliegen", "frage", "geben", "gehen", "gut", "kommen",
        "laufen", "leben", "lernen", "lesen", "machen", "mittag", "morgen",
        "nehmen", "planen", "recht", "schlafen", "schreiben", "schuld", "spielen",
        "sprechen", "teil", "testen", "tippen", "treffen", "trinken", "wissen", "zeit"
    ]

    private let scorer: (any SequenceLogProbScorer)?
    private let config: Configuration

    public init(scorer: (any SequenceLogProbScorer)? = nil, config: Configuration = Configuration()) {
        self.scorer = scorer
        self.config = config
    }

    /// Verifies and gently fixes clear homophone, capitalization, or personal
    /// vocabulary casing mismatches without ever rewriting the sentence.
    public func verify(_ text: String, vocabulary: PersonalVocabulary = PersonalVocabulary(terms: [])) -> String {
        guard !text.isEmpty else { return text }
        var segments = tokenizePreservingSpans(text)
        let wordIndices = segments.indices.filter { segments[$0].isWord }
        guard !wordIndices.isEmpty else { return text }

        // Pass 1a: exact personal vocabulary casing alignment (zero LM calls needed).
        if !vocabulary.isEmpty {
            for segIdx in wordIndices {
                let word = segments[segIdx].text
                if let canonical = vocabulary.canonicalForm(for: word), canonical != word {
                    segments[segIdx].text = canonical
                }
            }
        }

        // Pass 1b: unambiguous strict German nouns written lowercase by ASR (e.g. "18 Uhr abfahrt?").
        for (pos, segIdx) in wordIndices.enumerated() {
            let word = segments[segIdx].text
            if vocabulary.contains(word) || word.first?.isLowercase != true { continue }
            let lower = word.lowercased()
            if Self.strictGermanNouns.contains(lower) {
                if lower == "abfahrt"
                    && hasSubordinateConjunctionWithIhr(before: pos, wordIndices: wordIndices, segments: segments)
                {
                    continue
                }
                segments[segIdx].text = capitalizedFirst(word)
            }
        }

        // Fast exit if no scorer is loaded.
        guard let scorer else {
            return segments.map(\.text).joined()
        }

        // Pass 2: left-to-right conservative LM verification on candidate tokens only.
        for (pos, segIdx) in wordIndices.enumerated() {
            let word = segments[segIdx].text
            if vocabulary.contains(word) { continue }
            // Never alter ALL-CAPS acronyms (e.g. "IM", "IN", "MAN").
            if word.count >= 2 && word == word.uppercased() && word != word.lowercased() {
                continue
            }

            let atSentenceStart = isSentenceStart(wordPosition: pos, wordIndices: wordIndices, segments: segments)
            let prevLower = (!atSentenceStart && pos > 0) ? segments[wordIndices[pos - 1]].text.lowercased() : nil
            let candidates = candidateAlternatives(
                for: word,
                atSentenceStart: atSentenceStart,
                previousLower: prevLower
            )
            guard !candidates.isEmpty else { continue }

            let leftText = buildLeftContext(beforeWordPosition: pos, wordIndices: wordIndices, segments: segments)
            let rightText = buildRightContext(afterWordPosition: pos, wordIndices: wordIndices, segments: segments)

            let origTokens = buildWindowTokens(
                left: leftText, candidate: word, right: rightText, scorer: scorer)
            guard origTokens.count >= 2, let origScore = scorer.score(tokens: origTokens) else { continue }

            var bestReplacement: String?
            var bestSurplus = 0.0
            for candidate in candidates {
                let altTokens = buildWindowTokens(
                    left: leftText, candidate: candidate.replacement, right: rightText, scorer: scorer)
                guard altTokens.count >= 2, let altScore = scorer.score(tokens: altTokens) else { continue }
                let gain = altScore - origScore
                if gain >= candidate.requiredMargin && (gain - candidate.requiredMargin) >= bestSurplus {
                    bestSurplus = gain - candidate.requiredMargin
                    bestReplacement = candidate.replacement
                }
            }

            if let bestReplacement {
                segments[segIdx].text = bestReplacement
            }
        }

        return segments.map(\.text).joined()
    }

    private struct Candidate {
        let replacement: String
        let requiredMargin: Double
    }

    private func hasSubordinateConjunctionWithIhr(
        before targetPos: Int,
        wordIndices: [Int],
        segments: [Segment]
    ) -> Bool {
        let start = max(0, targetPos - 8)
        var sawSubordinator = false
        var sawIhr = false
        for pos in start..<targetPos {
            if pos > start {
                let prevSeg = wordIndices[pos - 1]
                let curSeg = wordIndices[pos]
                if prevSeg + 1 < curSeg {
                    let between = segments[(prevSeg + 1)..<curSeg].map(\.text).joined()
                    if between.contains(where: { ".!?\n".contains($0) }) {
                        sawSubordinator = false
                        sawIhr = false
                    }
                }
            }
            let low = segments[wordIndices[pos]].text.lowercased()
            if Self.subordinatingConjunctions.contains(low) { sawSubordinator = true }
            if sawSubordinator && low == "ihr" { sawIhr = true }
        }
        return sawSubordinator && sawIhr
    }

    private func candidateAlternatives(
        for word: String,
        atSentenceStart: Bool,
        previousLower: String?
    ) -> [Candidate] {
        let lower = word.lowercased()
        var out: [Candidate] = []

        // 1. Homophone & spoken assimilation confusion groups.
        if let altRaws = Self.homophoneAlternates[lower] {
            for altRaw in altRaws {
                // Guard nominative 2nd-person plural ("Seid ihr...", "Habt ihr...", "Könnt ihr...").
                if lower == "ihr", altRaw == "dir",
                    let prev = previousLower, Self.secondPersonPluralVerbs.contains(prev)
                {
                    continue
                }
                let replacement: String
                if atSentenceStart {
                    replacement = capitalizedFirst(altRaw)
                } else {
                    replacement = altRaw
                }
                if replacement != word {
                    let extraMargin =
                        (Self.caseAssimilationPairs.contains(lower) || Self.caseAssimilationPairs.contains(altRaw))
                        ? 0.5 : 0.0
                    out.append(
                        Candidate(replacement: replacement, requiredMargin: config.homophoneMargin + extraMargin))
                }
            }
        }

        // 2. Sentence-internal German nominalization / capitalization pairs.
        if !atSentenceStart, Self.capitalizationStems.contains(lower) {
            let isTitle = word.first?.isUppercase == true
            let replacement = isTitle ? lower : capitalizedFirst(lower)
            if replacement != word {
                out.append(Candidate(replacement: replacement, requiredMargin: config.capitalizationMargin))
            }
        }

        return out
    }

    private struct Segment {
        var text: String
        let isWord: Bool
    }

    private func tokenizePreservingSpans(_ text: String) -> [Segment] {
        var result: [Segment] = []
        var current = ""
        var currentIsWord: Bool?

        for ch in text {
            let isLetter = ch.isLetter
            if let flag = currentIsWord, flag == isLetter {
                current.append(ch)
            } else {
                if let flag = currentIsWord, !current.isEmpty {
                    result.append(Segment(text: current, isWord: flag))
                }
                current = String(ch)
                currentIsWord = isLetter
            }
        }
        if let flag = currentIsWord, !current.isEmpty {
            result.append(Segment(text: current, isWord: flag))
        }
        return result
    }

    private func isSentenceStart(wordPosition: Int, wordIndices: [Int], segments: [Segment]) -> Bool {
        guard wordPosition > 0 else { return true }
        let prevSegIdx = wordIndices[wordPosition - 1]
        let currSegIdx = wordIndices[wordPosition]
        guard prevSegIdx + 1 < currSegIdx else { return false }
        let between = segments[(prevSegIdx + 1)..<currSegIdx].map(\.text).joined()
        return between.contains(where: { ".!?:\n".contains($0) })
    }

    private func buildLeftContext(beforeWordPosition pos: Int, wordIndices: [Int], segments: [Segment]) -> String {
        let startWord = max(0, pos - config.leftContextWords)
        let startSeg = wordIndices[startWord]
        let targetSeg = wordIndices[pos]
        guard startSeg < targetSeg else { return "" }
        return segments[startSeg..<targetSeg].map(\.text).joined()
    }

    private func buildRightContext(afterWordPosition pos: Int, wordIndices: [Int], segments: [Segment]) -> String {
        let targetSeg = wordIndices[pos]
        let endWord = min(wordIndices.count - 1, pos + config.rightContextWords)
        let endSeg = min(segments.count - 1, wordIndices[endWord] + 1)
        guard targetSeg + 1 <= endSeg else { return "" }
        return segments[(targetSeg + 1)...endSeg].map(\.text).joined()
    }

    /// Keeps the candidate word and its immediate right context inside the fixed
    /// context window even if long compound German words exceed 32 BPE tokens.
    private func buildWindowTokens(
        left: String,
        candidate: String,
        right: String,
        scorer: any SequenceLogProbScorer
    ) -> [Int32] {
        let full = scorer.encode(left + candidate + right)
        if full.count <= scorer.maxContextTokens { return full }
        let prefixWithCand = scorer.encode(left + candidate)
        let rightTokens = Array(full.dropFirst(prefixWithCand.count))
        let maxRight = min(rightTokens.count, max(0, scorer.maxContextTokens / 3))
        let keptRight = Array(rightTokens.prefix(maxRight))
        let leftBudget = max(0, scorer.maxContextTokens - keptRight.count)
        let keptLeftAndCand = Array(prefixWithCand.suffix(leftBudget))
        return keptLeftAndCand + keptRight
    }

    private func capitalizedFirst(_ text: String) -> String {
        guard let first = text.first else { return text }
        return String(first).uppercased() + text.dropFirst()
    }
}
