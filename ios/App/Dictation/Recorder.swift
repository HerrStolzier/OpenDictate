@preconcurrency import AVFoundation
import Foundation
import OpenDictateCore
import UIKit

/// The microphone, recorded as AAC in an `.m4a` file with the Mac's settings.
/// The `audio` background mode keeps it running while another app is in front.
/// When `onPCM16k` is attached (for live TinyASR streaming), `AVAudioEngine`
/// writes the `.m4a` file while forwarding 16 kHz mono float chunks in order.
@MainActor
final class Recorder: NSObject, AVAudioRecorderDelegate {
    struct Recording {
        let url: URL
        let duration: TimeInterval
    }

    private var recorder: AVAudioRecorder?
    private var liveEngine: AVAudioEngine?
    private var liveSink: LiveRecorderSink?
    private var liveURL: URL?
    private var limitTimer: Timer?
    private var startedAt: Date?
    private var limit: TimeInterval = 0
    /// The limit, an interruption or an encoder error ended the recording.
    var onUnexpectedStop: (() -> Void)?

    static var permission: AVAudioApplication.recordPermission { AVAudioApplication.shared.recordPermission }

    static func requestPermission() async -> Bool { await AVAudioApplication.requestRecordPermission() }

    func start(
        into url: URL,
        limit: TimeInterval,
        onPCM16k: (@Sendable ([Float]) -> Void)? = nil
    ) throws {
        switch Self.permission {
        case .granted: break
        case .denied: throw DictationFailure.microphoneDenied
        default: throw DictationFailure.microphoneNotAsked
        }
        let session = AVAudioSession.sharedInstance()
        let inBackground = UIApplication.shared.applicationState == .background
        do {
            if inBackground {
                // A session that interrupts the app in front may not start
                // from the background; ducking mixes with it instead.
                try session.setCategory(.playAndRecord, mode: .default, options: [.duckOthers])
            } else {
                try session.setCategory(.record, mode: .default)
            }
        } catch {
            throw DictationFailure.recordingFailed("category \((error as NSError).code)")
        }
        do {
            try session.setActive(true)
        } catch {
            throw DictationFailure.recordingFailed("\(inBackground ? "background" : "app") \((error as NSError).code)")
        }
        if let onPCM16k {
            try startLiveEngine(into: url, limit: limit, onPCM16k: onPCM16k)
            return
        }
        let settings: [String: Any] = [
            AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
            AVSampleRateKey: 24_000.0,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 48_000,
            AVEncoderAudioQualityKey: AVAudioQuality.medium.rawValue
        ]
        let recorder: AVAudioRecorder
        do {
            recorder = try AVAudioRecorder(url: url, settings: settings)
        } catch {
            Self.releaseSession()
            throw DictationFailure.recordingFailed("recorder \((error as NSError).code)")
        }
        recorder.delegate = self
        guard recorder.record(forDuration: limit) else {
            Self.releaseSession()
            try? FileManager.default.removeItem(at: url)
            throw DictationFailure.recordingFailed("record")
        }
        self.recorder = recorder
        self.limit = limit
        startedAt = Date()
    }

    private func startLiveEngine(
        into url: URL,
        limit: TimeInterval,
        onPCM16k: @escaping @Sendable ([Float]) -> Void
    ) throws {
        let engine = AVAudioEngine()
        let input = engine.inputNode
        let format = input.inputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0 else {
            Self.releaseSession()
            throw DictationFailure.recordingFailed("engine format")
        }
        let settings: [String: Any] = [
            AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
            AVSampleRateKey: format.sampleRate,
            AVNumberOfChannelsKey: format.channelCount,
            AVEncoderAudioQualityKey: AVAudioQuality.medium.rawValue
        ]
        let file: AVAudioFile
        do {
            file = try AVAudioFile(
                forWriting: url, settings: settings, commonFormat: format.commonFormat,
                interleaved: format.isInterleaved)
        } catch {
            Self.releaseSession()
            throw DictationFailure.recordingFailed("engine file \((error as NSError).code)")
        }
        let sink = LiveRecorderSink(file: file, sampleRate: format.sampleRate, onPCM16k: onPCM16k)
        input.installTap(onBus: 0, bufferSize: 4096, format: format, block: Self.liveTap(into: sink))
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            sink.close()
            Self.releaseSession()
            try? FileManager.default.removeItem(at: url)
            throw DictationFailure.recordingFailed("engine start \((error as NSError).code)")
        }
        self.liveEngine = engine
        self.liveSink = sink
        self.liveURL = url
        self.limit = limit
        self.startedAt = Date()
        self.limitTimer = Timer.scheduledTimer(withTimeInterval: limit, repeats: false) { [weak self] _ in
            MainActor.assumeIsolated { self?.onUnexpectedStop?() }
        }
    }

    nonisolated private static func liveTap(into sink: LiveRecorderSink) -> AVAudioNodeTapBlock {
        { buffer, _ in sink.write(buffer) }
    }

    /// Ends the recording and hands the microphone back, so the orange
    /// indicator goes off and other audio can resume.
    func stop() -> Recording? {
        limitTimer?.invalidate()
        limitTimer = nil
        if let engine = liveEngine, let sink = liveSink, let url = liveURL, let startedAt {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
            sink.close()
            self.liveEngine = nil
            self.liveSink = nil
            self.liveURL = nil
            self.startedAt = nil
            Self.releaseSession()
            return Recording(url: url, duration: min(limit, Date().timeIntervalSince(startedAt)))
        }
        guard let recorder, let startedAt else { return nil }
        recorder.delegate = nil
        recorder.stop()
        self.recorder = nil
        self.startedAt = nil
        Self.releaseSession()
        // The clock, because the recorder resets `currentTime` once it stopped
        // itself at the limit.
        return Recording(url: recorder.url, duration: min(limit, Date().timeIntervalSince(startedAt)))
    }

    private static func releaseSession() {
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    nonisolated func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        notifyUnexpectedStop(for: recorder)
    }

    nonisolated func audioRecorderEncodeErrorDidOccur(_ recorder: AVAudioRecorder, error: Error?) {
        notifyUnexpectedStop(for: recorder)
    }

    private nonisolated func notifyUnexpectedStop(for recorder: AVAudioRecorder) {
        let identity = ObjectIdentifier(recorder)
        Task { @MainActor [weak self] in
            guard let self, let active = self.recorder, ObjectIdentifier(active) == identity else { return }
            self.onUnexpectedStop?()
        }
    }
}

private final class LiveRecorderSink: @unchecked Sendable {
    private let lock = NSLock()
    private var file: AVAudioFile?
    private let sampleRate: Double
    private var onPCM16k: (@Sendable ([Float]) -> Void)?

    init(file: AVAudioFile, sampleRate: Double, onPCM16k: @escaping @Sendable ([Float]) -> Void) {
        self.file = file
        self.sampleRate = sampleRate
        self.onPCM16k = onPCM16k
    }

    func write(_ buffer: AVAudioPCMBuffer) {
        let callback: (@Sendable ([Float]) -> Void)? = lock.withLock {
            guard let file, (try? file.write(from: buffer)) != nil else { return nil }
            return onPCM16k
        }
        guard let callback, sampleRate > 0 else { return }
        guard let mono = Self.extractMonoFloat(from: buffer), !mono.isEmpty else { return }
        let samples16k = PCMResampler.resampleTo16k(mono: mono, sourceSampleRate: sampleRate)
        guard !samples16k.isEmpty else { return }
        callback(samples16k)
    }

    func close() {
        lock.withLock {
            file?.close()
            file = nil
            onPCM16k = nil
        }
    }

    private static func extractMonoFloat(from buffer: AVAudioPCMBuffer) -> [Float]? {
        let frameLength = Int(buffer.frameLength)
        guard frameLength > 0 else { return nil }
        let channels = max(1, Int(buffer.format.channelCount))
        if let floatData = buffer.floatChannelData {
            if channels == 1 {
                return Array(UnsafeBufferPointer(start: floatData[0], count: frameLength))
            }
            var mono = [Float](repeating: 0, count: frameLength)
            let inv = 1.0 / Float(channels)
            for ch in 0..<channels {
                let ptr = floatData[ch]
                for i in 0..<frameLength {
                    mono[i] += ptr[i] * inv
                }
            }
            return mono
        }
        if let int16Data = buffer.int16ChannelData {
            var mono = [Float](repeating: 0, count: frameLength)
            let scale = 1.0 / (32_768.0 * Float(channels))
            for ch in 0..<channels {
                let ptr = int16Data[ch]
                for i in 0..<frameLength {
                    mono[i] += Float(ptr[i]) * scale
                }
            }
            return mono
        }
        return nil
    }
}
