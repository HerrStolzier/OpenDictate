@preconcurrency import AVFoundation
import Foundation

import OpenDictateCore

/// Holds the microphone open with `AVAudioEngine` while a warm session runs,
/// so the app keeps running in the background (audio background mode) and a
/// dictation from the keyboard starts without reconfiguring the audio session.
/// Between dictations the engine's samples are dropped; during one they go
/// into an AAC file. Follows Hex's keepalive (MIT, see
/// ios/Keyboard/THIRD_PARTY_NOTICES.md), but records from the same tap.
@MainActor
final class WarmMicrophone {
    struct Capture {
        let url: URL
        let duration: TimeInterval
    }

    private var engine: AVAudioEngine?
    private let sink = CaptureSink()
    private var captureURL: URL?
    private var sampleRate: Double = 0

    var isRunning: Bool { engine?.isRunning ?? false }
    var isCapturing: Bool { captureURL != nil }

    func start() throws {
        switch AVAudioApplication.shared.recordPermission {
        case .granted: break
        case .denied: throw DictationFailure.microphoneDenied
        default: throw DictationFailure.microphoneNotAsked
        }
        stop()
        let session = AVAudioSession.sharedInstance()
        // Mixing never interrupts the app in front, and setting the category
        // only when it changes avoids iOS refusing it from the background.
        let options: AVAudioSession.CategoryOptions = [.mixWithOthers, .allowBluetoothA2DP]
        do {
            if session.category != .playAndRecord || session.categoryOptions != options {
                try session.setCategory(.playAndRecord, mode: .default, options: options)
            }
            try session.setActive(true)
        } catch {
            throw DictationFailure.recordingFailed("warm \((error as NSError).code)")
        }
        Self.keepOthersOnTheSpeaker()
        let engine = AVAudioEngine()
        let input = engine.inputNode
        let format = input.inputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0 else {
            throw DictationFailure.recordingFailed("warm format")
        }
        // A tap with another format than the hardware's raises an exception Swift cannot catch.
        input.installTap(onBus: 0, bufferSize: 4096, format: format, block: Self.tap(into: sink))
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            throw DictationFailure.recordingFailed("warm engine \((error as NSError).code)")
        }
        self.engine = engine
        sampleRate = format.sampleRate
        routeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main
        ) { _ in
            MainActor.assumeIsolated { Self.keepOthersOnTheSpeaker() }
        }
    }

    private var routeObserver: (any NSObjectProtocol)?

    /// While the microphone is open, iOS plays everything, other apps' sound
    /// included, through the earpiece, so a video in another app was barely
    /// audible (Basti, 23 November). Only that case moves to the speaker;
    /// headphones, Bluetooth and CarPlay stay as they are.
    private static func keepOthersOnTheSpeaker() {
        let session = AVAudioSession.sharedInstance()
        guard session.currentRoute.outputs.contains(where: { $0.portType == .builtInReceiver }) else { return }
        try? session.overrideOutputAudioPort(.speaker)
    }

    /// Ends a running capture first; its file stays where it is.
    func stop() {
        _ = endCapture()
        guard let engine else { return }
        if let routeObserver { NotificationCenter.default.removeObserver(routeObserver) }
        routeObserver = nil
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        self.engine = nil
        let session = AVAudioSession.sharedInstance()
        // No speaker override may outlive the session.
        try? session.overrideOutputAudioPort(.none)
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
    }

    func beginCapture(
        into url: URL,
        onPCM16k: (@Sendable ([Float], Float) -> Void)? = nil
    ) throws {
        guard let engine, engine.isRunning, captureURL == nil else {
            throw DictationFailure.recordingFailed("warm idle")
        }
        let format = engine.inputNode.inputFormat(forBus: 0)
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
            throw DictationFailure.recordingFailed("warm file \((error as NSError).code)")
        }
        sampleRate = format.sampleRate
        sink.begin(file, sampleRate: format.sampleRate, onPCM16k: onPCM16k)
        captureURL = url
    }

    /// The finished file, or nil when nothing was captured.
    func endCapture() -> Capture? {
        guard let url = captureURL else { return nil }
        captureURL = nil
        let frames = sink.end()
        return Capture(url: url, duration: sampleRate > 0 ? Double(frames) / sampleRate : 0)
    }

    /// Runs on the audio thread, so it must not inherit the main actor.
    nonisolated private static func tap(into sink: CaptureSink) -> AVAudioNodeTapBlock {
        { buffer, _ in sink.write(buffer) }
    }
}

/// The file the tap writes into, swapped under a lock between the main
/// actor and the audio thread. When a live chunk consumer is attached, mono
/// 16 kHz PCM copies are forwarded outside the lock while the full AAC file
/// keeps recording untouched.
private final class CaptureSink: @unchecked Sendable {
    private let lock = NSLock()
    private var file: AVAudioFile?
    private var frames: AVAudioFramePosition = 0
    private var sampleRate: Double = 0
    private var onPCM16k: (@Sendable ([Float], Float) -> Void)?

    func begin(_ file: AVAudioFile, sampleRate: Double, onPCM16k: (@Sendable ([Float], Float) -> Void)?) {
        lock.withLock {
            self.file = file
            self.sampleRate = sampleRate
            self.onPCM16k = onPCM16k
            frames = 0
        }
    }

    func write(_ buffer: AVAudioPCMBuffer) {
        let tapTarget: (Double, (@Sendable ([Float], Float) -> Void)?) = lock.withLock {
            guard let file, (try? file.write(from: buffer)) != nil else { return (0, nil) }
            frames += AVAudioFramePosition(buffer.frameLength)
            return (sampleRate, onPCM16k)
        }
        guard let callback = tapTarget.1, tapTarget.0 > 0 else { return }
        guard let mono = Self.extractMonoFloat(from: buffer), !mono.isEmpty else { return }
        let samples16k = PCMResampler.resampleTo16k(mono: mono, sourceSampleRate: tapTarget.0)
        guard !samples16k.isEmpty else { return }
        var sumSquares: Float = 0
        for sample in samples16k {
            sumSquares += sample * sample
        }
        let db = AudioLevels.decibels(sumSquares: sumSquares, count: samples16k.count)
        callback(samples16k, db)
    }

    /// Closes the file so its last block is on disk before anyone reads it.
    func end() -> AVAudioFramePosition {
        lock.withLock {
            file?.close()
            file = nil
            onPCM16k = nil
            return frames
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
