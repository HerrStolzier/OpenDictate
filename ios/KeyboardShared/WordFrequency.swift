import Foundation

/// High-coverage German word, bigram, and conversational trigram store.
///
/// Supports two backends behind one unified `Sendable` API:
/// 1. **Production `ODDC` v1 memory-mapped binary (`dach-v3.oddict`)**: 210,000 chat-calibrated
///    DACH words, balanced bigrams, conversational trigrams (including `^bos` sentence starters),
///    and role flags (`COLLOQUIAL_ACCEPT`, `TYPO_SHORTCUT`, `CAPITAL_NOUN`, `STRICT_NOUN`,
///    `COMPOUND_STEM`, `RARE_NOISE`) mapped read-only via `mmap` with `< 300 KB` dirty heap RAM
///    so the iOS Keyboard Extension stays well below Apple's 76 MB Jetsam ceiling.
/// 2. **In-memory TSV loader (`init(words:pairs:extraWords:)`)**: Kept 100% compatible with
///    existing unit tests and text-resource fallback (`wortschatz-de.txt`, `dach-alltag.txt`).
struct WordFrequency: Sendable {
    static let flagColloquialAccept: UInt8 = 0x01
    static let flagTypoShortcut: UInt8 = 0x02
    static let flagCapitalNoun: UInt8 = 0x04
    static let flagStrictNoun: UInt8 = 0x08
    static let flagCompoundStem: UInt8 = 0x10
    static let flagRareNoise: UInt8 = 0x20
    fileprivate static let badSuggestionFlags: UInt8 =
        flagColloquialAccept | flagTypoShortcut | flagRareNoise

    /// Words below this count are not offered as near words in the text-backed store.
    static let nearbyMinimum = 20
    /// From this count a word the text list writes only with a capital is a noun ("stunde" -> "Stunde").
    static let nounMinimum = 45

    private static let strictNounSuffixes = [
        "ung", "ungen", "heit", "heiten", "keit", "keiten", "schaft", "schaften",
        "tion", "tionen", "tät", "täten", "fahrt", "kunft", "abend", "urlaub",
        "termin", "termine", "nachricht", "nachrichten", "tastatur", "wochenende",
        "bahnhof", "flughafen", "geburtstag", "frühstück"
    ]
    private static let typoShortcuts: Set<String> = ["nich", "is", "ma"]
    private static let clippedApocopes: Set<String> = [
        "nehm", "hab", "mach", "geh", "komm", "glaub", "denk", "brauch", "schreib",
        "schlaf", "fahr", "bleib", "geb", "ess", "les", "hol", "frag", "find", "sag",
        "kuck", "kucken", "hätt", "würd", "wär",
        "ne", "nen", "nem", "ner", "nix", "vllt", "bissl", "wat", "dat", "ick", "jut", "net", "ned"
    ]
    private static let englishProseFilter: Set<String> = [
        "the", "of", "and", "to", "for", "with", "from", "have", "has", "had", "are", "were",
        "been", "be", "by", "or", "as", "at", "on", "it", "we", "you", "they", "their", "this",
        "that", "which", "more", "most", "some", "many", "much", "other", "than", "then",
        "into", "about", "after", "before", "between", "through", "during", "without",
        "new", "free", "past", "school", "morning", "because", "would", "could", "should", "diga"
    ]
    private static let letters = Array("abcdefghijklmnopqrstuvwxyzäöüß")

    private var oddict: OddictBackingStore?

    // Text-backed fallback fields (empty when `oddict != nil`).
    private var words: [String: Int] = [:]
    private var spellings: [String: String] = [:]
    private var lowerSpellings: [String: String] = [:]
    private var lowerCounts: [String: Int] = [:]
    private var upperCounts: [String: Int] = [:]
    private var pairs: [String: Int] = [:]
    private var capitalOnly: Set<String> = []
    private var colloquial: Set<String> = []

    init() {}

    private init(oddict: OddictBackingStore) {
        self.oddict = oddict
    }

    /// Loads a compiled `ODDC` v1 binary (`dach-v3.oddict`) via read-only `mmap`.
    static func loadOddict(at url: URL) -> WordFrequency? {
        guard let store = OddictBackingStore(url: url) else { return nil }
        return WordFrequency(oddict: store)
    }

    /// `words`: one "word<TAB>count" per line; `pairs`: "first second<TAB>count";
    /// `extraWords`: optional supplementary everyday DACH list (`dach-alltag.txt`).
    init(words: String, pairs: String, extraWords: String = "") {
        var best: [String: Int] = [:]
        var writtenLower: Set<String> = []

        func ingest(_ text: String, count: Int, isExtra: Bool) {
            let key = Self.normalizedKey(text)
            guard key.count >= 2 else { return }
            if !isExtra && Self.englishProseFilter.contains(key) {
                return
            }
            if isExtra && Self.typoShortcuts.contains(key) {
                return
            }
            let effectiveCount: Int
            if isExtra {
                let isClipped = Self.clippedApocopes.contains(key)
                if isClipped {
                    effectiveCount = min(max(count / 12, 400), 1800)
                    self.words[key] = max(self.words[key, default: 0], effectiveCount)
                } else {
                    effectiveCount = min(max(count / 4, 800), 18000)
                    self.words[key, default: 0] += effectiveCount
                }
                self.colloquial.insert(key)
            } else {
                effectiveCount = count
                self.words[key, default: 0] += effectiveCount
            }
            if text.first?.isLowercase == true {
                writtenLower.insert(key)
                lowerCounts[key, default: 0] += effectiveCount
                if lowerSpellings[key] == nil {
                    lowerSpellings[key] = text
                }
            } else if !Self.isShouted(text) {
                upperCounts[key, default: 0] += effectiveCount
            }
            let replaces: Bool
            if let current = spellings[key], Self.isShouted(current) == Self.isShouted(text) {
                replaces = effectiveCount > best[key, default: 0]
            } else {
                replaces = spellings[key].map(Self.isShouted) ?? true
            }
            if replaces {
                best[key] = effectiveCount
                spellings[key] = text
            }
        }

        for (text, count) in Self.lines(words) { ingest(text, count: count, isExtra: false) }
        for (text, count) in Self.lines(extraWords) { ingest(text, count: count, isExtra: true) }
        for (text, count) in Self.lines(pairs) {
            let normPair = Self.normalizedKey(text)
            let parts = normPair.split(separator: " ", maxSplits: 1)
            if parts.count == 2 && parts[0] != parts[1] {
                self.pairs[normPair, default: 0] += count
            }
        }
        capitalOnly = Set(
            spellings.filter { key, spelling in
                spelling.first?.isUppercase == true && !Self.isShouted(spelling) && !writtenLower.contains(key)
            }.keys)
    }

    /// Bundled lexicon loaded once per process (`dach-v3.oddict` via `mmap`, falling back to text lists).
    static let shared = bundled()

    private final class BundleProbe {}

    static func bundled() -> WordFrequency {
        let bundles = [Bundle.main, Bundle(for: BundleProbe.self)]
        for bundle in bundles {
            if let url = bundle.url(forResource: "dach-v3", withExtension: "oddict"),
                let mapped = loadOddict(at: url)
            {
                return mapped
            }
        }
        func read(_ name: String) -> String {
            for bundle in bundles {
                if let url = bundle.url(forResource: name, withExtension: "txt"),
                    let text = try? String(contentsOf: url, encoding: .utf8)
                {
                    return text
                }
            }
            return ""
        }
        return WordFrequency(
            words: read("wortschatz-de"),
            pairs: read("wortschatz-de-pairs"),
            extraWords: read("dach-alltag"))
    }

    var isEmpty: Bool {
        if let oddict { return oddict.wordCount == 0 }
        return words.isEmpty
    }

    var size: Int {
        if let oddict { return oddict.wordCount }
        return words.count
    }

    var isMemoryMappedOddict: Bool { oddict != nil }

    func isKnown(_ word: String) -> Bool {
        guard !word.isEmpty, !isEmpty else { return false }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            guard id >= 0 else { return false }
            return (oddict.flagsAt(id) & Self.flagTypoShortcut) == 0
        }
        return (words[key] ?? 0) > 0 && !Self.typoShortcuts.contains(key)
    }

    func shortcutTarget(_ word: String) -> String? {
        guard !word.isEmpty, !isEmpty else { return nil }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            if id >= 0, (oddict.flagsAt(id) & Self.flagTypoShortcut) != 0 {
                let targetId = oddict.shortcutTargetId(id)
                if targetId >= 0 { return oddict.displayAt(targetId) }
            }
        }
        return nil
    }

    /// True when `word` is colloquial/slang/apocope (`nehm`, `hab`, `digga`, `oida`).
    func isColloquial(_ word: String) -> Bool {
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            return id >= 0 && (oddict.flagsAt(id) & Self.flagColloquialAccept) != 0
        }
        return colloquial.contains(key)
    }

    func isRareNoiseToken(_ word: String) -> Bool {
        guard !word.isEmpty, !isEmpty else { return false }
        let norm = word.replacingOccurrences(of: "’", with: "'")
        let key = norm.lowercased()
        if let oddict {
            let id = oddict.findId(key)
            guard id >= 0 else { return false }
            let fl = oddict.flagsAt(id)
            if (fl & Self.flagColloquialAccept) != 0 { return false }
            if (fl & Self.flagRareNoise) != 0 { return true }
            let disp = oddict.displayAt(id)
            return Self.isShouted(disp) && !Self.isShouted(norm)
        }
        return false
    }

    /// True when `word` is a verified >= 4-char content stem safe for German compound splitting.
    func isCompoundStem(_ word: String) -> Bool {
        guard word.count >= 4, !isEmpty else { return false }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            return id >= 0 && (oddict.flagsAt(id) & Self.flagCompoundStem) != 0
        }
        return (words[key] ?? 0) >= 60 && !colloquial.contains(key)
    }

    /// A word typed in lower case that the lexicon writes with a capital ("stunde" -> "Stunde").
    func capitalised(_ word: String) -> String? {
        guard !word.isEmpty, word.first?.isUppercase != true, !isEmpty else { return nil }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            guard id >= 0 else { return nil }
            let fl = oddict.flagsAt(id)
            guard (fl & Self.flagCapitalNoun) != 0, oddict.freqAt(id) >= Self.nounMinimum else {
                return nil
            }
            return oddict.displayAt(id)
        }
        guard word == key, capitalOnly.contains(key), count(word) >= Self.nounMinimum else { return nil }
        return spellings[key]
    }

    func isStrictCapitalNoun(_ word: String) -> Bool {
        guard !word.isEmpty, word.first?.isUppercase != true, !isEmpty else { return false }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            return id >= 0 && (oddict.flagsAt(id) & Self.flagStrictNoun) != 0
        }
        guard capitalOnly.contains(key), count(word) >= Self.nounMinimum else { return false }
        return Self.strictNounSuffixes.contains { key.hasSuffix($0) }
    }

    func preferredCase(_ word: String) -> String {
        guard !word.isEmpty, !isEmpty else { return word }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            return id >= 0 ? oddict.displayAt(id) : word
        }
        return spellings[key] ?? word
    }

    func count(_ word: String) -> Int {
        guard !word.isEmpty, !isEmpty else { return 0 }
        let key = Self.normalizedKey(word)
        if let oddict {
            let id = oddict.findId(key)
            return id >= 0 ? oddict.freqAt(id) : 0
        }
        return words[key] ?? 0
    }

    func count(_ word: String, after previous: String) -> Int {
        pairCount(word, after: previous)
    }

    func pairCount(_ candidate: String, after previous: String) -> Int {
        guard !isEmpty, !candidate.isEmpty, !previous.isEmpty else { return 0 }
        let prevKey = Self.normalizedKey(previous)
        let candKey = Self.normalizedKey(candidate)
        if let oddict {
            let prevId = oddict.findId(prevKey)
            guard prevId >= 0 else { return 0 }
            let candId = oddict.findId(candKey)
            guard candId >= 0 else { return 0 }
            return oddict.bigramCount(srcId: prevId, dstId: candId)
        }
        return pairs[prevKey + " " + candKey] ?? 0
    }

    func trigramCount(_ candidate: String, twoWordsBack: String, previousWord: String) -> Int {
        guard let oddict, !candidate.isEmpty, !twoWordsBack.isEmpty, !previousWord.isEmpty else { return 0 }
        let id1 = oddict.findId(Self.normalizedKey(twoWordsBack))
        guard id1 >= 0 else { return 0 }
        let id2 = oddict.findId(Self.normalizedKey(previousWord))
        guard id2 >= 0 else { return 0 }
        let id3 = oddict.findId(Self.normalizedKey(candidate))
        guard id3 >= 0 else { return 0 }
        return oddict.trigramCount(id1: id1, id2: id2, id3: id3)
    }

    /// Prefix completions sorted by descending frequency, excluding colloquial/shortcut/rare noise.
    func completions(prefix: String, maxResults: Int = 6) -> [String] {
        guard !prefix.isEmpty, !isEmpty, maxResults > 0 else { return [] }
        let lowered = Self.normalizedKey(prefix)
        if let oddict {
            return oddict.completions(lowerPrefix: lowered, maxResults: maxResults)
        }
        return
            words
            .filter { key, freq in
                key.count > lowered.count && key.count <= lowered.count + 6
                    && key.hasPrefix(lowered) && freq >= Self.nearbyMinimum
                    && !colloquial.contains(key) && !key.contains("'")
            }
            .sorted { $0.value != $1.value ? $0.value > $1.value : $0.key < $1.key }
            .prefix(maxResults)
            .compactMap { spellings[$0.key] }
            .filter { !Self.isShouted($0) }
    }

    /// Sentence-start suggestions (`^bos` bigrams, capitalized for the start of a sentence).
    func sentenceStartWords(maxResults: Int = 3) -> [String] {
        let raw = nextWords(previousWord: "^bos", maxResults: maxResults)
        guard !raw.isEmpty else { return [] }
        return raw.map { word in
            guard let first = word.first, first.isLowercase else { return word }
            return first.uppercased() + word.dropFirst()
        }
    }

    /// Conversational next-word predictions combining 3-gram `(twoWordsBack, previousWord)` and 2-gram context.
    func nextWords(previousWord: String, maxResults: Int = 3, twoWordsBack: String? = nil) -> [String] {
        let prevKey = Self.normalizedKey(previousWord).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !prevKey.isEmpty, !isEmpty, maxResults > 0 else { return [] }
        if let oddict {
            let prev1Id = oddict.findId(prevKey)
            guard prev1Id >= 0 else { return [] }
            var out: [String] = []
            var seen: Set<String> = []
            if let twoWordsBack {
                let prev2Key = Self.normalizedKey(twoWordsBack).trimmingCharacters(in: .whitespacesAndNewlines)
                if !prev2Key.isEmpty {
                    let prev2Id = oddict.findId(prev2Key)
                    if prev2Id >= 0 {
                        for tid in oddict.topTrigramTargets(id1: prev2Id, id2: prev1Id, limit: maxResults * 2) {
                            if (oddict.flagsAt(tid) & Self.badSuggestionFlags) == 0 {
                                let disp = oddict.displayAt(tid)
                                let low = disp.lowercased()
                                if !Self.isShouted(disp), low != prevKey, seen.insert(low).inserted {
                                    out.append(disp)
                                    if out.count >= maxResults { return out }
                                }
                            }
                        }
                    }
                }
            }
            for bid in oddict.topBigramTargets(srcId: prev1Id, limit: maxResults * 3) {
                if (oddict.flagsAt(bid) & Self.badSuggestionFlags) == 0 {
                    let disp = oddict.displayAt(bid)
                    let low = disp.lowercased()
                    if !Self.isShouted(disp), low != prevKey, seen.insert(low).inserted {
                        out.append(disp)
                        if out.count >= maxResults { break }
                    }
                }
            }
            return out
        }
        let prefix = prevKey + " "
        return
            pairs
            .filter { $0.key.hasPrefix(prefix) }
            .sorted { $0.value > $1.value }
            .prefix(maxResults)
            .compactMap { entry in
                let target = String(entry.key.dropFirst(prefix.count))
                return spellings[target] ?? target
            }
    }

    /// Common words near `word` (1 edit or neighbor slip away), in their usual spelling.
    func nearby(_ word: String, maxResults: Int = 64) -> [String] {
        guard !word.isEmpty, !isEmpty else { return [] }
        if let oddict {
            return oddict.nearby(word: word.replacingOccurrences(of: "’", with: "'"), maxResults: maxResults)
        }
        let typed = Array(Self.normalizedKey(word))
        var edits = Set<String>()
        for index in 0...typed.count {
            for letter in Self.letters {
                edits.insert(String(typed[..<index] + [letter] + typed[index...]))
            }
            guard index < typed.count else { continue }
            edits.insert(String(typed[..<index] + typed[(index + 1)...]))
            for letter in Self.letters where letter != typed[index] {
                edits.insert(String(typed[..<index] + [letter] + typed[(index + 1)...]))
            }
            if index + 1 < typed.count {
                edits.insert(String(typed[..<index] + [typed[index + 1], typed[index]] + typed[(index + 2)...]))
            }
        }
        edits.remove(String(typed))
        let typedLower = word.first?.isLowercase == true
        return edits.filter { (words[$0] ?? 0) >= Self.nearbyMinimum }.sorted().compactMap { key in
            if typedLower, let lower = lowerSpellings[key],
                lowerCounts[key, default: 0] * 2 >= upperCounts[key, default: 0]
            {
                return lower
            }
            return spellings[key]
        }
        .filter { !Self.isShouted($0) }
    }

    /// Swipe candidate retrieval stratified by `(startBase, endBase, length)` so medium and long
    /// German words (`Wochenende`, `Nachricht`, `Entschuldigung`) are never starved by short words.
    func swipeCandidates(
        startKeys: [Character],
        endKeys: [Character],
        minLen: Int,
        maxLen: Int,
        maxResults: Int = 520
    ) -> [String] {
        guard !isEmpty, !startKeys.isEmpty, !endKeys.isEmpty else { return [] }
        if let oddict {
            return oddict.swipeCandidates(
                startKeys: startKeys,
                endKeys: endKeys,
                minLen: minLen,
                maxLen: maxLen,
                maxResults: maxResults)
        }
        let startBases = Set(startKeys.map(Self.foldBaseChar))
        let endBases = Set(endKeys.map(Self.foldBaseChar))
        let lo = max(2, minLen)
        let hi = max(lo, min(22, maxLen))
        return
            words
            .filter { key, freq in
                guard freq >= Self.nearbyMinimum, key.count >= lo, key.count <= hi,
                    !colloquial.contains(key), key.allSatisfy(\.isLetter),
                    let f = key.first, let l = key.last
                else { return false }
                return startBases.contains(Self.foldBaseChar(f)) && endBases.contains(Self.foldBaseChar(l))
            }
            .sorted { $0.value > $1.value }
            .prefix(maxResults)
            .compactMap { spellings[$0.key] }
            .filter { !Self.isShouted($0) }
    }

    /// Written in capitals only, as abbreviations are ("SEA", "PDF").
    static func isShouted(_ text: String) -> Bool {
        text.count >= 2 && text == text.uppercased() && text != text.lowercased()
    }

    fileprivate static func foldBaseChar(_ c: Character) -> Character {
        switch c {
        case "ä", "Ä": "a"
        case "ö", "Ö": "o"
        case "ü", "Ü": "u"
        case "ß": "s"
        default: Character(c.lowercased())
        }
    }

    fileprivate static func baseIndex(_ c: Character) -> Int {
        let folded = foldBaseChar(c)
        guard let ascii = folded.asciiValue, ascii >= 97, ascii <= 122 else { return 26 }
        return Int(ascii - 97)
    }

    fileprivate static func normalizedKey(_ text: String) -> String {
        text.replacingOccurrences(of: "’", with: "'").lowercased()
    }

    private static func lines(_ text: String) -> [(String, Int)] {
        text.split(separator: "\n").compactMap { rawLine in
            let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !line.isEmpty, !line.hasPrefix("#") else { return nil }
            guard let tab = line.lastIndex(of: "\t"),
                let count = Int(line[line.index(after: tab)...].trimmingCharacters(in: .whitespaces))
            else { return nil }
            let word = line[..<tab].trimmingCharacters(in: .whitespaces)
            return word.isEmpty ? nil : (word, count)
        }
    }
}

// MARK: - Zero-Copy Memory-Mapped ODDC v1 Backing Store (< 300 KB dirty RAM)

private final class OddictBackingStore: @unchecked Sendable {
    private static let minLen = 2
    private static let maxLen = 22
    private static let lenSlots = maxLen - minLen + 1  // 21
    private static let baseSlots = 27  // a..z + other
    private static let bucketCount = baseSlots * lenSlots  // 567
    private static let shortPrefixCap = 36

    private let data: Data
    let wordCount: Int
    private let bigramEdgeCount: Int
    private let trigramCtxCount: Int
    private let trigramEdgeCount: Int
    private let shortcutCount: Int
    private let offLowerOffsets: Int
    private let offLowerBlob: Int
    private let offDisplayOffsets: Int
    private let offDisplayBlob: Int
    private let offFreqs: Int
    private let offFlags: Int
    private let offBiRows: Int
    private let offBiTargets: Int
    private let offBiFreqs: Int
    private let offTriKeys: Int
    private let offTriRows: Int
    private let offTriTargets: Int
    private let offTriFreqs: Int
    private let offShortcuts: Int

    // Ultra-compact flat CSR bucket table (~230 KB total dirty heap):
    // Indexed by `bucket = firstBaseIdx * 21 + (charLen - 2)`, sorted descending by frequency.
    private let bucketStarts: [UInt32]
    private let bucketWordIds: [UInt32]
    // Bits 0..4 = lastBaseIdx (0..26), bit 6 (0x40) = swipeEligible (pure letters & non-colloquial).
    private let bucketMeta: [UInt8]
    // Top standard completions for 1-2 character prefixes.
    private let shortPrefixes: [String: [UInt32]]

    init?(url: URL) {
        guard let mapped = try? Data(contentsOf: url, options: .mappedIfSafe), mapped.count >= 64 else {
            return nil
        }
        self.data = mapped

        func readU32(_ raw: UnsafeRawBufferPointer, _ offset: Int) -> Int {
            Int(UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offset, as: UInt32.self)))
        }

        var headerOk = false
        var wCount = 0
        var biCount = 0
        var triCtx = 0
        var triEdges = 0
        var scCount = 0
        var oLowOff = 0
        var oLowBlob = 0
        var oDispOff = 0
        var oDispBlob = 0
        var oFreqs = 0
        var oFlags = 0
        var oBiRows = 0
        var oBiTargets = 0
        var oAux = 0

        mapped.withUnsafeBytes { raw in
            guard raw[0] == 0x4F, raw[1] == 0x44, raw[2] == 0x44, raw[3] == 0x43 else { return }
            let ver = readU32(raw, 4)
            guard ver == 1 else { return }
            wCount = readU32(raw, 8)
            biCount = readU32(raw, 12)
            triCtx = readU32(raw, 16)
            triEdges = readU32(raw, 20)
            scCount = readU32(raw, 24)
            oLowOff = readU32(raw, 28)
            oLowBlob = readU32(raw, 32)
            oDispOff = readU32(raw, 36)
            oDispBlob = readU32(raw, 40)
            oFreqs = readU32(raw, 44)
            oFlags = readU32(raw, 48)
            oBiRows = readU32(raw, 52)
            oBiTargets = readU32(raw, 56)
            oAux = readU32(raw, 60)
            headerOk = wCount > 0 && oAux <= raw.count
        }
        guard headerOk else { return nil }

        self.wordCount = wCount
        self.bigramEdgeCount = biCount
        self.trigramCtxCount = triCtx
        self.trigramEdgeCount = triEdges
        self.shortcutCount = scCount
        self.offLowerOffsets = oLowOff
        self.offLowerBlob = oLowBlob
        self.offDisplayOffsets = oDispOff
        self.offDisplayBlob = oDispBlob
        self.offFreqs = oFreqs
        self.offFlags = oFlags
        self.offBiRows = oBiRows
        self.offBiTargets = oBiTargets
        self.offBiFreqs = oBiTargets + biCount * 4
        self.offTriKeys = oAux
        self.offTriRows = offTriKeys + triCtx * 8
        self.offTriTargets = offTriRows + (triCtx + 1) * 4
        self.offTriFreqs = offTriTargets + triEdges * 4
        self.offShortcuts = offTriFreqs + triEdges * 4

        // Build compact primitive CSR index in one streaming byte scan (zero String allocations per word).
        var perBucket = Array(repeating: [(freq: UInt32, id: UInt32, meta: UInt8)](), count: Self.bucketCount)
        var shortCand: [String: [(freq: UInt32, id: UInt32)]] = [:]
        shortCand.reserveCapacity(768)

        mapped.withUnsafeBytes { raw in
            let base = raw.baseAddress!
            for id in 0..<wCount {
                let fl = raw[oFlags + id]
                if (fl & (WordFrequency.flagTypoShortcut | WordFrequency.flagRareNoise)) != 0 {
                    continue
                }
                let lStart = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: oLowOff + id * 4, as: UInt32.self)))
                let lEnd = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: oLowOff + (id + 1) * 4, as: UInt32.self)))
                let byteLen = lEnd - lStart
                if byteLen <= 0 { continue }
                let ptr = base.assumingMemoryBound(to: UInt8.self).advanced(by: oLowBlob + lStart)
                if ptr[0] == 0x5E { continue }  // '^bos'

                // Exclude shouted abbreviations ("PDF", "SEA") by checking display bytes directly.
                let dStart = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: oDispOff + id * 4, as: UInt32.self)))
                let dEnd = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: oDispOff + (id + 1) * 4, as: UInt32.self)))
                if dEnd - dStart >= 2 {
                    let dPtr = base.assumingMemoryBound(to: UInt8.self).advanced(by: oDispBlob + dStart)
                    if Self.isShoutedUtf8(dPtr, count: dEnd - dStart) { continue }
                }

                let (charLen, firstBase, lastBase, pureLetters) = Self.scanUtf8Word(ptr, count: byteLen)
                let freq = UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: oFreqs + id * 4, as: UInt32.self))
                let isColloquial = (fl & WordFrequency.flagColloquialAccept) != 0

                if !isColloquial, charLen >= 2 {
                    // Record 1-char and 2-char prefixes if among top frequencies for that prefix.
                    if let p1 = Self.utf8Prefix(ptr, byteCount: byteLen, chars: 1) {
                        Self.insertTopPrefix(&shortCand, key: p1, freq: freq, id: UInt32(id))
                    }
                    if charLen >= 3, let p2 = Self.utf8Prefix(ptr, byteCount: byteLen, chars: 2) {
                        Self.insertTopPrefix(&shortCand, key: p2, freq: freq, id: UInt32(id))
                    }
                }

                if charLen >= Self.minLen, charLen <= Self.maxLen {
                    let bucket = firstBase * Self.lenSlots + (charLen - Self.minLen)
                    let swipeBit: UInt8 = (pureLetters && !isColloquial) ? 0x40 : 0
                    let meta = UInt8(lastBase & 0x1F) | swipeBit
                    perBucket[bucket].append((freq, UInt32(id), meta))
                }
            }
        }

        var starts = [UInt32]()
        starts.reserveCapacity(Self.bucketCount + 1)
        var ids = [UInt32]()
        ids.reserveCapacity(56_000)
        var metas = [UInt8]()
        metas.reserveCapacity(56_000)

        var lastCounts = [Int](repeating: 0, count: Self.baseSlots)
        for b in 0..<Self.bucketCount {
            starts.append(UInt32(ids.count))
            var entries = perBucket[b]
            perBucket[b] = []  // release temporary storage immediately
            if entries.isEmpty { continue }
            entries.sort { $0.freq != $1.freq ? $0.freq > $1.freq : $0.id < $1.id }

            for k in 0..<Self.baseSlots { lastCounts[k] = 0 }
            var totalKept = 0
            for entry in entries {
                let lb = Int(entry.meta & 0x1F)
                // Keep top 128 overall for nearby() PLUS up to 28 per ending letter so swipe never starves!
                if totalKept < 128 || lastCounts[lb] < 28 {
                    if lastCounts[lb] < 44 && totalKept < 320 {
                        ids.append(entry.id)
                        metas.append(entry.meta)
                        lastCounts[lb] += 1
                        totalKept += 1
                    }
                }
            }
        }
        starts.append(UInt32(ids.count))

        self.bucketStarts = starts
        self.bucketWordIds = ids
        self.bucketMeta = metas
        self.shortPrefixes = shortCand.mapValues { list in
            list.sorted { $0.freq != $1.freq ? $0.freq > $1.freq : $0.id < $1.id }.map(\.id)
        }
    }

    // MARK: Fast UTF-8 Byte Helpers

    private static func insertTopPrefix(
        _ map: inout [String: [(freq: UInt32, id: UInt32)]],
        key: String,
        freq: UInt32,
        id: UInt32
    ) {
        if var arr = map[key] {
            if arr.count < shortPrefixCap {
                arr.append((freq, id))
                map[key] = arr
            } else if let minIdx = arr.indices.min(by: { arr[$0].freq < arr[$1].freq }), arr[minIdx].freq < freq {
                arr[minIdx] = (freq, id)
                map[key] = arr
            }
        } else {
            var arr: [(freq: UInt32, id: UInt32)] = []
            arr.reserveCapacity(shortPrefixCap)
            arr.append((freq, id))
            map[key] = arr
        }
    }

    private static func utf8Prefix(_ ptr: UnsafePointer<UInt8>, byteCount: Int, chars: Int) -> String? {
        var seen = 0
        var idx = 0
        while idx < byteCount {
            if (ptr[idx] & 0xC0) != 0x80 {
                if seen == chars { break }
                seen += 1
            }
            idx += 1
        }
        guard seen == chars else { return nil }
        return String(decoding: UnsafeBufferPointer(start: ptr, count: idx), as: UTF8.self)
    }

    private static func isShoutedUtf8(_ ptr: UnsafePointer<UInt8>, count: Int) -> Bool {
        var hasUpper = false
        var i = 0
        while i < count {
            let b = ptr[i]
            if b >= 0x61 && b <= 0x7A { return false }  // ASCII lowercase
            if b >= 0x41 && b <= 0x5A { hasUpper = true }  // ASCII uppercase
            if b == 0xC3, i + 1 < count {
                let b2 = ptr[i + 1]
                // ä=A4, ö=B6, ü=BC, ß=9F
                if b2 == 0xA4 || b2 == 0xB6 || b2 == 0xBC || b2 == 0x9F { return false }
                if b2 == 0x84 || b2 == 0x96 || b2 == 0x9C { hasUpper = true }
                i += 2
                continue
            }
            i += 1
        }
        return hasUpper
    }

    private static func scanUtf8Word(_ ptr: UnsafePointer<UInt8>, count: Int)
        -> (charLen: Int, firstBase: Int, lastBase: Int, pureLetters: Bool)
    {
        var charLen = 0
        var firstBase = 26
        var lastBase = 26
        var pureLetters = true
        var i = 0
        while i < count {
            let b = ptr[i]
            let baseIdx: Int
            let isLetter: Bool
            let step: Int
            if b < 0x80 {
                step = 1
                if b >= 0x61 && b <= 0x7A {
                    baseIdx = Int(b - 0x61)
                    isLetter = true
                } else {
                    baseIdx = 26
                    isLetter = false
                }
            } else if b == 0xC3, i + 1 < count {
                step = 2
                switch ptr[i + 1] {
                case 0xA4, 0xA1, 0xA0, 0xA2:  // ä, á, à, â
                    baseIdx = 0
                    isLetter = true
                case 0xB6, 0xB3, 0xB2, 0xB4:  // ö, ó, ò, ô
                    baseIdx = 14
                    isLetter = true
                case 0xBC, 0xBA, 0xB9, 0xBB:  // ü, ú, ù, û
                    baseIdx = 20
                    isLetter = true
                case 0x9F:  // ß
                    baseIdx = 18
                    isLetter = true
                case 0xA9, 0xA8, 0xAA, 0xAB:  // é, è, ê, ë
                    baseIdx = 4
                    isLetter = true
                default:
                    baseIdx = 26
                    isLetter = true
                }
            } else if (b & 0xE0) == 0xC0 {
                step = 2
                baseIdx = 26
                isLetter = true
            } else if (b & 0xF0) == 0xE0 {
                step = 3
                baseIdx = 26
                isLetter = false
            } else {
                step = 4
                baseIdx = 26
                isLetter = false
            }
            if charLen == 0 { firstBase = baseIdx }
            lastBase = baseIdx
            if !isLetter { pureLetters = false }
            charLen += 1
            i += step
        }
        return (charLen, firstBase, lastBase, pureLetters)
    }

    // MARK: Binary Search & Lookups in mmap

    func findId(_ lower: String) -> Int {
        guard !lower.isEmpty, wordCount > 0 else { return -1 }
        var target = lower
        return target.withUTF8 { utf8 in
            data.withUnsafeBytes { raw in
                let base = raw.baseAddress!.assumingMemoryBound(to: UInt8.self)
                var lo = 0
                var hi = wordCount - 1
                while lo <= hi {
                    let mid = (lo + hi) >> 1
                    let cmp = compareLower(raw: raw, base: base, id: mid, target: utf8)
                    if cmp < 0 {
                        lo = mid + 1
                    } else if cmp > 0 {
                        hi = mid - 1
                    } else {
                        return mid
                    }
                }
                return -1
            }
        }
    }

    private func lowerBoundPrefix(_ lowerPrefix: String) -> Int {
        var target = lowerPrefix
        return target.withUTF8 { utf8 in
            data.withUnsafeBytes { raw in
                let base = raw.baseAddress!.assumingMemoryBound(to: UInt8.self)
                var lo = 0
                var hi = wordCount
                while lo < hi {
                    let mid = (lo + hi) >> 1
                    if compareLower(raw: raw, base: base, id: mid, target: utf8) < 0 {
                        lo = mid + 1
                    } else {
                        hi = mid
                    }
                }
                return lo
            }
        }
    }

    private func compareLower(
        raw: UnsafeRawBufferPointer,
        base: UnsafePointer<UInt8>,
        id: Int,
        target: UnsafeBufferPointer<UInt8>
    ) -> Int {
        let start = Int(
            UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + id * 4, as: UInt32.self)))
        let end = Int(
            UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + (id + 1) * 4, as: UInt32.self)))
        let lenA = end - start
        let lenB = target.count
        let minL = min(lenA, lenB)
        let ptrA = base.advanced(by: offLowerBlob + start)
        for i in 0..<minL {
            let ba = Int(ptrA[i])
            let bb = Int(target[i])
            if ba != bb { return ba - bb }
        }
        return lenA - lenB
    }

    func lowerAt(_ id: Int) -> String {
        data.withUnsafeBytes { raw in
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + id * 4, as: UInt32.self)))
            let end = Int(
                UInt32(
                    littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + (id + 1) * 4, as: UInt32.self)))
            let ptr = raw.baseAddress!.assumingMemoryBound(to: UInt8.self).advanced(by: offLowerBlob + start)
            return String(decoding: UnsafeBufferPointer(start: ptr, count: max(0, end - start)), as: UTF8.self)
        }
    }

    func displayAt(_ id: Int) -> String {
        data.withUnsafeBytes { raw in
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offDisplayOffsets + id * 4, as: UInt32.self)))
            let end = Int(
                UInt32(
                    littleEndian: raw.loadUnaligned(fromByteOffset: offDisplayOffsets + (id + 1) * 4, as: UInt32.self)))
            if end <= start {
                let lStart = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + id * 4, as: UInt32.self)))
                let lEnd = Int(
                    UInt32(
                        littleEndian: raw.loadUnaligned(
                            fromByteOffset: offLowerOffsets + (id + 1) * 4, as: UInt32.self)))
                let ptr = raw.baseAddress!.assumingMemoryBound(to: UInt8.self).advanced(by: offLowerBlob + lStart)
                return String(decoding: UnsafeBufferPointer(start: ptr, count: max(0, lEnd - lStart)), as: UTF8.self)
            }
            let ptr = raw.baseAddress!.assumingMemoryBound(to: UInt8.self).advanced(by: offDisplayBlob + start)
            return String(decoding: UnsafeBufferPointer(start: ptr, count: end - start), as: UTF8.self)
        }
    }

    func freqAt(_ id: Int) -> Int {
        data.withUnsafeBytes { raw in
            Int(UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offFreqs + id * 4, as: UInt32.self)))
        }
    }

    func flagsAt(_ id: Int) -> UInt8 {
        data[offFlags + id]
    }

    func shortcutTargetId(_ id: Int) -> Int {
        guard shortcutCount > 0 else { return -1 }
        return data.withUnsafeBytes { raw in
            var lo = 0
            var hi = shortcutCount - 1
            while lo <= hi {
                let mid = (lo + hi) >> 1
                let src = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offShortcuts + mid * 8, as: UInt32.self)))
                if src < id {
                    lo = mid + 1
                } else if src > id {
                    hi = mid - 1
                } else {
                    return Int(
                        UInt32(
                            littleEndian: raw.loadUnaligned(
                                fromByteOffset: offShortcuts + mid * 8 + 4, as: UInt32.self)))
                }
            }
            return -1
        }
    }

    func bigramCount(srcId: Int, dstId: Int) -> Int {
        data.withUnsafeBytes { raw in
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiRows + srcId * 4, as: UInt32.self)))
            let end = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiRows + (srcId + 1) * 4, as: UInt32.self)))
            for e in start..<end {
                let target = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiTargets + e * 4, as: UInt32.self)))
                if target == dstId {
                    return Int(
                        UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiFreqs + e * 4, as: UInt32.self)))
                }
            }
            return 0
        }
    }

    func topBigramTargets(srcId: Int, limit: Int) -> [Int] {
        data.withUnsafeBytes { raw in
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiRows + srcId * 4, as: UInt32.self)))
            let end = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offBiRows + (srcId + 1) * 4, as: UInt32.self)))
            let n = min(limit, max(0, end - start))
            guard n > 0 else { return [] }
            var out = [Int]()
            out.reserveCapacity(n)
            for i in 0..<n {
                out.append(
                    Int(
                        UInt32(
                            littleEndian: raw.loadUnaligned(
                                fromByteOffset: offBiTargets + (start + i) * 4, as: UInt32.self))))
            }
            return out
        }
    }

    private func findTrigramRow(raw: UnsafeRawBufferPointer, id1: Int, id2: Int) -> Int {
        guard trigramCtxCount > 0 else { return -1 }
        let key = (UInt64(UInt32(id1)) << 32) | UInt64(UInt32(id2))
        var lo = 0
        var hi = trigramCtxCount - 1
        while lo <= hi {
            let mid = (lo + hi) >> 1
            let k = UInt64(littleEndian: raw.loadUnaligned(fromByteOffset: offTriKeys + mid * 8, as: UInt64.self))
            if k < key {
                lo = mid + 1
            } else if k > key {
                hi = mid - 1
            } else {
                return mid
            }
        }
        return -1
    }

    func trigramCount(id1: Int, id2: Int, id3: Int) -> Int {
        data.withUnsafeBytes { raw in
            let row = findTrigramRow(raw: raw, id1: id1, id2: id2)
            guard row >= 0 else { return 0 }
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriRows + row * 4, as: UInt32.self)))
            let end = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriRows + (row + 1) * 4, as: UInt32.self)))
            for e in start..<end {
                let target = Int(
                    UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriTargets + e * 4, as: UInt32.self)))
                if target == id3 {
                    return Int(
                        UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriFreqs + e * 4, as: UInt32.self)))
                }
            }
            return 0
        }
    }

    func topTrigramTargets(id1: Int, id2: Int, limit: Int) -> [Int] {
        data.withUnsafeBytes { raw in
            let row = findTrigramRow(raw: raw, id1: id1, id2: id2)
            guard row >= 0 else { return [] }
            let start = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriRows + row * 4, as: UInt32.self)))
            let end = Int(
                UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: offTriRows + (row + 1) * 4, as: UInt32.self)))
            let n = min(limit, max(0, end - start))
            guard n > 0 else { return [] }
            var out = [Int]()
            out.reserveCapacity(n)
            for i in 0..<n {
                out.append(
                    Int(
                        UInt32(
                            littleEndian: raw.loadUnaligned(
                                fromByteOffset: offTriTargets + (start + i) * 4, as: UInt32.self))))
            }
            return out
        }
    }

    func completions(lowerPrefix: String, maxResults: Int) -> [String] {
        if lowerPrefix.count <= 2 {
            guard let ids = shortPrefixes[lowerPrefix] else { return [] }
            var out: [String] = []
            out.reserveCapacity(maxResults)
            for id in ids {
                let disp = displayAt(Int(id))
                if disp.count > lowerPrefix.count {
                    out.append(disp)
                    if out.count >= maxResults { break }
                }
            }
            return out
        }

        let start = lowerBoundPrefix(lowerPrefix)
        guard start < wordCount else { return [] }
        var topIds = [Int](repeating: -1, count: maxResults)
        var topFreqs = [Int](repeating: -1, count: maxResults)
        var count = 0

        var prefCopy = lowerPrefix
        prefCopy.withUTF8 { prefUtf8 in
            data.withUnsafeBytes { raw in
                let base = raw.baseAddress!.assumingMemoryBound(to: UInt8.self)
                var i = start
                while i < wordCount {
                    let lStart = Int(
                        UInt32(
                            littleEndian: raw.loadUnaligned(fromByteOffset: offLowerOffsets + i * 4, as: UInt32.self))
                    )
                    let lEnd = Int(
                        UInt32(
                            littleEndian: raw.loadUnaligned(
                                fromByteOffset: offLowerOffsets + (i + 1) * 4, as: UInt32.self)))
                    let len = lEnd - lStart
                    if len < prefUtf8.count { break }
                    let ptr = base.advanced(by: offLowerBlob + lStart)
                    var matches = true
                    for k in 0..<prefUtf8.count where ptr[k] != prefUtf8[k] {
                        matches = false
                        break
                    }
                    if !matches { break }

                    let fl = raw[offFlags + i]
                    if len > prefUtf8.count, (fl & WordFrequency.badSuggestionFlags) == 0 {
                        let dStart = Int(
                            UInt32(
                                littleEndian: raw.loadUnaligned(
                                    fromByteOffset: offDisplayOffsets + i * 4, as: UInt32.self)))
                        let dEnd = Int(
                            UInt32(
                                littleEndian: raw.loadUnaligned(
                                    fromByteOffset: offDisplayOffsets + (i + 1) * 4, as: UInt32.self)))
                        let shouted =
                            (dEnd - dStart >= 2)
                            && Self.isShoutedUtf8(base.advanced(by: offDisplayBlob + dStart), count: dEnd - dStart)
                        if !shouted {
                            let freq = Int(
                                UInt32(
                                    littleEndian: raw.loadUnaligned(fromByteOffset: offFreqs + i * 4, as: UInt32.self)))
                            if count < maxResults || freq > topFreqs[maxResults - 1] {
                                var pos: Int
                                if count < maxResults {
                                    pos = count
                                    count += 1
                                } else {
                                    pos = maxResults - 1
                                }
                                topIds[pos] = i
                                topFreqs[pos] = freq
                                while pos > 0 && topFreqs[pos] > topFreqs[pos - 1] {
                                    topFreqs.swapAt(pos, pos - 1)
                                    topIds.swapAt(pos, pos - 1)
                                    pos -= 1
                                }
                            }
                        }
                    }
                    i += 1
                }
            }
        }
        guard count > 0 else { return [] }
        return (0..<count).map { displayAt(topIds[$0]) }
    }

    func nearby(word: String, maxResults: Int) -> [String] {
        let lowered = word.lowercased()
        let chars = Array(lowered)
        guard let first = chars.first else { return [] }

        var out: [String] = []
        out.reserveCapacity(maxResults * 2)
        var seen: Set<String> = [lowered]

        func addId(_ id: Int) {
            guard id >= 0 else { return }
            let fl = flagsAt(id)
            guard (fl & (WordFrequency.flagTypoShortcut | WordFrequency.flagRareNoise)) == 0 else { return }
            let disp = displayAt(id)
            guard !WordFrequency.isShouted(disp) else { return }
            if seen.insert(disp.lowercased()).inserted {
                out.append(disp)
            }
        }

        // 1. Exact 1-deletion & 1-transposition binary-search probes in mmap (finds all 210k words with 0 RAM).
        if chars.count >= 3 {
            for i in chars.indices {
                let deleted = String(chars[..<i] + chars[(i + 1)...])
                addId(findId(deleted))
                if i + 1 < chars.count, chars[i] != chars[i + 1] {
                    let swapped = String(chars[..<i] + [chars[i + 1], chars[i]] + chars[(i + 2)...])
                    addId(findId(swapped))
                }
            }
        }

        // 2. High-frequency (firstBase, len) CSR buckets covering substitutions, insertions, and neighbor slips.
        let firstBase = WordFrequency.baseIndex(first)
        var initials: [Int] = [firstBase]
        for nb in Self.qwertzNeighborBases(of: first) where !initials.contains(nb) {
            initials.append(nb)
        }
        if chars.count >= 2 {
            let secondBase = WordFrequency.baseIndex(chars[1])
            if !initials.contains(secondBase) { initials.append(secondBase) }
        }

        let deltas = chars.count >= 6 ? [0, -1, 1, -2, 2] : [0, -1, 1]
        for delta in deltas {
            let targetLen = chars.count + delta
            guard targetLen >= Self.minLen, targetLen <= Self.maxLen else { continue }
            let isFar = abs(delta) == 2
            for baseIdx in initials {
                if isFar && baseIdx != firstBase { continue }
                let bucket = baseIdx * Self.lenSlots + (targetLen - Self.minLen)
                let bStart = Int(bucketStarts[bucket])
                let bEnd = Int(bucketStarts[bucket + 1])
                let quota = isFar ? 20 : (baseIdx == firstBase ? max(64, maxResults) : max(24, maxResults / 2))
                var taken = 0
                for pos in bStart..<bEnd {
                    addId(Int(bucketWordIds[pos]))
                    taken += 1
                    if taken >= quota { break }
                }
            }
        }
        return out
    }

    func swipeCandidates(
        startKeys: [Character],
        endKeys: [Character],
        minLen: Int,
        maxLen: Int,
        maxResults: Int
    ) -> [String] {
        var startBases: [Int] = []
        for s in startKeys {
            let b = WordFrequency.baseIndex(s)
            if b < 26, !startBases.contains(b) { startBases.append(b) }
        }
        var endBases: [Int] = []
        for e in endKeys {
            let b = WordFrequency.baseIndex(e)
            if b < 26, !endBases.contains(b) { endBases.append(b) }
        }
        guard !startBases.isEmpty, !endBases.isEmpty else { return [] }

        let lo = max(Self.minLen, min(Self.maxLen, minLen))
        let hi = max(lo, min(Self.maxLen, maxLen))
        var out: [String] = []
        out.reserveCapacity(min(maxResults, 520))
        var seen: Set<UInt32> = []

        for (si, sb) in startBases.enumerated() {
            for (ei, eb) in endBases.enumerated() {
                let perLenQuota: Int
                let pairBudget: Int
                if si == 0 && ei == 0 {
                    perLenQuota = 36
                    pairBudget = 220
                } else if si <= 1 && ei <= 1 {
                    perLenQuota = 14
                    pairBudget = 80
                } else if si <= 2 && ei <= 2 {
                    perLenQuota = 6
                    pairBudget = 32
                } else {
                    perLenQuota = 3
                    pairBudget = 14
                }
                var pairTaken = 0
                let ebMask = UInt8(eb)
                for len in lo...hi {
                    let bucket = sb * Self.lenSlots + (len - Self.minLen)
                    let bStart = Int(bucketStarts[bucket])
                    let bEnd = Int(bucketStarts[bucket + 1])
                    var lenTaken = 0
                    for pos in bStart..<bEnd {
                        let meta = bucketMeta[pos]
                        guard (meta & 0x40) != 0, (meta & 0x1F) == ebMask else { continue }
                        let wid = bucketWordIds[pos]
                        if seen.insert(wid).inserted {
                            out.append(displayAt(Int(wid)))
                            lenTaken += 1
                            pairTaken += 1
                            if lenTaken >= perLenQuota || pairTaken >= pairBudget || out.count >= maxResults {
                                break
                            }
                        }
                    }
                    if pairTaken >= pairBudget || out.count >= maxResults { break }
                }
                if out.count >= maxResults { break }
            }
            if out.count >= maxResults { break }
        }
        return out
    }

    private static let qwertzRows: [[Character]] = [
        Array("qwertzuiopü"),
        Array("asdfghjklöä"),
        Array("yxcvbnmß")
    ]
    private static let qwertzRowStarts: [Double] = [0.0, 0.0, 1.5]

    private static func qwertzNeighborBases(of key: Character) -> [Int] {
        let lower = Character(key.lowercased())
        var keyPos: (r: Int, x: Double)?
        for (r, row) in qwertzRows.enumerated() {
            if let idx = row.firstIndex(of: lower) {
                keyPos = (r, Double(idx) + qwertzRowStarts[r])
                break
            }
        }
        guard let keyPos else { return [] }
        var out: [Int] = []
        for (r, row) in qwertzRows.enumerated() where abs(r - keyPos.r) <= 1 {
            for (idx, ch) in row.enumerated() {
                let x = Double(idx) + qwertzRowStarts[r]
                if abs(x - keyPos.x) <= 1.05 {
                    let b = WordFrequency.baseIndex(ch)
                    if b < 26, !out.contains(b) { out.append(b) }
                }
            }
        }
        return out
    }
}
