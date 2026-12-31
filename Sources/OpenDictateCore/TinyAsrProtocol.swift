import Foundation

/// A single recognized word token from `tinyasr`, including timestamps and spacing rules.
public struct TinyAsrWord: Equatable, Sendable {
    public let text: String
    public let start: Float
    public let end: Float
    public let join: Bool

    public init(text: String, start: Float = 0, end: Float = 0, join: Bool = false) {
        self.text = text
        self.start = start
        self.end = end
        self.join = join
    }
}

/// Streaming recognition event emitted by `tinyasr_session_push` and `tinyasr_session_finish`.
public enum TinyAsrEvent: Equatable, Sendable {
    case commit([TinyAsrWord])
    case replace([TinyAsrWord])
    case partial(open: [TinyAsrWord], tail: [TinyAsrWord])
    case eou(at: Float, probability: Float)
}

/// Pure, deterministic reducer for `tinyasr` streaming JSON events and file word chunks.
public struct TinyAsrLiveState: Equatable, Sendable {
    public private(set) var committedWords: [TinyAsrWord] = []
    public private(set) var partialWords: [TinyAsrWord] = []
    public private(set) var lastEouProbability: Float?

    public init() {}

    public var committedText: String {
        Self.formatWords(committedWords)
    }

    public var partialText: String {
        Self.formatWords(partialWords)
    }

    public var previewText: String {
        Self.formatWords(committedWords + partialWords)
    }

    public mutating func apply(_ events: [TinyAsrEvent]) {
        for event in events {
            switch event {
            case .commit(let words):
                committedWords.append(contentsOf: words)
                partialWords.removeAll(keepingCapacity: true)
            case .replace(let words):
                committedWords = words
                partialWords.removeAll(keepingCapacity: true)
            case .partial(let open, let tail):
                partialWords = open + tail
            case .eou(_, let probability):
                lastEouProbability = probability
            }
        }
    }

    public mutating func applyEventsJSON(_ json: String) throws {
        let parsed = try Self.parseEvents(json: json)
        apply(parsed)
    }

    public mutating func finish(eventsJSON: String? = nil) throws -> String {
        if let eventsJSON, !eventsJSON.isEmpty {
            try applyEventsJSON(eventsJSON)
        }
        partialWords.removeAll(keepingCapacity: false)
        return committedText
    }

    /// Formats `TinyAsrWord` tokens respecting `join` (no leading space) and line breaks (`\n`, `\n\n`).
    public static func formatWords(_ words: [TinyAsrWord]) -> String {
        var out = ""
        for word in words where !word.text.isEmpty {
            if !out.isEmpty && !word.join && !out.hasSuffix("\n") && !word.text.hasPrefix("\n") {
                out.append(" ")
            }
            out.append(word.text)
        }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public static func parseEvents(json: String) throws -> [TinyAsrEvent] {
        let trimmed = json.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed == "[]" {
            return []
        }
        guard let data = trimmed.data(using: .utf8),
            let array = try JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else {
            throw CocoaError(.coderReadCorrupt)
        }
        var out: [TinyAsrEvent] = []
        out.reserveCapacity(array.count)
        for item in array {
            guard let type = item["type"] as? String else { continue }
            switch type {
            case "commit":
                out.append(.commit(parseWordDictionaries(item["words"])))
            case "replace":
                out.append(.replace(parseWordDictionaries(item["words"])))
            case "partial":
                let open = parseWordDictionaries(item["open"])
                let tail = parseWordDictionaries(item["tail"])
                out.append(.partial(open: open, tail: tail))
            case "eou":
                let at = floatValue(item["at"])
                let prob = floatValue(item["p"])
                out.append(.eou(at: at, probability: prob))
            default:
                break
            }
        }
        return out
    }

    public static func parseFileWords(json: String) throws -> [TinyAsrWord] {
        let trimmed = json.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed == "[]" {
            return []
        }
        guard let data = trimmed.data(using: .utf8),
            let raw = try JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else {
            throw CocoaError(.coderReadCorrupt)
        }
        return parseWordDictionaries(raw)
    }

    private static func parseWordDictionaries(_ raw: Any?) -> [TinyAsrWord] {
        guard let list = raw as? [[String: Any]] else { return [] }
        return list.compactMap { dict in
            guard let text = dict["text"] as? String else { return nil }
            let start = floatValue(dict["start"])
            let end = floatValue(dict["end"])
            let join = (dict["join"] as? Bool) ?? false
            return TinyAsrWord(text: text, start: start, end: end, join: join)
        }
    }

    private static func floatValue(_ any: Any?) -> Float {
        if let num = any as? NSNumber {
            return num.floatValue
        }
        return 0
    }
}

/// Pure audio conditioning and personal-vocabulary context builder for `tinyasr`.
public enum TinyAsrAudioConditioner {
    private static let frameSamples = 800  // 50 ms at 16 kHz
    private static let activeRmsThreshold: Float = 0.003
    private static let quietTriggerDbfs: Float = -26.0
    private static let quietTargetDbfs: Float = -20.0
    private static let maxGentleGain: Float = 8.0

    /// Stateful EMA high-pass DC offset filter for live streaming microphone chunks.
    public struct StreamingDcFilter: Sendable {
        private var ema: Float = 0
        private var initialized = false

        public init() {}

        public mutating func process(_ samples: [Float]) -> [Float] {
            if samples.isEmpty { return [] }
            var out: [Float] = []
            out.reserveCapacity(samples.count)
            for raw in samples {
                let x = raw.isFinite ? raw : 0
                if !initialized {
                    ema = x
                    initialized = true
                } else {
                    ema += 0.001 * (x - ema)
                }
                let centered = min(1.0, max(-1.0, x - ema))
                out.append(centered)
            }
            return out
        }
    }

    /// Removes DC bias and gently lifts very quiet microphones (`< -26 dBFS`) towards `-20 dBFS`
    /// while preserving exact sample length so TinyASR's internal Silero VAD sees natural outer silence.
    public static func prepareBatchPcm16k(_ samples: [Float]) -> [Float] {
        if samples.isEmpty { return [] }
        var sum = 0.0
        var finiteCount = 0
        for sample in samples where sample.isFinite {
            sum += Double(sample)
            finiteCount += 1
        }
        guard finiteCount > 0 else { return [] }
        let mean = Float(sum / Double(finiteCount))
        var out = samples.map { $0.isFinite ? ($0 - mean) : 0 }

        var activeEnergy = 0.0
        var activeSamples = 0
        var peak: Float = 0
        var index = 0
        while index < out.count {
            let end = min(index + frameSamples, out.count)
            var frameEnergy = 0.0
            for k in index..<end {
                let v = out[k]
                frameEnergy += Double(v) * Double(v)
                let absV = abs(v)
                if absV > peak { peak = absV }
            }
            let len = end - index
            let rms = Float((frameEnergy / Double(len)).squareRoot())
            if rms >= activeRmsThreshold {
                activeEnergy += frameEnergy
                activeSamples += len
            }
            index = end
        }
        guard activeSamples > 0, peak > 1e-6 else { return out }
        let speechRms = max(Float((activeEnergy / Double(activeSamples)).squareRoot()), 1e-6)
        let dbfs = 20.0 * log10(speechRms)
        if dbfs < quietTriggerDbfs {
            let desiredDb = min(quietTargetDbfs - dbfs, 18.0)
            let desiredGain = min(pow(10.0, desiredDb / 20.0), maxGentleGain)
            let headroomGain = max(0.98 / peak, 1.0)
            let gain = min(desiredGain, headroomGain)
            if gain > 1.05 {
                for i in out.indices {
                    out[i] = min(0.98, max(-0.98, out[i] * gain))
                }
            }
        }
        return out
    }

    /// Extracts deduplicated target terms from OpenDictate personal vocabulary entries
    /// (mapping `"alt -> Neu"` rules to `"Neu"`) for `tinyasr_*_set_context`.
    public static func contextHint(from vocabulary: [String], maxTerms: Int = 160) -> String {
        if vocabulary.isEmpty || maxTerms <= 0 { return "" }
        var seen = Set<String>()
        var ordered: [String] = []
        for entry in vocabulary {
            let target: String
            if let arrowRange = entry.range(of: "->") {
                target = String(entry[arrowRange.upperBound...])
            } else {
                target = entry
            }
            let clean = target.trimmingCharacters(in: .whitespacesAndNewlines)
            guard clean.count >= 2 else { continue }
            if seen.insert(clean).inserted {
                ordered.append(clean)
                if ordered.count >= maxTerms { break }
            }
        }
        return ordered.joined(separator: ", ")
    }
}
