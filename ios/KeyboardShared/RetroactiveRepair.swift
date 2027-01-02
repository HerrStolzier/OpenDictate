import Foundation

/// Retroactive `t-1` word repair on Space:
/// - Caches up to 6 close alternatives when word `t-1` commits on Space.
/// - When word `t` commits on Space within 5 seconds, evaluates whether the forward bigram
///   `(candidate, nextWord)` strongly dominates `(committedWord, nextWord)` (e.g.
///   `"ich kam vom der "` -> `"ich kam von der "` or `"er hat mir den "` vs slip).
/// - Enforces strict host-text suffix equality before modifying the field, and supports
///   immediate 1-tap Backspace undo with session pair-suppression.
@MainActor
final class RetroactiveRepair {
    struct Snapshot: Equatable {
        let prefixBeforeWord: String
        let committedWord: String
        let candidates: [String]
        let timestamp: TimeInterval
    }

    struct UndoUnit: Equatable {
        let wrongWord: String
        let fixedWord: String
        let nextWord: String
        let expectedSuffixAfterRepair: String
        let restoreText: String
        let deleteCountOnUndo: Int
    }

    struct RepairAction: Equatable {
        let deleteChars: Int
        let replacement: String
        let undo: UndoUnit
    }

    var frequency = WordFrequency()
    var bigramRatioThreshold = 12.0

    private static let maxAgeSeconds: TimeInterval = 5.0
    private static let maxSuppressed = 24
    private static let minForwardBigram = 160

    private var lastSnapshot: Snapshot?
    private var liveUndo: UndoUnit?
    private var suppressed: [String] = []

    func clear() {
        lastSnapshot = nil
        liveUndo = nil
    }

    func clearUndo() {
        liveUndo = nil
    }

    func recordCommittedWord(
        prefixBeforeWord: String,
        committedWord: String,
        candidates: [String],
        now: TimeInterval = Date().timeIntervalSince1970
    ) {
        liveUndo = nil
        guard committedWord.count >= 2, committedWord.allSatisfy({ $0.isLetter || $0 == "'" || $0 == "’" }) else {
            lastSnapshot = nil
            return
        }
        var pool: [String] = []
        var seen: Set<String> = [committedWord]
        for cand in candidates where !cand.isEmpty && seen.insert(cand).inserted {
            pool.append(cand)
            if pool.count >= 6 { break }
        }
        lastSnapshot =
            pool.isEmpty
            ? nil
            : Snapshot(
                prefixBeforeWord: prefixBeforeWord,
                committedWord: committedWord,
                candidates: pool,
                timestamp: now)
    }

    /// Evaluates whether committing `nextWord` followed by `trailingSeparator` (typically `" "`)
    /// justifies retroactively repairing `t-1`. `currentTextBeforeCursor` must end with
    /// `"\(snapshot.committedWord) \(nextWord)\(trailingSeparator)"`.
    func evaluate(
        currentTextBeforeCursor: String,
        nextWord: String,
        trailingSeparator: String = " ",
        now: TimeInterval = Date().timeIntervalSince1970
    ) -> RepairAction? {
        guard let snap = lastSnapshot else { return nil }
        lastSnapshot = nil
        guard now - snap.timestamp <= Self.maxAgeSeconds, !frequency.isEmpty else { return nil }
        guard !nextWord.isEmpty, nextWord.contains(where: \.isLetter) else { return nil }

        let expectedTail = "\(snap.committedWord) \(nextWord)\(trailingSeparator)"
        guard currentTextBeforeCursor.hasSuffix(expectedTail) else { return nil }

        let prefix = String(currentTextBeforeCursor.dropLast(expectedTail.count))
        let prevOfPrev = Autocorrect.currentWord(before: prefix.trimmingCharacters(in: .whitespaces))

        let eligible = snap.candidates.filter { cand in
            let pairKey = "\(snap.committedWord.lowercased())\t\(cand.lowercased())"
            return !suppressed.contains(pairKey) && Autocorrect.cost(from: snap.committedWord, to: cand) <= 1.0
        }
        guard !eligible.isEmpty else { return nil }

        var bestCandidate: String?
        var bestGain = 0.0
        for cand in eligible {
            let gain = scoreGain(
                prevOfPrev: prevOfPrev,
                wrong: snap.committedWord,
                candidate: cand,
                nextWord: nextWord)
            if gain > bestGain {
                bestGain = gain
                bestCandidate = cand
            }
        }

        guard let chosen = bestCandidate else { return nil }
        let replacement = "\(chosen) \(nextWord)\(trailingSeparator)"
        let undo = UndoUnit(
            wrongWord: snap.committedWord,
            fixedWord: chosen,
            nextWord: nextWord,
            expectedSuffixAfterRepair: replacement,
            restoreText: expectedTail,
            deleteCountOnUndo: replacement.count)
        liveUndo = undo
        return RepairAction(
            deleteChars: expectedTail.count,
            replacement: replacement,
            undo: undo)
    }

    private func scoreGain(prevOfPrev: String, wrong: String, candidate: String, nextWord: String) -> Double {
        let wrongForward = frequency.pairCount(nextWord, after: wrong)
        let candForward = frequency.pairCount(nextWord, after: candidate)
        guard candForward >= Self.minForwardBigram else { return 0 }

        let wrongBack = prevOfPrev.isEmpty ? 0 : frequency.pairCount(wrong, after: prevOfPrev)
        let candBack = prevOfPrev.isEmpty ? 0 : frequency.pairCount(candidate, after: prevOfPrev)

        let forwardRatio = Double(candForward + 1) / Double(wrongForward + 1)
        let backRatio: Double =
            if !prevOfPrev.isEmpty && (candBack > 0 || wrongBack > 0) {
                Double(candBack + 1) / Double(wrongBack + 1)
            } else {
                1.0
            }

        guard forwardRatio >= bigramRatioThreshold, backRatio >= 0.8 else { return 0 }
        return log10(forwardRatio) + log10(max(1.0, backRatio))
    }

    func consumeUndoIfApplicable(currentTextBeforeCursor: String) -> UndoUnit? {
        guard let undo = liveUndo else { return nil }
        liveUndo = nil
        guard currentTextBeforeCursor.hasSuffix(undo.expectedSuffixAfterRepair) else { return nil }
        let pairKey = "\(undo.wrongWord.lowercased())\t\(undo.fixedWord.lowercased())"
        if !suppressed.contains(pairKey) {
            if suppressed.count >= Self.maxSuppressed { suppressed.removeFirst() }
            suppressed.append(pairKey)
        }
        return undo
    }
}
