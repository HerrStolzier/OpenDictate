import Foundation

/// How common German words are, alone and after the word before, from
/// Wortschatz Leipzig (`ios/Keyboard/THIRD_PARTY_NOTICES.md`): iOS's
/// dictionary knows neither, so without it a rare word like "Sega" can beat
/// "mega". Empty until the keyboard has read its lists, and in the app.
struct WordFrequency: Sendable {
    /// By lower case, the counts of all spellings together.
    private var words: [String: Int] = [:]
    /// The most common spelling of each word ("Haus", "nicht").
    private var spellings: [String: String] = [:]
    /// Lowercase spelling and per-case frequency totals so words often written lowercase
    /// ("scheiße") stay lowercase when typed mid-sentence while true nouns ("Haus") keep capitals.
    private var lowerSpellings: [String: String] = [:]
    private var lowerCounts: [String: Int] = [:]
    private var upperCounts: [String: Int] = [:]
    /// "first second" in lower case.
    private var pairs: [String: Int] = [:]
    /// Words the list writes only with a capital ("Stunde"), by lower case.
    private var capitalOnly: Set<String> = []
    /// Everyday colloquial, slang, regional, profanity, and contraction words from `dach-alltag.txt`.
    private var colloquial: Set<String> = []

    /// Words below this count are not offered as near words.
    static let nearbyMinimum = 20
    /// From this count a word the list writes only with a capital is a noun
    /// whatever is typed ("stunde" → "Stunde").
    static let nounMinimum = 45
    private static let strictNounSuffixes = [
        "ung", "heit", "keit", "schaft", "tion", "tät", "fahrt", "kunft", "abend", "urlaub", "termin"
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

    init() {}

    /// `words`: one "word<TAB>count" per line; `pairs`: "first second<TAB>count";
    /// `extraWords`: optional supplementary everyday DACH list (`dach-alltag.txt`).
    init(words: String, pairs: String, extraWords: String = "") {
        var best: [String: Int] = [:]
        var writtenLower: Set<String> = []
        var standardKeys: Set<String> = []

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
                standardKeys.insert(key)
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
            // A word in capitals only wins when no other spelling is listed:
            // "gründet" (86) over "GRÜNDET" (93), but "SEA" stays "SEA".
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

    /// The lists bundled with the keyboard; empty where they are missing.
    /// Read once per process: iOS makes a new keyboard each time it shows.
    static let shared = bundled()

    static func bundled() -> WordFrequency {
        func read(_ name: String) -> String {
            guard let url = Bundle.main.url(forResource: name, withExtension: "txt") else { return "" }
            return (try? String(contentsOf: url, encoding: .utf8)) ?? ""
        }
        return WordFrequency(
            words: read("wortschatz-de"),
            pairs: read("wortschatz-de-pairs"),
            extraWords: read("dach-alltag"))
    }

    var isEmpty: Bool { words.isEmpty }

    /// True when `word` is listed in the uncensored everyday DACH supplement (`dach-alltag.txt`).
    func isColloquial(_ word: String) -> Bool { colloquial.contains(Self.normalizedKey(word)) }

    /// A word typed in lower case that the list writes only with a capital,
    /// and often: its spelling ("stunde" → "Stunde"); otherwise nil.
    func capitalised(_ word: String) -> String? {
        let key = Self.normalizedKey(word)
        guard word == key, capitalOnly.contains(key), count(word) >= Self.nounMinimum else { return nil }
        return spellings[key]
    }

    func count(_ word: String) -> Int { words[Self.normalizedKey(word)] ?? 0 }

    func count(_ word: String, after previous: String) -> Int {
        pairs[Self.normalizedKey(previous) + " " + Self.normalizedKey(word)] ?? 0
    }

    /// Common words one letter away from `word`: changed, missing, extra, or
    /// swapped with the next, in their usual spelling; abbreviations written
    /// in capitals ("SEA" for "sega") are left out.
    func nearby(_ word: String) -> [String] {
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

    /// Written in capitals only, as abbreviations are ("SEA", "PDF").
    static func isShouted(_ text: String) -> Bool { text.count >= 2 && text == text.uppercased() }

    private static func normalizedKey(_ text: String) -> String {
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
