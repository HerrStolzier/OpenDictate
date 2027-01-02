import UIKit

// The keyboard's suggestions, German compound & noun intelligence, and sentence-level
// next-word predictions, German (DACH) first.
// Combines iOS's `UITextChecker` and `UILexicon` with OpenDictate's 210,000-word
// memory-mapped DACH lexicon (`dach-v3.oddict`), QWERTZ spatial key costs,
// 2-/3-stem compound validation, and pair-suppression from `LearnedCorrectionsStore`.

/// The part of `UITextChecker` the keyboard uses, so tests can pass their own.
@MainActor
protocol SpellChecking {
    func isWord(_ word: String, language: String) -> Bool
    func guesses(for word: String, language: String) -> [String]
    func completions(for prefix: String, language: String) -> [String]
}

@MainActor
struct SystemSpellChecker: SpellChecking {
    private let checker = UITextChecker()

    func isWord(_ word: String, language: String) -> Bool {
        let range = NSRange(word.startIndex..., in: word)
        return checker.rangeOfMisspelledWord(in: word, range: range, startingAt: 0, wrap: false, language: language)
            .location == NSNotFound
    }

    func guesses(for word: String, language: String) -> [String] {
        let range = NSRange(word.startIndex..., in: word)
        return checker.guesses(forWordRange: range, in: word, language: language) ?? []
    }

    func completions(for prefix: String, language: String) -> [String] {
        let range = NSRange(prefix.startIndex..., in: prefix)
        return checker.completions(forPartialWordRange: range, in: prefix, language: language) ?? []
    }
}

/// What the strip above the keys shows for the word being typed (or next-word predictions after Space).
struct Suggestions: Equatable {
    /// The word as typed (or top next-word prediction when `isNextWordPrediction == true`).
    var typed: String
    /// The middle slot; space puts it in when `replacesOnSpace`.
    var best: String?
    var second: String?
    var replacesOnSpace = false
    /// True when the current word is empty and `typed` / `best` / `second` are 1-tap next-word chips.
    var isNextWordPrediction = false
    /// Close runner-up candidates cached for `RetroactiveRepair` (`t-1` repair on the next word's Space).
    var candidatesForRetroactive: [String] = []

    static let none = Suggestions(typed: "")
}

@MainActor
struct Autocorrect {
    var checker: any SpellChecking = SystemSpellChecker()
    var language = "de_DE"
    /// Text replacements from iOS Settings › General › Keyboard and `Eigenes Vokabular` (`alt -> Neu`).
    var shortcuts: [String: String] = [:]
    /// Pairs `"typed_lower\treplacement_lower"` suppressed after the user undid an autocorrection.
    var suppressedPairs: Set<String> = []
    /// Contacts' names, personal vocabulary, and words the person kept: never corrected away.
    var ownWords: Set<String> = [] {
        didSet { ownIndex = OwnWordIndex() }
    }
    private var ownIndex = OwnWordIndex()
    /// How common words, bigrams, and trigrams are (`dach-v3.oddict` in production).
    var frequency = WordFrequency()

    static let backingPair = 1000

    /// Strong German articles & prepositions after which a capitalized-only word is a noun ("ne stunde").
    static let articles: Set<String> = [
        "ein", "eine", "einen", "einem", "einer", "eines", "ne", "nen", "nem", "ner", "kein", "keine",
        "keinen", "keinem", "keiner", "im", "am", "zum", "zur", "vom", "beim", "ins", "ans", "jede",
        "jeden", "jedem", "jeder"
    ]
    private static let subjectPronounsBeforeVerb: Set<String> = [
        "ich", "du", "er", "sie", "es", "wir", "ihr", "man", "wer", "was", "wie", "wann", "wo", "warum"
    ]
    private static let skippableMittelfeldParticles: Set<String> = [
        "auch", "mal", "heute", "morgen", "kurz", "noch", "schon", "jetzt", "gleich", "halt", "eben", "gerne", "bitte"
    ]
    private static let core3CharCompoundPrefixes: Set<String> = [
        "bau", "bio", "bus", "eis", "gas", "hof", "not", "ost", "rad", "roh", "see", "ski",
        "tee", "ton", "tor", "uhr", "uni", "vor", "weg", "zug"
    ]
    private static let shortVowelSsSuffixes = [
        "dass", "muss", "fluss", "schluss", "kuss", "nuss", "genuss", "schuss", "guss",
        "pass", "bass", "hass", "nass", "fass", "lass", "krass", "stress", "prozess",
        "kongress", "express", "business", "fitness", "wellness", "adresse", "interesse",
        "klasse", "masse", "tasse", "kasse", "gasse", "rasse", "terrasse", "wasser",
        "besser", "messer", "essen", "vergessen", "messen", "pressen", "wissen", "gewissen",
        "kissen", "bissen", "gerissen", "geschmissen", "müssen", "küssen", "flüsse", "schlüsse",
        "schlüssel", "schüssel", "rüssel", "brüssel", "lassen", "passen", "fassen", "hassen"
    ]
    static let backingNoun = 100

    /// Common German and Denglisch contractions & truncated shortcuts ("gehts" -> "geht's", "nich" -> "nicht").
    static let contractions: [String: String] = [
        "nich": "nicht", "is": "ist", "ma": "mal",
        "gehts": "geht's", "gibts": "gibt's", "habs": "hab's", "machs": "mach's", "kanns": "kann's",
        "wars": "war's", "wärs": "wär's", "wirds": "wird's", "wies": "wie's", "wasn": "was'n",
        "fürn": "für'n", "fürs": "für's", "aufm": "auf'm", "aufs": "auf's", "mitm": "mit'm",
        "ausm": "aus'm", "vorm": "vor'm", "nachm": "nach'm", "siehts": "sieht's", "läufts": "läuft's",
        "stimmts": "stimmt's", "klappts": "klappt's", "reichts": "reicht's", "passts": "passt's",
        "lohnts": "lohnt's", "hats": "hat's", "tuts": "tut's", "bleibts": "bleibt's", "kommts": "kommt's",
        "ichs": "ich's", "mirs": "mir's", "dirs": "dir's", "ihms": "ihm's", "sone": "so'ne",
        "sonem": "so'nem", "sonen": "so'nen", "soner": "so'ner", "halts": "halt's",
        "dont": "don't", "cant": "can't", "wont": "won't", "didnt": "didn't", "doesnt": "doesn't",
        "isnt": "isn't", "arent": "aren't", "wasnt": "wasn't", "werent": "weren't",
        "havent": "haven't", "hasnt": "hasn't", "hadnt": "hadn't", "wouldnt": "wouldn't",
        "couldnt": "couldn't", "shouldnt": "shouldn't", "thats": "that's", "whats": "what's",
        "whos": "who's", "theres": "there's", "heres": "here's", "youre": "you're",
        "theyre": "they're", "youve": "you've", "weve": "we've", "theyve": "they've",
        "youll": "you'll", "youd": "you'd", "yall": "y'all"
    ]

    private static func isWordCharacter(_ c: Character) -> Bool {
        c.isLetter || c == "-" || c == "'" || c == "’"
    }

    private static func trimLeadingApostrophes(_ s: String) -> String {
        String(s.drop { $0 == "'" || $0 == "’" })
    }

    /// The word being typed: the letters (and interior hyphens/apostrophes) right before the cursor.
    static func currentWord(before text: String?) -> String {
        trimLeadingApostrophes(String((text ?? "").reversed().prefix(while: isWordCharacter).reversed()))
    }

    /// The word before the one being typed, when only spaces lie between.
    static func previousWord(before text: String?) -> String? {
        var rest = Substring(text ?? "")
        rest = rest.dropLast(currentWord(before: text).count)
        guard rest.last == " " else { return nil }
        while rest.last == " " { rest = rest.dropLast() }
        let word = trimLeadingApostrophes(String(rest.reversed().prefix(while: isWordCharacter).reversed()))
        return word.isEmpty ? nil : word
    }

    /// Two words before the cursor/current word inside the same clause, when separated only by spaces.
    static func twoWordsBefore(before text: String?) -> String? {
        var rest = Substring(text ?? "")
        rest = rest.dropLast(currentWord(before: text).count)
        guard rest.last == " " else { return nil }
        while rest.last == " " { rest = rest.dropLast() }
        let prev1 = String(rest.reversed().prefix(while: isWordCharacter).reversed())
        guard !prev1.isEmpty else { return nil }
        rest = rest.dropLast(prev1.count)
        guard rest.last == " " else { return nil }
        while rest.last == " " { rest = rest.dropLast() }
        let prev2 = trimLeadingApostrophes(String(rest.reversed().prefix(while: isWordCharacter).reversed()))
        return prev2.isEmpty ? nil : prev2
    }

    private func isSuppressed(typed: String, replacement: String) -> Bool {
        guard !suppressedPairs.isEmpty else { return false }
        return suppressedPairs.contains("\(typed.lowercased())\t\(replacement.lowercased())")
    }

    /// Conversational next-word predictions when `currentWord` is empty (at sentence start or after Space).
    func nextWordSuggestions(before text: String?, maxResults: Int = 3) -> [String] {
        guard !frequency.isEmpty, maxResults > 0 else { return [] }
        guard Self.currentWord(before: text).isEmpty else { return [] }
        let raw = text ?? ""
        let trimmed = raw.trimmingCharacters(in: .whitespaces)
        if trimmed.isEmpty || trimmed.hasSuffix("\n") || trimmed.hasSuffix(".")
            || trimmed.hasSuffix("!") || trimmed.hasSuffix("?")
        {
            return frequency.sentenceStartWords(maxResults: maxResults)
        }
        guard raw.hasSuffix(" "), let prev = Self.previousWord(before: raw) else { return [] }
        let rawTwoBack = Self.twoWordsBefore(before: raw)
        let twoBack = rawTwoBack ?? (Self.isFirstWordOfClause(before: raw, firstWord: prev) ? "^bos" : nil)

        var pool: [String] = []
        var seen: Set<String> = [prev.lowercased()]
        func appendUnique(_ list: [String]) {
            for w in list where w != "^bos" && seen.insert(w.lowercased()).inserted {
                pool.append(w)
            }
        }

        appendUnique(frequency.nextWords(previousWord: prev, maxResults: 10, twoWordsBack: twoBack))

        // German Mittelfeld particle skipping ("ich nehme mir auch ___" -> "frei", "Zeit", "Urlaub").
        if let rawTwoBack, Self.skippableMittelfeldParticles.contains(prev.lowercased()) {
            appendUnique(Self.idiomaticDativeTargets(verbOrPrev: rawTwoBack, dative: prev))
            appendUnique(frequency.nextWords(previousWord: rawTwoBack, maxResults: 6, twoWordsBack: nil))
        } else if let rawTwoBack {
            appendUnique(Self.idiomaticDativeTargets(verbOrPrev: rawTwoBack, dative: prev))
        }
        guard !pool.isEmpty else { return [] }

        // Rank by combined 3-gram + 2-gram support.
        let scored = pool.enumerated().map { idx, cand -> (String, Double, Int) in
            let tri = twoBack.map { frequency.trigramCount(cand, twoWordsBack: $0, previousWord: prev) } ?? 0
            let bi = frequency.pairCount(cand, after: prev)
            let score = 1.85 * log10(1.0 + Double(tri)) + 0.55 * log10(1.0 + Double(bi))
            return (cand, score, idx)
        }
        return
            scored
            .sorted { $0.1 != $1.1 ? $0.1 > $1.1 : $0.2 < $1.2 }
            .prefix(maxResults)
            .map(\.0)
    }

    private static func isFirstWordOfClause(before text: String, firstWord: String) -> Bool {
        var rest = Substring(text)
        while rest.last == " " { rest = rest.dropLast() }
        guard rest.hasSuffix(firstWord) else { return false }
        rest = rest.dropLast(firstWord.count)
        let trimmed = rest.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty || trimmed.hasSuffix("\n") || trimmed.hasSuffix(".")
            || trimmed.hasSuffix("!") || trimmed.hasSuffix("?")
    }

    private static func idiomaticDativeTargets(verbOrPrev: String, dative: String) -> [String] {
        let v = verbOrPrev.lowercased()
        let d = dative.lowercased()
        if v.hasPrefix("nehm") || d == "mir" || d == "dir", ["mir", "dir", "uns", "auch", "mal"].contains(d) {
            if v.hasPrefix("nehm") || v == "mir" || v == "dir" {
                return ["frei", "Zeit", "Urlaub"]
            }
        }
        return []
    }

    /// `slips`: per typed letter, the keys its tap was near enough to have meant (Tippen lernen).
    /// `previous`: the word before, for bigrams; `twoWordsBack`: two words back, for trigrams.
    func suggestions(
        for word: String,
        slips: [Set<Character>] = [],
        previous: String? = nil,
        twoWordsBack: String? = nil
    ) -> Suggestions {
        guard word.count >= 1, word.contains(where: \.isLetter) else { return .none }
        if let expansion = shortcuts[word] ?? shortcuts[word.lowercased()] {
            let blocked = isSuppressed(typed: word, replacement: expansion)
            return Suggestions(
                typed: word, best: expansion, replacesOnSpace: !blocked,
                candidatesForRetroactive: [expansion, word])
        }
        let lowered = word.lowercased()
        let own = ownIndex.byLowercase(ownWords)[lowered]
        if own == nil, let contraction = frequency.shortcutTarget(word) ?? Self.contractions[lowered] {
            let cased = Self.matchingCase(contraction, typed: word)
            let blocked = isSuppressed(typed: word, replacement: cased)
            return Suggestions(
                typed: word, best: cased, replacesOnSpace: !blocked,
                candidatesForRetroactive: [cased, word])
        }

        let inOddict = frequency.isMemoryMappedOddict && frequency.isKnown(word) && !frequency.isRareNoiseToken(word)
        let known =
            own != nil || inOddict || frequency.isColloquial(word)
            || checker.isWord(word, language: language)
            || (word != lowered && checker.isWord(lowered, language: language))

        if known {
            // Upgrade rare ASCII umlaut/ß digraph spellings ("ueber" -> "über", "strasse" -> "Straße")
            // when the canonical umlaut/ß form is overwhelmingly more frequent in the 210k DACH lexicon.
            if own == nil, frequency.isMemoryMappedOddict, !frequency.isColloquial(word) {
                let typedCount = frequency.count(word)
                if typedCount < 1_500, let digraph = dominantDigraphUpgrade(for: word, typedCount: typedCount),
                    !isSuppressed(typed: word, replacement: digraph)
                {
                    let auto = typedCount < 150 || frequency.count(digraph) >= max(220, typedCount * 6)
                    return Suggestions(
                        typed: word, best: digraph, replacesOnSpace: auto,
                        candidatesForRetroactive: [digraph, word])
                }
            }

            if own == nil, !frequency.isEmpty, word.count <= 5,
                frequency.count(word) == 0 || frequency.isRareNoiseToken(word)
            {
                var near = ranked(word, slips: slips, previous: previous, twoWordsBack: twoWordsBack)
                if let best = near.best {
                    let backed = previous.map { frequency.count(best, after: $0) >= Self.backingPair } ?? false
                    let slip = word.count <= 3 && Self.cost(from: word, to: best, slips: slips) <= 0.5
                    near.replacesOnSpace =
                        near.replacesOnSpace && backed && slip && !isSuppressed(typed: word, replacement: best)
                    return near
                }
            }

            let shortest = { (list: [String]) in
                let fitting = list.filter {
                    $0.count > word.count && $0.count <= word.count + 5 && !$0.contains("'") && !$0.contains("’")
                }
                return fitting.indices.sorted { (fitting[$0].count, $0) < (fitting[$1].count, $1) }.map { fitting[$0] }
            }
            let freqCompletions =
                frequency.isMemoryMappedOddict
                ? frequency.completions(prefix: lowered, maxResults: 6).filter {
                    $0.count > word.count && $0.count <= word.count + 6 && !$0.contains("'") && !$0.contains("’")
                }
                : []
            let found =
                freqCompletions
                + shortest(checker.completions(for: lowered, language: language))
                + shortest(checker.completions(for: word, language: language))
            let distinct = Self.oneCase(
                Self.unshouted(found, typed: word).map { Self.matchingCase($0, typed: word) }, typed: word)
            let completions =
                frequency.isEmpty
                ? distinct
                : distinct.indices.sorted {
                    (-frequency.count(distinct[$0]), $0) < (-frequency.count(distinct[$1]), $1)
                }.map { distinct[$0] }

            if own == nil, let noun = frequency.capitalised(word), !isSuppressed(typed: word, replacement: noun) {
                let prevLower = previous?.lowercased()
                let afterSubject = prevLower.map { Self.subjectPronounsBeforeVerb.contains($0) } ?? false
                let strictAuto = frequency.isMemoryMappedOddict && !afterSubject && frequency.isStrictCapitalNoun(word)
                let afterArticle =
                    strictAuto
                    || (previous.map {
                        Self.articles.contains($0.lowercased())
                            || frequency.count(noun, after: $0) >= Self.backingNoun
                    } ?? false)
                let retro = Self.buildRetroPool(primary: afterArticle ? noun : word, extra: [noun, word])
                return Suggestions(
                    typed: word, best: noun, second: completions.first, replacesOnSpace: afterArticle,
                    candidatesForRetroactive: retro)
            }
            let retro =
                !frequency.isEmpty && word.count <= 6
                ? Self.buildRetroPool(
                    primary: word,
                    extra: frequency.nearby(word, maxResults: 12).filter {
                        Self.cost(from: word, to: $0) <= 0.75
                    })
                : []
            return Suggestions(
                typed: word, best: completions.first, second: completions.dropFirst().first,
                candidatesForRetroactive: retro)
        }

        // Check tight 1-slip / umlaut digraph fixes first, then productive 2-/3-stem German compounds
        // ("Feierabendbier", "Parkplatzproblem", "Wochenendplanung") so valid compounds are never mangled!
        let candidateRanking = ranked(word, slips: slips, previous: previous, twoWordsBack: twoWordsBack)
        if frequency.isMemoryMappedOddict, word.count >= 8 {
            if let best = candidateRanking.best, candidateRanking.replacesOnSpace {
                let tightCost = Self.cost(from: word, to: best, slips: slips)
                let isDigraph = Self.germanDigraphRewrites(lowered).contains(best.lowercased())
                if isDigraph || (tightCost <= 0.55 && frequency.count(best) >= 120) {
                    return candidateRanking
                }
            }
            if let compound = recognizeGermanCompound(word) {
                let shouldOfferCap = compound != word && !isSuppressed(typed: word, replacement: compound)
                let prevLower = previous?.lowercased()
                let autoCap =
                    shouldOfferCap
                    && (prevLower == nil || Self.articles.contains(prevLower!) || compound.first?.isUppercase == true)
                return Suggestions(
                    typed: word,
                    best: shouldOfferCap ? compound : nil,
                    replacesOnSpace: autoCap,
                    candidatesForRetroactive: [compound, word])
            }
        }
        return candidateRanking
    }

    private static func buildRetroPool(primary: String, extra: [String]) -> [String] {
        var out: [String] = []
        var seen: Set<String> = [primary]
        for item in extra where !item.isEmpty && seen.insert(item).inserted {
            out.append(item)
            if out.count >= 6 { break }
        }
        return out
    }

    // MARK: German Digraph & Compound Intelligence

    private func dominantDigraphUpgrade(for word: String, typedCount: Int) -> String? {
        let lower = word.lowercased()
        var best: String?
        var bestFreq = 0
        for candLower in Self.germanDigraphRewrites(lower) where frequency.isKnown(candLower) {
            let f = frequency.count(candLower)
            if f > bestFreq && f >= max(180, typedCount * 5) {
                bestFreq = f
                best = Self.matchingCase(frequency.preferredCase(candLower), typed: word)
            }
        }
        return best
    }

    static func germanDigraphRewrites(_ lower: String) -> [String] {
        var out: [String] = []
        let skipSz = shortVowelSsSuffixes.contains(where: { lower.hasSuffix($0) }) || lower.hasPrefix("miss")
        let pairs: [(String, String)] = [("ae", "ä"), ("oe", "ö"), ("ue", "ü"), ("ss", "ß")]
        for (src, dst) in pairs {
            if src == "ss" && skipSz { continue }
            var searchStart = lower.startIndex
            while let range = lower.range(of: src, range: searchStart..<lower.endIndex) {
                var replaced = lower
                replaced.replaceSubrange(range, with: dst)
                if !out.contains(replaced) { out.append(replaced) }
                searchStart = range.upperBound
            }
        }
        if out.count >= 2 {
            var combined = lower
            for (src, dst) in pairs where src != "ss" {
                combined = combined.replacingOccurrences(of: src, with: dst)
            }
            if combined != lower, !out.contains(combined) { out.append(combined) }
            if !skipSz {
                let withSz = combined.replacingOccurrences(of: "ss", with: "ß")
                if withSz != combined, !out.contains(withSz) { out.append(withSz) }
            }
        }
        return out
    }

    private func isValidLeftCompoundStem(_ stem: String) -> Bool {
        if stem.count == 3 { return Self.core3CharCompoundPrefixes.contains(stem) }
        guard stem.count >= 4 else { return false }
        if frequency.isCompoundStem(stem) { return true }
        let withE = stem + "e"
        return frequency.isCompoundStem(withE) && frequency.capitalised(withE) != nil
    }

    /// Strict 2- or 3-stem German compound recognizer (`Feierabendbier`, `Parkplatzproblem`,
    /// `Wochenendplanung`, `Projektleiterin`) using verified `FLAG_COMPOUND_STEM` entries.
    func recognizeGermanCompound(_ word: String, depth: Int = 0) -> String? {
        guard word.count >= 8, !frequency.isEmpty, word.allSatisfy(\.isLetter) else { return nil }
        let chars = Array(word.lowercased())
        for k in 0..<(chars.count - 1) {
            if k + 2 < chars.count, chars[k] == chars[k + 1], chars[k] == chars[k + 2] { return nil }
            if chars[k] == chars[k + 1], "wkvjqyhßäöü".contains(chars[k]) { return nil }
        }
        let fugen: [[Character]] = [[], ["s"], ["n"], ["e", "n"], ["e", "s"], ["e"], ["e", "r"]]
        let minLeft = 3
        for splitAt in minLeft...(chars.count - 4) {
            let left = String(chars[..<splitAt])
            guard isValidLeftCompoundStem(left) else { continue }
            for f in fugen {
                let rightStart = splitAt + f.count
                guard chars.count - rightStart >= 4 else { continue }
                if !f.isEmpty && Array(chars[splitAt..<rightStart]) != f { continue }
                let right = String(chars[rightStart...])
                let nested = (depth == 0 && right.count >= 8) ? recognizeGermanCompound(right, depth: 1) : nil
                guard frequency.isCompoundStem(right) || nested != nil else { continue }
                let isNoun =
                    frequency.capitalised(right) != nil || word.first?.isUppercase == true
                    || nested?.first?.isUppercase == true
                if isNoun, let head = word.first {
                    return head.uppercased() + word.dropFirst()
                }
                return word
            }
        }
        if depth == 0 {
            let lower = String(chars)
            if lower.hasSuffix("in"), word.count >= 10 {
                let mascBase = String(word.dropLast(2))
                if frequency.capitalised(mascBase.lowercased()) != nil
                    || recognizeGermanCompound(mascBase, depth: 1) != nil,
                    let head = word.first
                {
                    return head.uppercased() + word.dropFirst()
                }
            } else if lower.hasSuffix("innen"), word.count >= 13 {
                let mascBase = String(word.dropLast(5))
                if frequency.capitalised(mascBase.lowercased()) != nil
                    || recognizeGermanCompound(mascBase, depth: 1) != nil,
                    let head = word.first
                {
                    return head.uppercased() + word.dropFirst()
                }
            }
        }
        return nil
    }

    // MARK: Typo Candidate Ranking

    private func ranked(
        _ word: String,
        slips: [Set<Character>],
        previous: String?,
        twoWordsBack: String?
    ) -> Suggestions {
        let lowered = word.lowercased()
        let initial = lowered.first ?? " "
        let initials = [initial] + Self.neighbours(of: initial) + (slips.first.map(Array.init) ?? [])
        let byInitial = ownIndex.byInitial(ownWords)
        let nearOwn = Set(initials.flatMap { byInitial[Self.base($0)] ?? [] }).filter {
            abs($0.count - word.count) <= 1 && Self.cost(from: word, to: $0, slips: slips) <= 1
        }
        .sorted()

        let digraphGuesses =
            frequency.isMemoryMappedOddict
            ? Self.germanDigraphRewrites(lowered).filter { frequency.isKnown($0) }.map { frequency.preferredCase($0) }
            : []

        let found =
            nearOwn + digraphGuesses
            + Self.unshouted(checker.guesses(for: word, language: language), typed: word)
            + frequency.nearby(word)
        let guessed = Self.oneCase(
            found.map { Self.matchingCase($0, typed: word) }, typed: word, keeping: Set(nearOwn)
        )
        .filter { $0 != word }

        let farthest = max(1.5, Double(word.count) / 3)
        var candidates = guessed.filter { Self.cost(from: word, to: $0, slips: slips) <= farthest }
        var costs: [Double] = candidates.map { Self.cost(from: word, to: $0, slips: slips) }
        if let spaced = spaced(word) {
            let index = candidates.firstIndex { $0.lowercased() == spaced.text.lowercased() }
            if let index {
                candidates.remove(at: index)
                costs.remove(at: index)
            }
            candidates.append(spaced.text)
            let short = word.count <= 9 && spaced.shortest >= 3
            costs.append(word.first?.isLowercase == true && short ? 0.5 : 1.25)
        }
        let own = Set(nearOwn)
        let scores = candidates.indices.map {
            score(candidates[$0], cost: costs[$0], own: own, previous: previous, twoWordsBack: twoWordsBack)
        }
        let order: [Int] = candidates.indices.sorted { scores[$0] != scores[$1] ? scores[$0] < scores[$1] : $0 < $1 }
        guard let top = order.first else { return Suggestions(typed: word) }
        let runnerUp = order.count > 1 ? order[1] : nil
        let topWord = candidates[top]
        let clearlyBest = runnerUp.map { scores[$0] - scores[top] >= 0.25 } ?? true
        let confident =
            word.count >= 3 && costs[top] <= 1.0 && (clearlyBest || costs[top] <= 0.5)
            && !isSuppressed(typed: word, replacement: topWord)
        let retroPool = order.prefix(5).map { candidates[$0] } + [word]
        return Suggestions(
            typed: word,
            best: topWord,
            second: runnerUp.map { candidates[$0] },
            replacesOnSpace: confident,
            candidatesForRetroactive: Self.buildRetroPool(primary: confident ? topWord : word, extra: retroPool))
    }

    private func score(
        _ candidate: String,
        cost: Double,
        own: Set<String>,
        previous: String?,
        twoWordsBack: String?
    ) -> Double {
        guard !frequency.isEmpty, !own.contains(where: { $0.lowercased() == candidate.lowercased() }) else {
            return cost
        }
        let parts = candidate.split(separator: " ").map(String.init)
        if parts.count == 2 {
            let pair = frequency.count(parts[1], after: parts[0])
            guard pair > 0 else { return cost }
            let rarer = min(frequency.count(parts[0]), frequency.count(parts[1]))
            return cost - 0.25 * log10(1 + Double(rarer)) - 0.25 * log10(1 + Double(pair))
        }
        let count = frequency.count(candidate)
        let colloquialPenalty = (frequency.isMemoryMappedOddict && frequency.isColloquial(candidate)) ? 0.38 : 0.0
        var score = cost + colloquialPenalty - 0.25 * log10(1 + Double(count)) + (count == 0 ? 1 : 0)
        if let previous {
            score -= 0.25 * log10(1 + Double(frequency.count(candidate, after: previous)))
            if let twoWordsBack {
                let tri = frequency.trigramCount(candidate, twoWordsBack: twoWordsBack, previousWord: previous)
                if tri > 0 { score -= 0.28 * log10(1 + Double(tri)) }
            }
        }
        return score
    }

    private func spaced(_ word: String) -> (text: String, shortest: Int)? {
        guard word.count >= 4, !word.contains("-"), !word.contains("'"), !word.contains("’") else { return nil }
        let letters = Array(word)
        let own = ownIndex.byLowercase(ownWords)
        let known = { (part: String) in
            let lowered = part.lowercased()
            let inLex =
                frequency.isMemoryMappedOddict
                && !frequency.isColloquial(part)
                && frequency.count(part) >= (part.count == 2 ? 3_500 : 200)
            return own[lowered] != nil || inLex || frequency.isColloquial(part)
                || checker.isWord(part, language: language)
                || (part != lowered && checker.isWord(lowered, language: language))
        }
        let cuts = (2...(letters.count - 2)).sorted { abs(2 * $0 - letters.count) < abs(2 * $1 - letters.count) }
        for cut in cuts {
            let left = String(letters[..<cut])
            let right = String(letters[cut...])
            if known(left), known(right) { return (left + " " + right, min(left.count, right.count)) }
        }
        return nil
    }

    static func oneCase(_ words: [String], typed: String, keeping: Set<String> = []) -> [String] {
        let typedLower = typed.first?.isLowercase == true
        var chosen: [String: String] = [:]
        var order: [String] = []
        for word in words {
            let key = word.lowercased()
            guard let current = chosen[key] else {
                chosen[key] = word
                order.append(key)
                continue
            }
            if !keeping.contains(current), current.first?.isLowercase != typedLower,
                word.first?.isLowercase == typedLower
            {
                chosen[key] = word
            }
        }
        return order.compactMap { chosen[$0] }
    }

    static func unshouted(_ words: [String], typed: String) -> [String] {
        WordFrequency.isShouted(typed) ? words : words.filter { !WordFrequency.isShouted($0) }
    }

    static func matchingCase(_ candidate: String, typed: String) -> String {
        guard let first = typed.first, first.isUppercase, let head = candidate.first, head.isLowercase else {
            return candidate
        }
        return head.uppercased() + candidate.dropFirst()
    }

    // MARK: Distance & QWERTZ Grid Geometry

    static func cost(from typed: String, to candidate: String, slips: [Set<Character>] = []) -> Double {
        let a = Array(typed.lowercased())
        let b = Array(candidate.lowercased())
        if a.isEmpty || b.isEmpty { return Double(max(a.count, b.count)) }
        var d = Array(repeating: Array(repeating: 0.0, count: b.count + 1), count: a.count + 1)
        for i in 0...a.count { d[i][0] = Double(i) }
        for j in 0...b.count { d[0][j] = Double(j) }
        for i in 1...a.count {
            for j in 1...b.count {
                let slip = i - 1 < slips.count && slips[i - 1].contains(b[j - 1])
                let plain = substitutionCost(a[i - 1], b[j - 1])
                let substitution = d[i - 1][j - 1] + (slip ? min(0.3, plain) : plain)
                var best = min(d[i - 1][j] + 1, d[i][j - 1] + 1, substitution)
                if i > 1, j > 1, a[i - 1] == b[j - 2], a[i - 2] == b[j - 1] {
                    best = min(best, d[i - 2][j - 2] + 0.75)
                }
                d[i][j] = best
            }
        }
        return d[a.count][b.count]
    }

    nonisolated static func substitutionCost(_ x: Character, _ y: Character) -> Double {
        if x == y { return 0 }
        if foldBase(x) == foldBase(y) { return 0.25 }
        return areNeighbours(x, y) ? 0.5 : 1
    }

    nonisolated static func foldBase(_ c: Character) -> Character {
        let low = Character(c.lowercased())
        return switch low {
        case "ä": "a"
        case "ö": "o"
        case "ü": "u"
        case "ß": "s"
        default: low
        }
    }

    fileprivate static func base(_ c: Character) -> Character { foldBase(c) }

    private nonisolated static let rows: [[Character]] = [
        Array("qwertzuiopü"), Array("asdfghjklöä"), Array("yxcvbnmß")
    ]

    private nonisolated static let rowStart: [Double] = [0, 0, 1.5]

    nonisolated static func areNeighbours(_ x: Character, _ y: Character) -> Bool {
        guard let (rx, cx) = position(x), let (ry, cy) = position(y) else { return false }
        let column = { (row: Int, index: Int) in Double(index) + rowStart[row] }
        return abs(rx - ry) <= 1 && abs(column(rx, cx) - column(ry, cy)) <= 1.0
    }

    nonisolated static func keyOffset(from key: Character, to other: Character) -> (x: Double, y: Double)? {
        guard let (r1, c1) = position(key), let (r2, c2) = position(other) else { return nil }
        return (Double(c2) + rowStart[r2] - Double(c1) - rowStart[r1], Double(r2 - r1))
    }

    /// Key centre coordinates in the 11-column QWERTZ grid (`col in 0..10`, `row in 0..2`), used by `SwipeDecoder`.
    nonisolated static func keyPosition(_ c: Character) -> (col: Double, row: Double)? {
        let low = Character(c.lowercased())
        guard let (r, idx) = position(low) else { return nil }
        return (Double(idx) + rowStart[r], Double(r))
    }

    nonisolated static func neighbours(of key: Character) -> [Character] {
        rows.flatMap { $0 }.filter { $0 != key && areNeighbours(key, $0) }
    }

    private nonisolated static func position(_ c: Character) -> (Int, Int)? {
        for (row, keys) in rows.enumerated() {
            if let index = keys.firstIndex(of: c) { return (row, index) }
        }
        return nil
    }
}

@MainActor
private final class OwnWordIndex {
    private var lowercase: [String: String]?
    private var initial: [Character: [String]]?

    func byLowercase(_ words: Set<String>) -> [String: String] {
        if let lowercase { return lowercase }
        let built = Dictionary(words.map { ($0.lowercased(), $0) }, uniquingKeysWith: { first, _ in first })
        lowercase = built
        return built
    }

    func byInitial(_ words: Set<String>) -> [Character: [String]] {
        if let initial { return initial }
        var built: [Character: [String]] = [:]
        for word in words {
            let letters = Array(word.lowercased().prefix(2))
            for letter in Set(letters.map(Autocorrect.base)) { built[letter, default: []].append(word) }
        }
        initial = built
        return built
    }
}
