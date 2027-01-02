import Foundation

/// Local-only pair-suppression & 4-gate post-dictation correction learner.
///
/// Prevents the two classic mobile-keyboard poisoning bugs:
/// 1. **Pair-block instead of blind typo memorization:** Undoing an autocorrection `X -> Y`
///    immediately suppresses the specific pair `X !-> Y` (so `X` stops turning into `Y`),
///    and only promotes `X` to permanent `ownWords` after 2 deliberate confirmations.
/// 2. **4-Gate False-Positive Filter on post-dictation user edits:** Since most edits after
///    dictating are stylistic rewrites (`"heute"` -> `"morgen"`), a pair `spokenWrong -> userRight`
///    is only eligible when:
///    - Gate 1 (Context Anchors): Surrounding left/right words stayed intact (single-span edit).
///    - Gate 2 (Phonetic/Orthographic Proximity): German phonetic normalized edit distance <= 0.38
///      OR compound join/split (`"Open Dictate"` -> `"OpenDictate"`).
///    - Gate 3 (Core Grammar Guard): Never overwrites core German function/time words.
///    - Gate 4 (Consistency / Explicit Tap): Auto-promoted after 2 consistent edits across
///      dictations, or 1 tap on the suggestion strip confirmation chip (`"Merken: <Wort>?"`).
final class LearnedCorrectionsStore: @unchecked Sendable {
    struct PostDictationCandidate: Equatable, Sendable {
        let spokenWrong: String
        let userRight: String
        let autoPromoted: Bool
    }

    private struct FreshDictationWindow {
        var prefixBeforeDictation: String
        var dictatedTokens: [String]
        var timestamp: TimeInterval
    }

    static let undoPromoteThreshold = 2
    static let dictationAutoPromoteThreshold = 2
    private static let maxDictationEditAgeSeconds: TimeInterval = 45.0
    private static let maxSavedPairs = 256
    private static let maxSavedReplacements = 200
    private static let maxPhoneticNormDist = 0.38

    private static let protectedCoreWords: Set<String> = [
        "ich", "du", "er", "sie", "es", "wir", "ihr", "mir", "dir", "mich", "dich", "ihm", "ihn",
        "und", "oder", "aber", "denn", "weil", "dass", "das", "der", "die", "den", "dem", "des",
        "ein", "eine", "einen", "einem", "einer", "kein", "keine", "nicht", "nichts", "ist", "sind",
        "war", "hat", "haben", "wird", "werden", "kann", "muss", "soll", "will", "heute", "morgen",
        "gestern", "jetzt", "gleich", "hier", "dort", "gut", "sehr", "auch", "noch", "schon", "mal"
    ]

    private let lock = NSLock()
    private var suppressedOrder: [String] = []
    private var suppressedSet: Set<String> = []
    private var undoCounts: [String: Int] = [:]
    private var learnedOrder: [String] = []
    private var learnedDictationMap: [String: String] = [:]
    private var pendingDictationCounts: [String: Int] = [:]
    private var activeDictationWindow: FreshDictationWindow?

    var suppressedPairCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return suppressedSet.count
    }

    var learnedReplacementCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return learnedDictationMap.count
    }

    func clearAll() {
        lock.lock()
        defer { lock.unlock() }
        suppressedOrder.removeAll()
        suppressedSet.removeAll()
        undoCounts.removeAll()
        learnedOrder.removeAll()
        learnedDictationMap.removeAll()
        pendingDictationCounts.removeAll()
        activeDictationWindow = nil
    }

    func clearSessionWindow() {
        lock.lock()
        defer { lock.unlock() }
        activeDictationWindow = nil
    }

    // MARK: Typing Undo Pair-Suppression

    /// Records that the user undid an automatic correction `originalTyped -> unwantedReplacement`.
    /// Immediately blocks `(originalTyped, unwantedReplacement)` and returns `true` only once
    /// `originalTyped` has been deliberately kept at least twice.
    func recordAutocorrectUndo(originalTyped: String, unwantedReplacement: String) -> Bool {
        let src = originalTyped.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let dst = unwantedReplacement.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard src.count >= 2, !dst.isEmpty, src != dst else { return false }

        lock.lock()
        defer { lock.unlock() }
        addSuppressedPairLocked(srcLower: src, dstLower: dst)
        let count = (undoCounts[src] ?? 0) + 1
        undoCounts[src] = count
        if undoCounts.count > Self.maxSavedPairs, let first = undoCounts.keys.first {
            undoCounts.removeValue(forKey: first)
        }
        return count >= Self.undoPromoteThreshold
    }

    func isPairSuppressed(typedWord: String, candidateReplacement: String) -> Bool {
        let src = typedWord.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let dst = candidateReplacement.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !src.isEmpty, !dst.isEmpty else { return false }
        lock.lock()
        defer { lock.unlock() }
        return suppressedSet.contains("\(src)\t\(dst)")
    }

    func suppressedPairsSnapshot() -> Set<String> {
        lock.lock()
        defer { lock.unlock() }
        return suppressedSet
    }

    // MARK: 4-Gate Post-Dictation Learning

    func recordFreshDictation(
        prefixBeforeInsert: String,
        dictatedText: String,
        now: TimeInterval = Date().timeIntervalSince1970
    ) {
        let tokens = Self.tokenizeWords(dictatedText)
        lock.lock()
        defer { lock.unlock() }
        guard !tokens.isEmpty else {
            activeDictationWindow = nil
            return
        }
        activeDictationWindow = FreshDictationWindow(
            prefixBeforeDictation: String(prefixBeforeInsert.suffix(120)),
            dictatedTokens: tokens,
            timestamp: now)
    }

    func evaluatePostDictationEdit(
        currentTextBeforeCursor: String,
        now: TimeInterval = Date().timeIntervalSince1970
    ) -> PostDictationCandidate? {
        lock.lock()
        defer { lock.unlock() }
        guard let win = activeDictationWindow else { return nil }
        if now - win.timestamp > Self.maxDictationEditAgeSeconds {
            activeDictationWindow = nil
            return nil
        }
        let editedTail: String
        if !win.prefixBeforeDictation.isEmpty {
            guard let range = currentTextBeforeCursor.range(of: win.prefixBeforeDictation, options: .backwards) else {
                return nil
            }
            editedTail = String(currentTextBeforeCursor[range.upperBound...])
        } else {
            editedTail = currentTextBeforeCursor
        }

        let hyp = win.dictatedTokens
        let edt = Self.tokenizeWords(editedTail)
        guard !hyp.isEmpty, !edt.isEmpty else { return nil }

        // Gate 1: Prefix/suffix anchor matching — isolate a single edited span (1..2 words -> 1..2 words).
        var pre = 0
        while pre < hyp.count && pre < edt.count && hyp[pre] == edt[pre] {
            pre += 1
        }
        var hypEnd = hyp.count
        var edtEnd = edt.count
        while hypEnd > pre && edtEnd > pre && hyp[hypEnd - 1] == edt[edtEnd - 1] {
            hypEnd -= 1
            edtEnd -= 1
        }

        let hypSpanLen = hypEnd - pre
        let edtSpanLen = edtEnd - pre
        guard (1...2).contains(hypSpanLen), (1...2).contains(edtSpanLen) else { return nil }

        let unchangedAnchors = pre + (hyp.count - hypEnd)
        if hyp.count >= 2 && unchangedAnchors == 0 { return nil }
        if hyp.count >= 4 && unchangedAnchors * 2 < hyp.count { return nil }

        let spokenSpan = hyp[pre..<hypEnd].joined(separator: " ")
        let editedSpan = edt[pre..<edtEnd].joined(separator: " ")
        guard spokenSpan != editedSpan, editedSpan.count >= 3 else { return nil }
        guard Self.passesPhoneticAndGrammarGates(spokenSpan: spokenSpan, editedSpan: editedSpan) else {
            return nil
        }

        // Advance window tokens so subsequent keystrokes don't double-count the same edit.
        activeDictationWindow?.dictatedTokens = edt

        let pairKey = "\(spokenSpan.lowercased())\t\(editedSpan)"
        let seen = (pendingDictationCounts[pairKey] ?? 0) + 1
        pendingDictationCounts[pairKey] = seen
        let autoPromoted = seen >= Self.dictationAutoPromoteThreshold
        if autoPromoted {
            promoteDictationReplacementLocked(spokenWrong: spokenSpan, userRight: editedSpan)
        }
        return PostDictationCandidate(
            spokenWrong: spokenSpan,
            userRight: editedSpan,
            autoPromoted: autoPromoted)
    }

    func confirmDictationReplacement(spokenWrong: String, userRight: String) {
        guard Self.passesPhoneticAndGrammarGates(spokenSpan: spokenWrong, editedSpan: userRight) else { return }
        lock.lock()
        defer { lock.unlock() }
        promoteDictationReplacementLocked(spokenWrong: spokenWrong, userRight: userRight)
    }

    func learnedReplacementsSnapshot() -> [String: String] {
        lock.lock()
        defer { lock.unlock() }
        return learnedDictationMap
    }

    // MARK: TSV Serialization for Local App Group Persistence

    func serializeSuppressedPairs() -> String {
        lock.lock()
        defer { lock.unlock() }
        return suppressedOrder.joined(separator: "\n")
    }

    func loadSuppressedPairs(_ raw: String?) {
        lock.lock()
        defer { lock.unlock() }
        suppressedOrder.removeAll()
        suppressedSet.removeAll()
        guard let raw, !raw.isEmpty else { return }
        for line in raw.split(separator: "\n") {
            let parts = line.split(separator: "\t", maxSplits: 1)
            guard parts.count == 2 else { continue }
            addSuppressedPairLocked(srcLower: String(parts[0]), dstLower: String(parts[1]))
        }
    }

    func serializeDictationReplacements() -> String {
        lock.lock()
        defer { lock.unlock() }
        return learnedOrder.compactMap { key in
            learnedDictationMap[key].map { "\(key)\t\($0)" }
        }.joined(separator: "\n")
    }

    func loadDictationReplacements(_ raw: String?) {
        lock.lock()
        defer { lock.unlock() }
        learnedOrder.removeAll()
        learnedDictationMap.removeAll()
        guard let raw, !raw.isEmpty else { return }
        for line in raw.split(separator: "\n") {
            let parts = line.split(separator: "\t", maxSplits: 1)
            guard parts.count == 2 else { continue }
            promoteDictationReplacementLocked(spokenWrong: String(parts[0]), userRight: String(parts[1]))
        }
    }

    private func addSuppressedPairLocked(srcLower: String, dstLower: String) {
        let key = "\(srcLower)\t\(dstLower)"
        if suppressedSet.contains(key) {
            suppressedOrder.removeAll { $0 == key }
        } else {
            suppressedSet.insert(key)
        }
        suppressedOrder.append(key)
        while suppressedOrder.count > Self.maxSavedPairs {
            let removed = suppressedOrder.removeFirst()
            suppressedSet.remove(removed)
        }
    }

    private func promoteDictationReplacementLocked(spokenWrong: String, userRight: String) {
        let key = spokenWrong.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let target = userRight.trimmingCharacters(in: .whitespacesAndNewlines)
        guard key.count >= 3, target.count >= 3 else { return }
        learnedOrder.removeAll { $0 == key }
        learnedOrder.append(key)
        learnedDictationMap[key] = target
        while learnedOrder.count > Self.maxSavedReplacements {
            let oldest = learnedOrder.removeFirst()
            learnedDictationMap.removeValue(forKey: oldest)
        }
    }

    // MARK: Gates & German Phonetic Key

    static func passesPhoneticAndGrammarGates(spokenSpan: String, editedSpan: String) -> Bool {
        let sClean = spokenSpan.trimmingCharacters(in: .whitespacesAndNewlines)
        let eClean = editedSpan.trimmingCharacters(in: .whitespacesAndNewlines)
        guard sClean.count >= 3, eClean.count >= 3 else { return false }

        // Gate 3: Never remap protected core German function/time words ("heute" -> "morgen").
        if !sClean.contains(" "), protectedCoreWords.contains(sClean.lowercased()) {
            return false
        }

        // Compound join/hyphenation ("Open Dictate" -> "OpenDictate", "Pull Request" -> "Pull-Request").
        let sCompact = String(sClean.lowercased().filter { $0.isLetter || $0.isNumber })
        let eCompact = String(eClean.lowercased().filter { $0.isLetter || $0.isNumber })
        if sCompact.count >= 4, sCompact == eCompact {
            return true
        }

        // Gate 2: German phonetic & orthographic similarity check.
        guard abs(sCompact.count - eCompact.count) <= 4 else { return false }
        let pSpoken = germanPhoneticKey(sClean.replacingOccurrences(of: " ", with: ""))
        let pEdited = germanPhoneticKey(eClean.replacingOccurrences(of: " ", with: ""))
        guard !pSpoken.isEmpty, !pEdited.isEmpty else { return false }

        let pDist = levenshtein(pSpoken, pEdited)
        let maxPLen = max(1, max(pSpoken.count, pEdited.count))
        if Double(pDist) / Double(maxPLen) <= maxPhoneticNormDist {
            return true
        }
        return sCompact.count >= 5 && levenshtein(sCompact, eCompact) <= 1
    }

    static func germanPhoneticKey(_ word: String) -> String {
        let s = word.lowercased()
            .replacingOccurrences(of: "sch", with: "S")
            .replacingOccurrences(of: "ph", with: "f")
            .replacingOccurrences(of: "ck", with: "k")
            .replacingOccurrences(of: "tz", with: "z")
            .replacingOccurrences(of: "dt", with: "t")
            .replacingOccurrences(of: "ie", with: "i")
            .replacingOccurrences(of: "ei", with: "ai")
            .replacingOccurrences(of: "äu", with: "eu")
            .replacingOccurrences(of: "ä", with: "e")
            .replacingOccurrences(of: "ö", with: "o")
            .replacingOccurrences(of: "ü", with: "u")
            .replacingOccurrences(of: "ß", with: "s")
            .replacingOccurrences(of: "v", with: "f")
            .replacingOccurrences(of: "c", with: "k")
            .replacingOccurrences(of: "y", with: "i")
            .replacingOccurrences(of: "-", with: "")
        var out = ""
        out.reserveCapacity(s.count)
        var prev: Character?
        for ch in s where ch != prev {
            out.append(ch)
            prev = ch
        }
        return out
    }

    private static func tokenizeWords(_ text: String) -> [String] {
        let chars = Array(text)
        var out: [String] = []
        var i = 0
        while i < chars.count {
            if chars[i].isLetter || chars[i].isNumber {
                let start = i
                i += 1
                while i < chars.count {
                    let c = chars[i]
                    if c.isLetter || c.isNumber {
                        i += 1
                    } else if c == "-" || c == "'" || c == "’",
                        i + 1 < chars.count, chars[i + 1].isLetter || chars[i + 1].isNumber
                    {
                        i += 1
                    } else {
                        break
                    }
                }
                out.append(String(chars[start..<i]))
            } else {
                i += 1
            }
        }
        return out
    }

    private static func levenshtein(_ a: String, _ b: String) -> Int {
        let ac = Array(a)
        let bc = Array(b)
        if ac.isEmpty { return bc.count }
        if bc.isEmpty { return ac.count }
        var prev = Array(0...bc.count)
        var curr = Array(repeating: 0, count: bc.count + 1)
        for i in 1...ac.count {
            curr[0] = i
            let ca = ac[i - 1]
            for j in 1...bc.count {
                let cost = ca == bc[j - 1] ? 0 : 1
                curr[j] = min(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            swap(&prev, &curr)
        }
        return prev[bc.count]
    }
}
