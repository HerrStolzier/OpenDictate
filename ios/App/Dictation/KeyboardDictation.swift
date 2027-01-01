import AVFoundation
// `Activity` is not Sendable in the SDK; it is used only from the main actor.
@preconcurrency import ActivityKit
import Foundation
import Observation
import OpenDictateCore
import UIKit
import os

/// Dictation from the OpenDictate keyboard: while "Keep microphone warm" runs,
/// the keyboard sends start and stop, the app records from the warm
/// microphone, Parakeet writes the text on this iPhone, and the keyboard
/// inserts it. Nothing goes to a service: this path always uses Parakeet,
/// and translates only with Apple's translation on this iPhone.
/// Like `DictationRunner`, a failed dictation keeps its audio for "Send again",
/// and a written one keeps it until the keyboard confirmed the text.
@MainActor
@Observable
final class KeyboardDictation {
    static let shared = KeyboardDictation()

    enum Phase: Equatable {
        case off
        case ready
        case recording
        case writing
    }

    private(set) var phase: Phase = .off
    private(set) var warmUntil: Date?
    /// Why the session or the last dictation failed, for the app's screen.
    private(set) var problem: String?

    var isBusy: Bool { phase == .recording || phase == .writing }
    /// A session that is on, except one that only looks warm because its
    /// engine stopped without notice (a route change).
    var isWarm: Bool { phase != .off && !isStale }
    private var isStale: Bool { phase == .ready && !microphone.isRunning }

    @ObservationIgnored private let microphone = WarmMicrophone()
    @ObservationIgnored private let bridge = KeyboardBridge()
    @ObservationIgnored private let store = PendingRecordings()
    @ObservationIgnored private var snapshot = KeyboardSnapshot.off
    @ObservationIgnored private var heartbeat: Timer?
    @ObservationIgnored private var limitTimer: Timer?
    @ObservationIgnored private var handledCommand: String?
    /// The recording behind the text the keyboard has not confirmed yet.
    @ObservationIgnored private var unconfirmed: (resultID: String, url: URL)?
    @ObservationIgnored private var liveChunks: LiveChunkSession?
    @ObservationIgnored private var tinyAsrStream: TinyAsrKeyboardStream?
    @ObservationIgnored private var activeUsesTinyAsr = false
    @ObservationIgnored private var duration = WarmDuration.standard
    private static let log = Logger(subsystem: "app.opendictate.ios", category: "keyboard")

    private init() {
        KeyboardBridge.observe(KeyboardBridge.commandNotification) { KeyboardDictation.shared.readCommand() }
        KeyboardBridge.observe(KeyboardBridge.insertedNotification) { KeyboardDictation.shared.readInserted() }
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { note in
            let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard type == AVAudioSession.InterruptionType.began.rawValue else { return }
            MainActor.assumeIsolated { KeyboardDictation.shared.interrupted() }
        }
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main
        ) { _ in
            MainActor.assumeIsolated { KeyboardDictation.shared.interrupted() }
        }
        // A session of an earlier process cannot be running any more.
        bridge.publish(.off)
    }

    /// Opens the microphone for the chosen time, from the app or from the
    /// shortcut "Keep microphone warm" in the background. A Live Activity
    /// shows it; iOS ends a background recording without one.
    func startSession() async throws {
        problem = nil
        if isStale {
            // The engine stopped without notice (a route change): start over.
            endSession()
        }
        guard phase == .off else {
            extendSession()
            return
        }
        // The app's own dictation holds the microphone and the phase.
        guard !DictationRunner.shared.isBusy else { return }
        duration = bridge.warmDuration
        do {
            if AVAudioApplication.shared.recordPermission == .undetermined {
                _ = await Recorder.requestPermission()
            }
            guard TinyAsrTranscriber.isInstalled || ParakeetTranscriber.isInstalled else {
                throw DictationFailure.localModelMissing
            }
            guard phase == .off, !DictationRunner.shared.isBusy else { return }
            // In front the app can record without one; only the background needs it.
            if UIApplication.shared.applicationState == .active {
                try? startActivity()
            } else {
                try startActivity()
            }
            do {
                try microphone.start()
            } catch {
                await endActivity()
                throw error
            }
        } catch {
            problem = DictationFailure(error).message
            throw DictationFailure(error)
        }
        if Self.prefersTinyAsr {
            TinyAsrTranscriber.prepare()
        } else {
            ParakeetTranscriber.prepare()
        }
        // Nothing of an earlier session, a text included, carries over.
        snapshot = .off
        phase = .ready
        extendSession()
        heartbeat = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { _ in
            MainActor.assumeIsolated { KeyboardDictation.shared.tick() }
        }
        Self.log.info("warm session started for \(Int(self.duration.seconds)) s")
    }

    /// Ends the session; a running recording is written first.
    func endSession() {
        guard phase != .off else { return }
        if phase == .recording {
            Task { await finish(endingSession: true) }
            return
        }
        // A text being written finishes and is delivered while the app runs.
        microphone.stop()
        heartbeat?.invalidate()
        heartbeat = nil
        limitTimer?.invalidate()
        limitTimer = nil
        warmUntil = nil
        if phase == .ready { phase = .off }
        snapshot.warmUntil = 0
        publish()
        // Taken now, so a session started right after keeps its own activity.
        if let ending = activity {
            activity = nil
            Task { await ending.end(nil, dismissalPolicy: .immediate) }
        }
        Self.log.info("warm session ended")
    }

    private func extendSession() {
        let until = Date() + duration.seconds
        warmUntil = until
        snapshot.warmUntil = until.timeIntervalSince1970
        publish()
        let state = Self.activityState(until: until)
        Task { await activity?.update(ActivityContent(state: state, staleDate: until)) }
    }

    // MARK: Live Activity

    @ObservationIgnored private var activity: Activity<DictationAttributes>?

    private static func activityState(until: Date) -> DictationAttributes.ContentState {
        .init(phase: .warm, startedAt: Date(), endsAt: until, detail: nil)
    }

    private func startActivity() throws {
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { throw DictationFailure.liveActivitiesOff }
        // A "Copied" or "Oops" of the last dictation may still show.
        let earlier = Activity<DictationAttributes>.activities
        Task { for activity in earlier { await activity.end(nil, dismissalPolicy: .immediate) } }
        let until = Date() + duration.seconds
        do {
            activity = try Activity.request(
                attributes: DictationAttributes(),
                content: ActivityContent(state: Self.activityState(until: until), staleDate: until))
        } catch {
            throw DictationFailure.liveActivityFailed
        }
    }

    private func endActivity() async {
        guard let activity else { return }
        self.activity = nil
        await activity.end(nil, dismissalPolicy: .immediate)
    }

    private func tick() {
        if phase == .ready, !microphone.isRunning || (warmUntil.map { $0 <= Date() } ?? true) {
            endSession()
            return
        }
        publish()
        // The notifications can be missed while iOS suspends the observer.
        readCommand()
        readInserted()
    }

    private func publish() {
        snapshot.state =
            switch phase {
            case .off: .off
            case .ready: .ready
            case .recording: .recording
            case .writing: .writing
            }
        snapshot.heartbeat = phase == .off ? 0 : Date().timeIntervalSince1970
        bridge.publish(snapshot)
    }

    // MARK: Commands

    private func readCommand() {
        guard let command = bridge.command(), command.id != handledCommand else { return }
        handledCommand = command.id
        guard command.isFresh(at: Date().timeIntervalSince1970) else { return }
        switch command.kind {
        case .start: startRecording(job: command.jobID, document: command.document)
        case .stop:
            guard snapshot.jobID == command.jobID else { return }
            Task { await finish(endingSession: false) }
        }
    }

    private static var prefersTinyAsr: Bool {
        if AppSettings.recognition == .tinyAsr, TinyAsrTranscriber.isInstalled { return true }
        if AppSettings.recognition == .parakeet, ParakeetTranscriber.isInstalled { return false }
        if TinyAsrTranscriber.isInstalled { return true }
        return false
    }

    private func updateLivePreview(_ preview: String, job: String) {
        guard phase == .recording, snapshot.jobID == job else { return }
        let trimmed = preview.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, snapshot.previewText != trimmed else { return }
        snapshot.previewText = trimmed
        publish()
    }

    private func startRecording(job: String, document: String?) {
        guard phase == .ready, !DictationRunner.shared.isBusy else { return }
        snapshot.jobID = job
        snapshot.document = document
        snapshot.message = nil
        snapshot.text = nil
        snapshot.previewText = nil
        snapshot.resultID = nil
        let useTiny = Self.prefersTinyAsr
        activeUsesTinyAsr = useTiny
        let tinyStream =
            useTiny
            ? TinyAsrKeyboardStream(vocabulary: AppSettings.vocabularyWords) { preview in
                Task { @MainActor in KeyboardDictation.shared.updateLivePreview(preview, job: job) }
            } : nil
        let session = useTiny ? nil : LiveChunkSession()
        do {
            try microphone.beginCapture(into: store.newRecordingURL()) { samples16k, db in
                if let tinyStream {
                    tinyStream.feed(samples16k: samples16k)
                } else {
                    session?.feed(samples16k: samples16k, db: db)
                }
            }
        } catch {
            tinyStream?.cancel()
            session?.cancel()
            report(DictationFailure(error))
            return
        }
        tinyAsrStream = tinyStream
        liveChunks = session
        phase = .recording
        snapshot.recordingSince = Date().timeIntervalSince1970
        publish()
        limitTimer = Timer.scheduledTimer(withTimeInterval: DictationRunner.limit, repeats: false) { _ in
            Task { @MainActor in await KeyboardDictation.shared.finish(endingSession: false) }
        }
    }

    private func finish(endingSession: Bool) async {
        guard phase == .recording else { return }
        limitTimer?.invalidate()
        limitTimer = nil
        let chunks = liveChunks
        let tinyStream = tinyAsrStream
        let useTiny = activeUsesTinyAsr
        liveChunks = nil
        tinyAsrStream = nil
        guard let capture = microphone.endCapture() else {
            tinyStream?.cancel()
            chunks?.cancel()
            snapshot.previewText = nil
            phase = .ready
            publish()
            return
        }
        phase = .writing
        snapshot.recordingSince = nil
        snapshot.previewText = nil
        publish()
        let stoppedAt = Date()
        // The app may go to the background while the local model writes.
        var background = UIBackgroundTaskIdentifier.invalid
        background = UIApplication.shared.beginBackgroundTask(withName: "Keyboard dictation") {
            // The recording is kept already; only the text is lost.
            UIApplication.shared.endBackgroundTask(background)
            background = .invalid
        }
        defer { if background != .invalid { UIApplication.shared.endBackgroundTask(background) } }
        // Even a too short recording is the only copy of what was said.
        let tooShort = capture.duration < DictationRunner.minimumDuration
        let kept = store.keep(capture.url, retryable: !tooShort)
        do {
            guard !tooShort else {
                tinyStream?.cancel()
                chunks?.cancel()
                throw DictationFailure.tooShort
            }
            let heardSpeech = await Task.detached { SpeechCheck.heardSpeech(at: kept) }.value
            guard heardSpeech else {
                tinyStream?.cancel()
                chunks?.cancel()
                throw DictationFailure.tooQuiet
            }
            let text: String
            let usedChunkCount: Int
            if let tinyStream, let streamedText = await tinyStream.finish(), !streamedText.isEmpty {
                text = try await Self.finalizeTranscript(streamedText)
                usedChunkCount = 1
            } else if let streamed = await chunks?.finish(), !streamed.text.isEmpty {
                text = try await Self.finalizeTranscript(streamed.text)
                usedChunkCount = streamed.chunkCount
            } else {
                guard let audio = try? Data(contentsOf: kept) else { throw DictationFailure.recordingUnreadable }
                text = try await Self.write(audio, useTinyAsr: useTiny)
                usedChunkCount = 0
            }
            let resultID = UUID().uuidString
            unconfirmed = (resultID, kept)
            snapshot.resultID = resultID
            snapshot.text = text
            snapshot.resultAt = Date().timeIntervalSince1970
            let elapsed = Int(Date().timeIntervalSince(stoppedAt) * 1000)
            Self.log.info(
                "keyboard text ready \(elapsed) ms after stop, \(Int(capture.duration)) s audio, chunks=\(usedChunkCount)"
            )
        } catch {
            tinyStream?.cancel()
            chunks?.cancel()
            report(DictationFailure(error))
        }
        DictationRunner.shared.refreshRetryable()
        let sessionEnded = warmUntil == nil
        phase = .ready
        if endingSession || sessionEnded || duration.endsAfterOneDictation || !microphone.isRunning {
            endSession()
        } else {
            extendSession()
        }
    }

    /// The same text handling as the app's own dictation, but always on this iPhone.
    private static func write(_ audio: Data, useTinyAsr: Bool) async throws -> String {
        let raw: String
        if useTinyAsr {
            raw = try await TinyAsrTranscriber.transcribe(
                audio, language: "de", vocabulary: AppSettings.vocabularyWords)
        } else {
            raw = try await ParakeetTranscriber.transcribe(audio)
        }
        return try await finalizeTranscript(raw)
    }

    private static func finalizeTranscript(_ raw: String) async throws -> String {
        var text = raw
        guard !text.isEmpty else { throw DictationFailure.nothingRecognized }
        text = SpokenNumbers.written(text)
        text = await DictationPostCheckEngine.shared.check(
            text, vocabularyPrompt: AppSettings.string(AppSettings.vocabularyPromptKey))
        let target = AppSettings.string(AppSettings.translationTargetKey)
        if !target.isEmpty, AppSettings.translationEngine == .onDevice {
            text = try await OnDeviceTranslator.translate(text, into: target)
            guard !text.isEmpty else { throw DictationFailure.emptyTranslation }
        }
        return text
    }

    private func report(_ failure: DictationFailure) {
        snapshot.message = failure.message
        snapshot.messageAt = Date().timeIntervalSince1970
        problem = failure.message
        publish()
    }

    /// The keyboard inserted the text: its recording need not be sent again.
    private func readInserted() {
        guard let unconfirmed, bridge.insertedResultID == unconfirmed.resultID else { return }
        store.remove(unconfirmed.url)
        self.unconfirmed = nil
        snapshot.text = nil
        publish()
        DictationRunner.shared.refreshRetryable()
    }

    /// A call or Siri takes the microphone: what was said so far is written,
    /// then the session ends, because the engine stopped.
    private func interrupted() {
        guard phase != .off else { return }
        if phase == .recording {
            Task { await finish(endingSession: true) }
        } else {
            endSession()
        }
    }
}

/// Streams live 16 kHz microphone blocks through `TinyAsrTranscriber` while the keyboard records,
/// publishing throttled live word-by-word previews over the App Group snapshot.
private final class TinyAsrKeyboardStream: @unchecked Sendable {
    private let worker: TinyAsrStreamActor

    init(vocabulary: [String], onPreview: @escaping @Sendable (String) -> Void) {
        self.worker = TinyAsrStreamActor(vocabulary: vocabulary, onPreview: onPreview)
    }

    func feed(samples16k: [Float]) {
        guard !samples16k.isEmpty else { return }
        let actor = worker
        Task { await actor.push(samples16k) }
    }

    func finish() async -> String? {
        await worker.finish()
    }

    func cancel() {
        let actor = worker
        Task { await actor.cancel() }
    }
}

private actor TinyAsrStreamActor {
    private let vocabulary: [String]
    private let onPreview: @Sendable (String) -> Void
    private var session: TinyAsrIOSInstance.LiveSession?
    private var pendingSamples: [Float] = []
    private var closed = false
    private var failed = false
    private var lastPublishTime: TimeInterval = 0
    private var lastPublishedText = ""

    init(vocabulary: [String], onPreview: @escaping @Sendable (String) -> Void) {
        self.vocabulary = vocabulary
        self.onPreview = onPreview
    }

    func push(_ samples: [Float]) async {
        guard !closed, !failed else { return }
        pendingSamples.append(contentsOf: samples)
        // Batch into >= 100 ms (1600 samples) chunks for steady streaming throughput
        guard pendingSamples.count >= 1600 else { return }
        let batch = pendingSamples
        pendingSamples.removeAll(keepingCapacity: true)
        do {
            if session == nil {
                session = try await TinyAsrTranscriber.startLiveSession(language: "de", vocabulary: vocabulary)
            }
            if let state = try session?.push(samples16k: batch) {
                let preview = state.previewText.trimmingCharacters(in: .whitespacesAndNewlines)
                let now = Date().timeIntervalSince1970
                if !preview.isEmpty, preview != lastPublishedText, now - lastPublishTime >= 0.18 {
                    lastPublishedText = preview
                    lastPublishTime = now
                    onPreview(preview)
                }
            }
        } catch {
            failed = true
            session = nil
        }
    }

    func finish() async -> String? {
        guard !closed else { return nil }
        closed = true
        guard !failed else {
            session = nil
            return nil
        }
        do {
            if session == nil, !pendingSamples.isEmpty {
                session = try await TinyAsrTranscriber.startLiveSession(language: "de", vocabulary: vocabulary)
            }
            if !pendingSamples.isEmpty {
                let tail = pendingSamples
                pendingSamples.removeAll(keepingCapacity: false)
                _ = try session?.push(samples16k: tail)
            }
            let text = try session?.finish()
            session = nil
            return text?.trimmingCharacters(in: .whitespacesAndNewlines)
        } catch {
            session = nil
            return nil
        }
    }

    func cancel() {
        closed = true
        pendingSamples.removeAll(keepingCapacity: false)
        session = nil
    }
}
