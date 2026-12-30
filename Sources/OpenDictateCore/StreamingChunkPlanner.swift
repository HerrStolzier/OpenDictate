import Foundation

/// Tuning parameters for live pause-based chunking during dictation.
///
/// The defaults keep every chunk inside Parakeet's 15-second Neural Engine
/// window while waiting for natural pauses between clauses or sentences.
public struct StreamingChunkConfig: Equatable, Sendable {
    public let sampleRate: Int
    public let silenceThresholdDb: Float
    public let minChunkDuration: TimeInterval
    public let pauseSilenceDuration: TimeInterval
    public let maxChunkDuration: TimeInterval
    public let tailPadding: TimeInterval
    public let minFinalChunkDuration: TimeInterval

    public init(
        sampleRate: Int = 16_000,
        silenceThresholdDb: Float = -42,
        minChunkDuration: TimeInterval = 3.0,
        pauseSilenceDuration: TimeInterval = 0.55,
        maxChunkDuration: TimeInterval = 14.5,
        tailPadding: TimeInterval = 0.15,
        minFinalChunkDuration: TimeInterval = 0.35
    ) {
        self.sampleRate = max(1, sampleRate)
        self.silenceThresholdDb = silenceThresholdDb
        self.minChunkDuration = max(0.5, minChunkDuration)
        self.pauseSilenceDuration = max(0.1, pauseSilenceDuration)
        self.maxChunkDuration = max(self.minChunkDuration, maxChunkDuration)
        self.tailPadding = max(0, tailPadding)
        self.minFinalChunkDuration = max(0.05, minFinalChunkDuration)
    }

    public var minChunkSamples: Int { Int((minChunkDuration * Double(sampleRate)).rounded()) }
    public var pauseSilenceSamples: Int { Int((pauseSilenceDuration * Double(sampleRate)).rounded()) }
    public var maxChunkSamples: Int { Int((maxChunkDuration * Double(sampleRate)).rounded()) }
    public var tailPaddingSamples: Int { Int((tailPadding * Double(sampleRate)).rounded()) }
    public var minFinalChunkSamples: Int { Int((minFinalChunkDuration * Double(sampleRate)).rounded()) }
}

/// A half-open sample span `[startSample, endSample)` sealed for background transcription.
public struct AudioChunkSpan: Equatable, Sendable {
    public let index: Int
    public let startSample: Int
    public let endSample: Int

    public init(index: Int, startSample: Int, endSample: Int) {
        self.index = index
        self.startSample = startSample
        self.endSample = endSample
    }

    public var sampleCount: Int { max(0, endSample - startSample) }

    public func duration(sampleRate: Int) -> TimeInterval {
        guard sampleRate > 0 else { return 0 }
        return Double(sampleCount) / Double(sampleRate)
    }
}

/// Incrementally segments incoming audio into speech chunks on natural pauses,
/// with a hard maximum length so long continuous speech never overflows a
/// model's optimal window.
public struct StreamingChunkPlanner: Sendable {
    public let config: StreamingChunkConfig

    public private(set) var totalSamples: Int = 0
    public private(set) var emittedChunkCount: Int = 0
    private var chunkStartSample: Int = 0
    private var chunkHasSpeech: Bool = false
    private var silenceSamplesSinceSpeech: Int = 0
    private var lastSpeechSample: Int = 0

    public init(config: StreamingChunkConfig = StreamingChunkConfig()) {
        self.config = config
    }

    /// Earliest sample index still needed by the planner; callers may drop older
    /// samples from their rolling buffer to keep RAM bounded.
    public var retainedStartSample: Int { chunkStartSample }

    /// Feeds one analyzed audio window and returns a completed chunk when a
    /// natural pause or the maximum chunk length is reached.
    public mutating func append(sampleCount: Int, db: Float) -> AudioChunkSpan? {
        guard sampleCount > 0 else { return nil }
        let frameStart = totalSamples
        totalSamples += sampleCount

        if db >= config.silenceThresholdDb {
            if !chunkHasSpeech {
                let leadIn = min(frameStart - chunkStartSample, config.tailPaddingSamples)
                chunkStartSample = max(chunkStartSample, frameStart - leadIn)
                chunkHasSpeech = true
            }
            silenceSamplesSinceSpeech = 0
            lastSpeechSample = totalSamples
        } else if chunkHasSpeech {
            silenceSamplesSinceSpeech += sampleCount
        } else {
            // Trim stale leading/inter-chunk silence while retaining a short lead-in.
            let targetStart = totalSamples - config.tailPaddingSamples
            if targetStart > chunkStartSample {
                chunkStartSample = targetStart
            }
            return nil
        }

        let currentSpanSamples = totalSamples - chunkStartSample

        if currentSpanSamples >= config.minChunkSamples && silenceSamplesSinceSpeech >= config.pauseSilenceSamples {
            let cut = min(totalSamples, lastSpeechSample + config.tailPaddingSamples)
            return sealChunk(upTo: cut)
        }

        if currentSpanSamples >= config.maxChunkSamples {
            return sealChunk(upTo: totalSamples)
        }

        return nil
    }

    /// Flushes any remaining speech tail when recording stops.
    public mutating func finish() -> AudioChunkSpan? {
        guard chunkHasSpeech else {
            chunkStartSample = totalSamples
            return nil
        }
        let end = min(totalSamples, lastSpeechSample + config.tailPaddingSamples)
        let length = end - chunkStartSample
        guard length >= config.minFinalChunkSamples || emittedChunkCount == 0 else {
            chunkHasSpeech = false
            chunkStartSample = totalSamples
            silenceSamplesSinceSpeech = 0
            return nil
        }
        return sealChunk(upTo: end)
    }

    private mutating func sealChunk(upTo cut: Int) -> AudioChunkSpan? {
        guard cut > chunkStartSample else {
            chunkHasSpeech = false
            silenceSamplesSinceSpeech = 0
            chunkStartSample = totalSamples
            return nil
        }
        let span = AudioChunkSpan(index: emittedChunkCount, startSample: chunkStartSample, endSample: cut)
        emittedChunkCount += 1
        chunkStartSample = cut
        chunkHasSpeech = false
        silenceSamplesSinceSpeech = 0
        return span
    }
}

/// Joins chunk transcripts in order without rewriting user speech.
public enum ChunkedTranscriptAssembler {
    private static let terminalPunctuation: Set<Character> = [".", "!", "?", ":", ";"]

    public static func join(_ chunks: [String]) -> String {
        var combinedWords: [Substring] = []
        var endedWithTerminalPunctuation = false

        for raw in chunks {
            let clean = TranscriptText.sanitize(raw)
            guard !clean.isEmpty else { continue }
            let words = clean.split(whereSeparator: \.isWhitespace)
            guard !words.isEmpty else { continue }

            var dropPrefix = 0
            if !combinedWords.isEmpty && !endedWithTerminalPunctuation {
                // Only collapse an accidental 1- or 2-word repeat right across a
                // chunk boundary; never alter words after terminal punctuation.
                for overlap in stride(from: min(2, min(combinedWords.count, words.count)), through: 1, by: -1) {
                    let tail = combinedWords.suffix(overlap).map(normalizedWord)
                    let head = words.prefix(overlap).map(normalizedWord)
                    if tail == head && tail.allSatisfy({ !$0.isEmpty }) {
                        dropPrefix = overlap
                        break
                    }
                }
            }

            combinedWords.append(contentsOf: words.dropFirst(dropPrefix))
            if let lastChar = combinedWords.last?.last {
                endedWithTerminalPunctuation = terminalPunctuation.contains(lastChar)
            }
        }

        return TranscriptText.sanitize(combinedWords.joined(separator: " "))
    }

    private static func normalizedWord(_ word: Substring) -> String {
        let stripped = word.trimmingCharacters(in: CharacterSet.alphanumerics.inverted)
        return stripped.lowercased()
    }
}

/// Outcome of a completed background chunked transcription session.
public struct ChunkedDictationResult: Equatable, Sendable {
    public let text: String
    public let chunkCount: Int

    public init(text: String, chunkCount: Int) {
        self.text = text
        self.chunkCount = chunkCount
    }
}

/// Runs sealed audio chunks sequentially in the background while recording continues.
///
/// Any chunk error or cancellation causes `finish` to return `nil`, signaling the
/// caller to fall back cleanly to transcribing the intact full recording on disk.
public actor ChunkedDictationCoordinator {
    public typealias TranscribeChunk = @Sendable ([Float]) async throws -> String

    private let transcribe: TranscribeChunk
    private var tailTask: Task<Void, Never>?
    private var completedChunks: [String] = []
    private var enqueuedCount: Int = 0
    private var hadFailure: Bool = false
    private var isCancelled: Bool = false

    public init(transcribe: @escaping TranscribeChunk) {
        self.transcribe = transcribe
    }

    public var scheduledChunkCount: Int { enqueuedCount }

    public func enqueue(samples: [Float]) {
        guard !samples.isEmpty, !hadFailure, !isCancelled else { return }
        enqueuedCount += 1
        let previous = tailTask
        let transcribe = self.transcribe
        tailTask = Task {
            await previous?.value
            guard !Task.isCancelled else { return }
            guard self.canRunNext() else { return }
            do {
                let text = try await transcribe(samples)
                self.recordSuccess(text)
            } catch {
                self.recordFailure()
            }
        }
    }

    /// Waits for all queued chunks (plus an optional final tail) and joins their
    /// transcripts. Returns `nil` if no chunks ran, if cancelled, or if any chunk
    /// failed — so the caller transparently falls back to the full recording.
    public func finish(finalSamples: [Float]? = nil) async -> ChunkedDictationResult? {
        if let finalSamples, !finalSamples.isEmpty {
            enqueue(samples: finalSamples)
        }
        await tailTask?.value
        guard !isCancelled, !hadFailure, enqueuedCount > 0 else {
            return nil
        }
        let joined = ChunkedTranscriptAssembler.join(completedChunks)
        return ChunkedDictationResult(text: joined, chunkCount: enqueuedCount)
    }

    public func cancel() {
        isCancelled = true
        tailTask?.cancel()
    }

    private func canRunNext() -> Bool {
        !hadFailure && !isCancelled
    }

    private func recordSuccess(_ text: String) {
        guard !isCancelled else { return }
        completedChunks.append(text)
    }

    private func recordFailure() {
        hadFailure = true
    }
}

/// Pure mono float PCM resampler to 16 kHz (box anti-alias filter when
/// downsampling, linear interpolation when upsampling).
public enum PCMResampler {
    public static func resampleTo16k(mono: [Float], sourceSampleRate: Double) -> [Float] {
        guard !mono.isEmpty, sourceSampleRate > 0 else { return [] }
        let targetRate = 16_000.0
        if abs(sourceSampleRate - targetRate) < 1.0 {
            return mono
        }
        let ratio = sourceSampleRate / targetRate
        let outLength = max(1, Int((Double(mono.count) / ratio).rounded()))
        var out: [Float] = []
        out.reserveCapacity(outLength)

        if ratio >= 1.5 {
            let half = ratio * 0.5
            for idx in 0..<outLength {
                let center = (Double(idx) + 0.5) * ratio
                let start = max(0, Int(floor(center - half)))
                let end = min(mono.count, Int(ceil(center + half)))
                if end > start {
                    var sum: Float = 0
                    for pos in start..<end {
                        sum += mono[pos]
                    }
                    out.append(sum / Float(end - start))
                } else {
                    let clamped = min(mono.count - 1, max(0, Int(center)))
                    out.append(mono[clamped])
                }
            }
        } else {
            for idx in 0..<outLength {
                let pos = Double(idx) * ratio
                let base = min(mono.count - 1, max(0, Int(floor(pos))))
                let next = min(mono.count - 1, base + 1)
                let frac = Float(pos - Double(base))
                out.append(mono[base] + (mono[next] - mono[base]) * frac)
            }
        }
        return out
    }
}
