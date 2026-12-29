import Foundation
import OpenDictateCore

/// Buffers live 16 kHz mono samples while recording, cuts chunks on natural
/// speech pauses, and transcribes completed chunks in the background on Parakeet.
///
/// The rolling sample buffer drops samples once they are dispatched, keeping RAM
/// bounded (~1 MB max) even for 90-second dictations, while the full original
/// AAC file keeps recording untouched for the 5-newest / 24h recovery store.
final class LiveChunkSession: @unchecked Sendable {
    private let lock = NSLock()
    private var planner: StreamingChunkPlanner
    private var rollingSamples: [Float] = []
    private var bufferOriginSample: Int = 0
    private var dispatchedDuringRecording: Int = 0
    private var pendingEnqueues: [Task<Void, Never>] = []
    private var finished = false
    private let coordinator: ChunkedDictationCoordinator

    init(
        config: StreamingChunkConfig = StreamingChunkConfig(),
        transcribe: @escaping ChunkedDictationCoordinator.TranscribeChunk = { samples in
            try await ParakeetTranscriber.transcribe(samples: samples)
        }
    ) {
        self.planner = StreamingChunkPlanner(config: config)
        self.coordinator = ChunkedDictationCoordinator(transcribe: transcribe)
    }

    /// Called on the audio thread for each captured 16 kHz mono frame block.
    func feed(samples16k: [Float], db: Float) {
        guard !samples16k.isEmpty else { return }
        let chunkToRun: [Float]? = lock.withLock {
            guard !finished else { return nil }
            rollingSamples.append(contentsOf: samples16k)
            let sealed = planner.append(sampleCount: samples16k.count, db: db)
            let extracted = sealed.flatMap { extractLocked(span: $0) }
            trimRetainedLocked()
            if extracted != nil {
                dispatchedDuringRecording += 1
            }
            return extracted
        }
        if let chunkToRun, !chunkToRun.isEmpty {
            let coordinator = self.coordinator
            let task = Task { await coordinator.enqueue(samples: chunkToRun) }
            lock.withLock {
                pendingEnqueues.append(task)
            }
        }
    }

    /// Finishes the live session after recording stops.
    ///
    /// Returns `nil` if no background chunk was dispatched (short dictations use
    /// the standard full-file path) or if any chunk failed, so the caller falls
    /// back transparently to the full saved recording.
    func finish() async -> ChunkedDictationResult? {
        let state: (hadLiveChunks: Bool, finalSamples: [Float]?, enqueues: [Task<Void, Never>]) = lock.withLock {
            guard !finished else { return (false, nil, []) }
            finished = true
            let hadLive = dispatchedDuringRecording > 0
            let tail = hadLive ? planner.finish().flatMap { extractLocked(span: $0) } : nil
            let tasks = pendingEnqueues
            pendingEnqueues.removeAll(keepingCapacity: false)
            rollingSamples.removeAll(keepingCapacity: false)
            return (hadLive, tail, tasks)
        }
        for task in state.enqueues {
            await task.value
        }
        guard state.hadLiveChunks else {
            await coordinator.cancel()
            return nil
        }
        return await coordinator.finish(finalSamples: state.finalSamples)
    }

    func cancel() {
        let tasks: [Task<Void, Never>] = lock.withLock {
            finished = true
            let current = pendingEnqueues
            pendingEnqueues.removeAll(keepingCapacity: false)
            rollingSamples.removeAll(keepingCapacity: false)
            return current
        }
        for task in tasks {
            task.cancel()
        }
        let coordinator = self.coordinator
        Task { await coordinator.cancel() }
    }

    private func extractLocked(span: AudioChunkSpan) -> [Float]? {
        let localStart = max(0, span.startSample - bufferOriginSample)
        let localEnd = min(rollingSamples.count, span.endSample - bufferOriginSample)
        guard localEnd > localStart else { return nil }
        return Array(rollingSamples[localStart..<localEnd])
    }

    private func trimRetainedLocked() {
        let dropCount = planner.retainedStartSample - bufferOriginSample
        guard dropCount > 0 else { return }
        let clamped = min(dropCount, rollingSamples.count)
        rollingSamples.removeFirst(clamped)
        bufferOriginSample += clamped
    }
}
