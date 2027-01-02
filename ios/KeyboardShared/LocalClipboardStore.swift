import Foundation

/// 100% local, RAM-only, bounded clipboard history for the OpenDictate iOS keyboard.
///
/// Keeps at most `maxItems` (15) recent plain-text clips in volatile memory for at most
/// `ttlSeconds` (60 minutes), skips password/sensitive clips, and NEVER writes clipboard
/// history to disk, App Group files, or logs.
final class LocalClipboardStore: @unchecked Sendable {
    struct ClipEntry: Equatable, Sendable {
        let text: String
        let copiedAt: TimeInterval
    }

    static let maxItems = 15
    static let maxClipChars = 2_000
    static let ttlSeconds: TimeInterval = 60 * 60
    static let recentChipWindowSeconds: TimeInterval = 60

    static let shared = LocalClipboardStore()

    private let clock: @Sendable () -> TimeInterval
    private let lock = NSLock()
    private var entries: [ClipEntry] = []

    init(clock: @escaping @Sendable () -> TimeInterval = { Date().timeIntervalSince1970 }) {
        self.clock = clock
    }

    func record(_ text: String?, isSensitive: Bool = false) {
        guard !isSensitive, let text else { return }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= Self.maxClipChars else { return }
        let now = clock()
        lock.lock()
        defer { lock.unlock() }
        pruneExpiredLocked(now: now)
        entries.removeAll { $0.text == trimmed }
        entries.insert(ClipEntry(text: trimmed, copiedAt: now), at: 0)
        if entries.count > Self.maxItems {
            entries.removeLast(entries.count - Self.maxItems)
        }
    }

    func justCopied() -> ClipEntry? {
        let now = clock()
        lock.lock()
        defer { lock.unlock() }
        pruneExpiredLocked(now: now)
        guard let first = entries.first, now - first.copiedAt <= Self.recentChipWindowSeconds else {
            return nil
        }
        return first
    }

    func listValid() -> [ClipEntry] {
        let now = clock()
        lock.lock()
        defer { lock.unlock() }
        pruneExpiredLocked(now: now)
        return entries
    }

    func remove(_ text: String) {
        lock.lock()
        defer { lock.unlock() }
        entries.removeAll { $0.text == text }
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        entries.removeAll()
    }

    private func pruneExpiredLocked(now: TimeInterval) {
        while let last = entries.last, now - last.copiedAt > Self.ttlSeconds {
            entries.removeLast()
        }
    }
}
