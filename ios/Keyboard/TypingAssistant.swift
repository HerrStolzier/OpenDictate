import UIKit

/// Suggestions, autocorrection, conversational next-word prediction, swipe decoding,
/// retroactive `t-1` word repair, double-space period, and safe local learning (`LearnedCorrectionsStore`)
/// applied through `UITextDocumentProxy`.
@MainActor
final class TypingAssistant {
    private(set) var engine = Autocorrect()
    private(set) var swipeDecoder = SwipeDecoder()
    private let retroactive = RetroactiveRepair()
    let learnedStore = LearnedCorrectionsStore()

    private(set) var current = Suggestions.none
    /// Optional 4-gate post-dictation confirmation chip ("Merken: <Wort>?").
    private(set) var pendingDictationLearnChip: LearnedCorrectionsStore.PostDictationCandidate?

    private var lastCorrection: (original: String, replacement: String)?
    /// Last swiped word so immediate 1-tap Backspace deletes the whole swiped word, or tapping a chip swaps it.
    private var lastSwipedWord: (word: String, prependedSpace: Bool)?
    /// Timestamp of the last plain Space press, for Double-Space Period (`"  "` -> `". "`).
    private var lastSpaceTimestamp: TimeInterval = 0
    /// The space a tapped suggestion put in, until the next key.
    private var spaceAfterPick = false
    /// Put back by a delete in this showing: not corrected again in this session.
    private var keptInSession: Set<String> = []
    private var hasFullAccessFlag = false

    /// Called on the main actor once the 210k memory-mapped lexicon finishes loading.
    var onFrequencyLoaded: (() -> Void)?

    /// Tippen lernen: on unless turned off in the app, and only with Full Access.
    private(set) var model: TypingModel?
    private let bridge = KeyboardBridge()
    private var pendingTap: (key: String, x: Double, y: Double)?
    private var wordTaps: [(key: Character, x: Double, y: Double)] = []
    private var unsaved = 0
    private var resetsAtLoad = 0

    private static let learnedKey = "autocorrect.learned"
    private static let learnedLimit = 1000
    private static let doubleSpaceWindow: TimeInterval = 0.95

    init() {
        engine.ownWords = Set(UserDefaults.standard.stringArray(forKey: Self.learnedKey) ?? [])
        if !UITextChecker.availableLanguages.contains(engine.language),
            let german = UITextChecker.availableLanguages.first(where: { $0.hasPrefix("de") })
        {
            engine.language = german
        }
        _ = engine.checker.completions(for: "ab", language: engine.language)
        Task.detached(priority: .userInitiated) { [weak self] in
            let frequency = WordFrequency.shared
            await self?.use(frequency)
        }
    }

    private func use(_ frequency: WordFrequency) {
        engine.frequency = frequency
        swipeDecoder.frequency = frequency
        retroactive.frequency = frequency
        onFrequencyLoaded?()
    }

    /// Contacts' names and text replacements from iOS Settings.
    func load(_ lexicon: UILexicon) {
        for entry in lexicon.entries {
            if entry.userInput == entry.documentText {
                engine.ownWords.insert(entry.documentText)
            } else {
                engine.shortcuts[entry.userInput] = entry.documentText
            }
        }
    }

    /// Reads switches, personal vocabulary, learned tap centers, and suppressed pairs on keyboard appear.
    func loadModel(hasFullAccess: Bool) {
        hasFullAccessFlag = hasFullAccess
        model = hasFullAccess && bridge.learnsTyping ? bridge.typingModel : nil
        resetsAtLoad = bridge.typingResets
        pendingTap = nil
        unsaved = 0

        if hasFullAccess {
            let vocab = KeyboardPersonalVocabulary.parse(bridge.personalVocabulary)
            for word in vocab.ownWords {
                engine.ownWords.insert(word)
            }
            for (src, dst) in vocab.shortcuts {
                engine.shortcuts[src] = dst
            }
            if bridge.learnsTyping {
                learnedStore.loadSuppressedPairs(bridge.suppressedPairsTSV)
                learnedStore.loadDictationReplacements(bridge.dictationReplacementsTSV)
                for (src, dst) in learnedStore.learnedReplacementsSnapshot() where !src.contains(" ") {
                    engine.shortcuts[src] = dst
                }
            } else {
                learnedStore.clearAll()
            }
            engine.suppressedPairs = learnedStore.suppressedPairsSnapshot()
        }
    }

    /// Saves learned tap centers and pair-suppressions when the keyboard hides.
    func saveModel() {
        if hasFullAccessFlag, bridge.learnsTyping, bridge.typingResets == resetsAtLoad {
            bridge.suppressedPairsTSV = learnedStore.serializeSuppressedPairs()
            bridge.dictationReplacementsTSV = learnedStore.serializeDictationReplacements()
        }
        guard model != nil else { return }
        guard bridge.learnsTyping, bridge.typingResets == resetsAtLoad else {
            model = nil
            pendingTap = nil
            return
        }
        guard unsaved > 0, let model else { return }
        bridge.typingModel = model
        unsaved = 0
    }

    func tapped(key: String, x: Double, y: Double) {
        lastSwipedWord = nil
        lastSpaceTimestamp = 0
        retroactive.clearUndo()
        guard model != nil else { return }
        commitPendingTap()
        pendingTap = (key, x, y)
        if let letter = key.lowercased().first, key.count == 1, letter.isLetter {
            wordTaps.append((letter, x, y))
        }
    }

    private func commitPendingTap() {
        guard let tap = pendingTap else { return }
        pendingTap = nil
        model?.record(key: tap.key, x: tap.x, y: tap.y)
        unsaved += 1
        if unsaved >= 20 { saveModel() }
    }

    func keptLastTap() {
        guard model != nil else { return }
        commitPendingTap()
    }

    private func slips(for word: String) -> [Set<Character>] {
        guard let model, wordTaps.count == word.count else { return [] }
        return wordTaps.map { tap in
            Set(
                Autocorrect.neighbours(of: tap.key).filter { other in
                    guard model.shift(for: String(other)) != nil,
                        let offset = Autocorrect.keyOffset(from: tap.key, to: other)
                    else { return false }
                    let towardsOther = model.distance(fromKey: String(other), x: tap.x - offset.x, y: tap.y - offset.y)
                    return towardsOther < model.distance(fromKey: String(tap.key), x: tap.x, y: tap.y) + 0.5
                })
        }
    }

    // MARK: Dictation Learning Hooks

    func recordDictatedInsertion(prefixBefore: String, dictatedText: String, in proxy: UITextDocumentProxy) {
        guard hasFullAccessFlag, bridge.learnsTyping, Self.correctsIn(proxy), !Self.isSensitive(proxy) else {
            return
        }
        pendingDictationLearnChip = nil
        learnedStore.recordFreshDictation(prefixBeforeInsert: prefixBefore, dictatedText: dictatedText)
    }

    func confirmPendingDictationLearn() {
        guard let chip = pendingDictationLearnChip else { return }
        pendingDictationLearnChip = nil
        learnedStore.confirmDictationReplacement(spokenWrong: chip.spokenWrong, userRight: chip.userRight)
        if !chip.userRight.contains(" ") {
            learn(chip.userRight)
            if !chip.spokenWrong.contains(" ") {
                engine.shortcuts[chip.spokenWrong.lowercased()] = chip.userRight
            }
        }
        if hasFullAccessFlag, bridge.learnsTyping {
            bridge.dictationReplacementsTSV = learnedStore.serializeDictationReplacements()
        }
    }

    // MARK: Suggestions & Next-Word Predictions

    @discardableResult
    func refresh(_ proxy: UITextDocumentProxy) -> Suggestions {
        let before = proxy.documentContextBeforeInput ?? ""
        if hasFullAccessFlag, bridge.learnsTyping, Self.correctsIn(proxy), !Self.isSensitive(proxy),
            let editCand = learnedStore.evaluatePostDictationEdit(currentTextBeforeCursor: before)
        {
            if editCand.autoPromoted {
                bridge.dictationReplacementsTSV = learnedStore.serializeDictationReplacements()
                pendingDictationLearnChip = nil
            } else {
                pendingDictationLearnChip = editCand
            }
        }

        // Keep swipe alternatives visible right after a swipe until the next edit.
        if let swiped = lastSwipedWord, before.hasSuffix(swiped.word), current.typed == swiped.word {
            return current
        }

        let word = Autocorrect.currentWord(before: before)
        if word.isEmpty {
            wordTaps = []
            // Offer 3 conversational next-word chips right after a completed word + Space.
            if Self.correctsIn(proxy), before.hasSuffix(" "), Autocorrect.previousWord(before: before) != nil {
                let next = engine.nextWordSuggestions(before: before, maxResults: 3)
                if !next.isEmpty {
                    let s = Suggestions(
                        typed: next[0],
                        best: next.count > 1 ? next[1] : nil,
                        second: next.count > 2 ? next[2] : nil,
                        replacesOnSpace: false,
                        isNextWordPrediction: true)
                    current = s
                    return s
                }
            }
            current = .none
            return .none
        }

        var suggestions = engine.suggestions(
            for: word,
            slips: slips(for: word),
            previous: Autocorrect.previousWord(before: before),
            twoWordsBack: Autocorrect.twoWordsBefore(before: before))
        if keptInSession.contains(word) || !Self.correctsIn(proxy) {
            suggestions.replacesOnSpace = false
        }
        current = suggestions
        return suggestions
    }

    // MARK: Space, Double-Space Period & Retroactive `t-1` Repair

    func space(_ proxy: UITextDocumentProxy) {
        let now = Date().timeIntervalSince1970
        let before = proxy.documentContextBeforeInput ?? ""

        // Double-space period ("Hallo  " -> "Hallo. ") when enabled and pressed within 0.35 s.
        if bridge.doubleSpacePeriod,
            now - lastSpaceTimestamp <= Self.doubleSpaceWindow,
            lastCorrection == nil,
            proxy.selectedText?.isEmpty ?? true,
            before.count >= 2,
            before.hasSuffix(" ")
        {
            let withoutSpace = before.dropLast()
            if let prevChar = withoutSpace.last, prevChar.isLetter || prevChar.isNumber {
                proxy.deleteBackward()
                proxy.insertText(". ")
                lastSpaceTimestamp = 0
                spaceAfterPick = false
                lastSwipedWord = nil
                retroactive.clear()
                return
            }
        }

        spaceAfterPick = false
        lastSwipedWord = nil
        keptLastTap()
        let suggestions = refresh(proxy)
        lastCorrection = nil

        let typedWord = Autocorrect.currentWord(before: before)
        let prefixBeforeWord = String(before.dropLast(typedWord.count))
        var committedWord = typedWord

        if !suggestions.isNextWordPrediction, suggestions.replacesOnSpace, let best = suggestions.best {
            replaceWord(suggestions.typed, with: best, in: proxy)
            lastCorrection = (suggestions.typed, best)
            committedWord = best
        }
        proxy.insertText(" ")
        lastSpaceTimestamp = now

        // Retroactive `t-1` repair ("ich kam vom der " -> "ich kam von der ").
        if Self.correctsIn(proxy), !committedWord.isEmpty {
            let afterSpace = proxy.documentContextBeforeInput ?? (prefixBeforeWord + committedWord + " ")
            if let repair = retroactive.evaluate(
                currentTextBeforeCursor: afterSpace,
                nextWord: committedWord,
                trailingSeparator: " ",
                now: now)
            {
                for _ in 0..<repair.deleteChars { proxy.deleteBackward() }
                proxy.insertText(repair.replacement)
                lastCorrection = nil
            } else {
                retroactive.recordCommittedWord(
                    prefixBeforeWord: prefixBeforeWord,
                    committedWord: committedWord,
                    candidates: suggestions.candidatesForRetroactive,
                    now: now)
            }
        } else {
            retroactive.clear()
        }
    }

    // MARK: Delete, Retroactive Undo, Swipe Delete & Pair-Suppression

    func deleteBackward(_ proxy: UITextDocumentProxy) {
        spaceAfterPick = false
        lastSpaceTimestamp = 0
        pendingTap = nil
        pendingDictationLearnChip = nil
        if !wordTaps.isEmpty { wordTaps.removeLast() }

        let before = proxy.documentContextBeforeInput ?? ""
        let noSelection = proxy.selectedText?.isEmpty ?? true

        // 1. Immediate 1-tap undo of a retroactive `t-1` word repair.
        if noSelection, let undo = retroactive.consumeUndoIfApplicable(currentTextBeforeCursor: before) {
            for _ in 0..<undo.deleteCountOnUndo { proxy.deleteBackward() }
            proxy.insertText(undo.restoreText)
            _ = learnedStore.recordAutocorrectUndo(originalTyped: undo.wrongWord, unwantedReplacement: undo.fixedWord)
            engine.suppressedPairs = learnedStore.suppressedPairsSnapshot()
            lastCorrection = nil
            lastSwipedWord = nil
            return
        }

        // 2. Immediate 1-tap delete of a just-swiped word.
        if noSelection, let swiped = lastSwipedWord {
            let expected = (swiped.prependedSpace ? " " : "") + swiped.word
            if before.hasSuffix(expected) {
                for _ in 0..<expected.count { proxy.deleteBackward() }
                lastSwipedWord = nil
                current = .none
                return
            }
            lastSwipedWord = nil
        }

        // 3. Immediate 1-tap undo of a Space autocorrection + pair-suppression (`X !-> Y`).
        if let correction = lastCorrection, noSelection,
            before.hasSuffix(correction.replacement + " ")
        {
            for _ in 0..<(correction.replacement.count + 1) { proxy.deleteBackward() }
            proxy.insertText(correction.original)
            keptInSession.insert(correction.original)
            let shouldPromote = learnedStore.recordAutocorrectUndo(
                originalTyped: correction.original,
                unwantedReplacement: correction.replacement)
            engine.suppressedPairs = learnedStore.suppressedPairsSnapshot()
            if hasFullAccessFlag, bridge.learnsTyping {
                bridge.suppressedPairsTSV = learnedStore.serializeSuppressedPairs()
            }
            if shouldPromote {
                learn(correction.original)
            }
        } else {
            proxy.deleteBackward()
        }
        lastCorrection = nil
    }

    // MARK: Suggestion / Next-Word / Swipe Alternative Pick

    func pick(_ word: String, in proxy: UITextDocumentProxy) {
        let before = proxy.documentContextBeforeInput ?? ""
        lastCorrection = nil
        lastSpaceTimestamp = 0
        retroactive.clearUndo()

        // Tapping an alternative chip right after a swipe replaces the swiped word cleanly.
        if let swiped = lastSwipedWord, before.hasSuffix(swiped.word) {
            lastSwipedWord = nil
            if word != swiped.word {
                replaceWord(swiped.word, with: word, in: proxy)
            }
            proxy.insertText(" ")
            spaceAfterPick = true
            return
        }

        // Tapping a next-word prediction chip when currentWord is empty inserts `word + " "`.
        let typed = Autocorrect.currentWord(before: before)
        if typed.isEmpty {
            if !before.isEmpty, !before.hasSuffix(" "), !before.hasSuffix("\n") {
                proxy.insertText(" ")
            }
            proxy.insertText(word + " ")
            spaceAfterPick = true
            return
        }

        if word != typed {
            replaceWord(typed, with: word, in: proxy)
        } else {
            learn(word)
        }
        proxy.insertText(" ")
        spaceAfterPick = true
    }

    // MARK: Swipe Decoding

    @discardableResult
    func commitSwipe(
        points: [SwipeDecoder.TracePoint],
        isShifted: Bool,
        in proxy: UITextDocumentProxy
    ) -> Bool {
        guard bridge.swipeTypingEnabled else { return false }
        let before = proxy.documentContextBeforeInput ?? ""
        // Finish any partially typed word context cleanly before decoding.
        let prev =
            Autocorrect.currentWord(before: before).isEmpty
            ? Autocorrect.previousWord(before: before)
            : Autocorrect.currentWord(before: before)

        let rawCandidates = swipeDecoder.decode(
            points: points,
            previousWord: prev,
            maxResults: 3,
            ownWords: engine.ownWords)
        guard !rawCandidates.isEmpty else { return false }

        let candidates = rawCandidates.map { cand -> String in
            guard isShifted, let first = cand.first, first.isLowercase else { return cand }
            return first.uppercased() + cand.dropFirst()
        }
        let top = candidates[0]
        let needsLeadingSpace =
            if let last = before.last {
                last.isLetter || last.isNumber || ",.;:!?)]}".contains(last)
            } else {
                false
            }
        if needsLeadingSpace {
            proxy.insertText(" ")
        }
        proxy.insertText(top)

        lastCorrection = nil
        lastSpaceTimestamp = 0
        spaceAfterPick = false
        wordTaps = []
        lastSwipedWord = (word: top, prependedSpace: needsLeadingSpace)
        current = Suggestions(
            typed: top,
            best: candidates.count > 1 ? candidates[1] : nil,
            second: candidates.count > 2 ? candidates[2] : nil,
            replacesOnSpace: false)
        return true
    }

    private static let attachedMarks: Set<String> = [".", ",", "?", "!", ":", ";"]

    func attach(_ mark: String, in proxy: UITextDocumentProxy) -> Bool {
        if let swiped = lastSwipedWord, Self.attachedMarks.contains(mark),
            proxy.selectedText?.isEmpty ?? true,
            proxy.documentContextBeforeInput?.hasSuffix(swiped.word) == true
        {
            lastSwipedWord = nil
            typedOther()
            proxy.insertText(mark + " ")
            return true
        }
        defer { typedOther() }
        guard spaceAfterPick, Self.attachedMarks.contains(mark), proxy.selectedText?.isEmpty ?? true,
            proxy.documentContextBeforeInput?.hasSuffix(" ") == true
        else { return false }
        proxy.deleteBackward()
        proxy.insertText(mark + " ")
        return true
    }

    func typedOther() {
        lastCorrection = nil
        lastSwipedWord = nil
        lastSpaceTimestamp = 0
        spaceAfterPick = false
        retroactive.clearUndo()
    }

    private func replaceWord(_ typed: String, with replacement: String, in proxy: UITextDocumentProxy) {
        for _ in 0..<typed.count { proxy.deleteBackward() }
        proxy.insertText(replacement)
    }

    private func learn(_ word: String) {
        keptInSession.insert(word)
        guard !engine.ownWords.contains(word) else { return }
        engine.ownWords.insert(word)
        var list = UserDefaults.standard.stringArray(forKey: Self.learnedKey) ?? []
        list.append(word)
        UserDefaults.standard.set(Array(list.suffix(Self.learnedLimit)), forKey: Self.learnedKey)
    }

    static func isSensitive(_ proxy: UITextDocumentProxy) -> Bool {
        if proxy.isSecureTextEntry == true { return true }
        if let contentType = proxy.textContentType,
            [.password, .newPassword, .oneTimeCode].contains(contentType)
        {
            return true
        }
        return false
    }

    private static func correctsIn(_ proxy: UITextDocumentProxy) -> Bool {
        if isSensitive(proxy) { return false }
        if proxy.autocorrectionType == .no { return false }
        switch proxy.keyboardType {
        case .URL, .emailAddress, .numberPad, .phonePad, .decimalPad: return false
        default: return true
        }
    }
}
