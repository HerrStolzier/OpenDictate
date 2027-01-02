import AVFoundation
// `Activity` is not Sendable in the SDK; this runner calls it only from the main actor.
@preconcurrency import ActivityKit
import Foundation
import Observation
import OpenDictateCore
import UIKit
import UniformTypeIdentifiers

/// One dictation at a time, whether it comes from the shortcut, the Live
/// Activity or the app. `phase` is the single source of truth: no second
/// request starts while one is written, and a failed dictation keeps its audio
/// in `PendingRecordings` for "Send again".
@MainActor
@Observable
final class DictationRunner {
    static let shared = DictationRunner()

    /// Same limits as the Mac app.
    static let limit: TimeInterval = 90
    static let minimumDuration: TimeInterval = 1
    /// How long a text finished in the background waits for the shortcut.
    static let handOverTime: TimeInterval = 5 * 60

    enum Phase: Equatable {
        case ready
        case listening(since: Date)
        case writing
        case copied
        case oops(String)
    }

    private(set) var phase: Phase = .ready
    /// Live word-by-word partial transcript while listening with TinyASR-DACH v2.
    private(set) var livePreview: String?
    /// The last result, in memory only, so "Copy again" works while the app runs.
    private(set) var lastText: String?
    /// The recording behind `lastText` while that text missed the clipboard.
    @ObservationIgnored private var uncopiedRecording: URL?
    /// The clipboard as that copy left it, so opening the app never replaces
    /// something copied since.
    @ObservationIgnored private var missedClipboard: Int?
    /// Newest kept recording, for "Send again".
    private(set) var retryable: RecordingRetention.Entry?
    /// Until when the next run of the shortcut returns `lastText` instead of
    /// starting a dictation: set when a stop in the background (the time
    /// limit, a call, the Live Activity's button) left a text nobody copied.
    @ObservationIgnored private var handOverUntil: Date?

    var isBusy: Bool {
        switch phase {
        case .listening, .writing: true
        case .ready, .copied, .oops: false
        }
    }

    @ObservationIgnored private let recorder = Recorder()
    @ObservationIgnored private let store = PendingRecordings()
    @ObservationIgnored private let client = ServiceClient()
    @ObservationIgnored private let bridge = KeyboardBridge()
    @ObservationIgnored private var configuration: DictationConfiguration?
    @ObservationIgnored private var activity: Activity<DictationAttributes>?
    @ObservationIgnored private var startedAt = Date()
    @ObservationIgnored private var tinyStream: TinyAsrLiveAudioStream?
    @ObservationIgnored private var runnerJobID: String?
    @ObservationIgnored private var runnerResultID: String?
    @ObservationIgnored private var runnerHeartbeat: Timer?
    @ObservationIgnored private var handledBridgeCommand: String?
    @ObservationIgnored private var lastActivityPreviewAt: TimeInterval = 0
    /// The custom server already contacted from the foreground in this process.
    @ObservationIgnored private var reachedServer: ServiceEndpoint?

    private init() {
        store.prepare()
        OnDeviceTranscriber.removeLeftovers()
        ParakeetTranscriber.removeLeftovers()
        retryable = pendingRetry()
        recorder.onUnexpectedStop = { Task { try? await DictationRunner.shared.finish() } }
        KeyboardBridge.observe(KeyboardBridge.commandNotification) { DictationRunner.shared.readBridgeCommand() }
        KeyboardBridge.observe(KeyboardBridge.insertedNotification) { DictationRunner.shared.readBridgeInserted() }
        // A phone call or Siri takes the microphone: send what was said so far.
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { note in
            let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard type == AVAudioSession.InterruptionType.began.rawValue else { return }
            Task { @MainActor in try? await DictationRunner.shared.finish() }
        }
        // Activities of an earlier process can only show a stale state.
        let leftovers = Activity<DictationAttributes>.activities
        Task {
            for leftover in leftovers { await leftover.end(nil, dismissalPolicy: .immediate) }
        }
    }

    /// Populates "Last text" when a Back Tap / keyboard session completed a dictation.
    func acceptExternalResult(_ text: String) {
        guard !isBusy, !text.isEmpty else { return }
        lastText = text
    }

    private func readBridgeCommand() {
        guard let command = bridge.command(), command.id != handledBridgeCommand else { return }
        guard case .listening = phase, let runnerJobID, command.jobID == runnerJobID else { return }
        handledBridgeCommand = command.id
        guard command.kind == .stop, command.isFresh(at: Date().timeIntervalSince1970) else { return }
        Task { try? await DictationRunner.shared.finish() }
    }

    private func readBridgeInserted() {
        guard let runnerResultID, bridge.insertedResultID == runnerResultID else { return }
        self.runnerResultID = nil
        if handOverUntil != nil {
            handOverUntil = nil
            Task { await Self.endShownActivities() }
        }
        if let uncopiedRecording {
            store.remove(uncopiedRecording)
            self.uncopiedRecording = nil
            retryable = pendingRetry()
        }
        if !KeyboardDictation.shared.isWarm {
            var snap = bridge.snapshot()
            if snap.resultID == bridge.insertedResultID {
                snap.text = nil
                bridge.publish(snap)
            }
        }
    }

    private func publishBridgeRecording(jobID: String) {
        guard !KeyboardDictation.shared.isWarm else { return }
        let now = Date().timeIntervalSince1970
        let snap = KeyboardSnapshot(
            state: .recording,
            heartbeat: now,
            warmUntil: (startedAt + Self.limit).timeIntervalSince1970,
            recordingSince: startedAt.timeIntervalSince1970,
            jobID: jobID,
            document: nil,
            resultID: nil,
            text: nil,
            resultAt: nil,
            previewText: livePreview,
            message: nil,
            messageAt: nil
        )
        bridge.publish(snap)
    }

    private func handleLivePreview(_ preview: String, jobID: String) {
        guard case .listening = phase, runnerJobID == jobID else { return }
        let trimmed = preview.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, livePreview != trimmed else { return }
        livePreview = trimmed
        publishBridgeRecording(jobID: jobID)
        let now = Date().timeIntervalSince1970
        if now - lastActivityPreviewAt >= 0.9 {
            lastActivityPreviewAt = now
            let clipped = trimmed.count > 72 ? "…" + String(trimmed.suffix(71)) : trimmed
            Task { await updateListeningDetail("🎙 " + clipped) }
        }
    }

    /// The shortcut's action: starts a dictation and returns nothing, or stops
    /// it and returns the text. iOS refuses the clipboard to an app in the
    /// background, so the shortcut's own "Copy to Clipboard" step copies it;
    /// with nothing returned, that step leaves the clipboard alone. While a
    /// dictation is written, another press changes nothing.
    func toggle() async throws -> String? {
        switch phase {
        case .listening:
            let text = try await finish(forShortcut: true)
            return text.isEmpty ? nil : text
        case .writing: return nil
        case .ready, .copied, .oops:
            if let text = await handOver() { return text }
            try await start()
            return nil
        }
    }

    /// The text a stop in the background left, for the shortcut's copy step.
    /// Its recording stays until a copy is certain, as after any shortcut stop.
    private func handOver() async -> String? {
        guard let until = handOverUntil else { return nil }
        handOverUntil = nil
        guard Date() < until, uncopiedRecording != nil, let lastText else { return nil }
        phase = .copied
        await Self.endShownActivities()
        return lastText
    }

    func start() async throws {
        AppSettings.adoptBundledTinyAsrIfUnconfigured()
        // The keyboard's dictation holds the warm microphone.
        guard !isBusy, !KeyboardDictation.shared.isBusy else { return }
        do {
            let configuration = try DictationConfiguration.current()
            if configuration.recognition == .onDevice {
                switch await OnDeviceTranscriber.readiness() {
                case .ready: break
                case .unavailable: throw DictationFailure.onDeviceUnavailable
                case .needsModel, .downloading: throw DictationFailure.onDeviceModelMissing
                }
            }
            if configuration.recognition == .tinyAsr, !TinyAsrTranscriber.isInstalled {
                throw DictationFailure.localModelMissing
            }
            if configuration.recognition == .parakeet, !ParakeetTranscriber.isInstalled {
                throw DictationFailure.localModelMissing
            }
            if let target = configuration.translationTarget, configuration.translationEngine == .onDevice {
                switch await OnDeviceTranslator.readiness(into: target) {
                case .ready: break
                case .unavailable: throw DictationFailure.translationUnavailable
                case .needsLanguages: throw DictationFailure.translationLanguagesMissing
                }
            }
            // Another start may have run during the checks.
            guard !isBusy else { return }
            guard !KeyboardDictation.shared.isBusy else { return }
            // Its own recording sets up the audio session differently.
            KeyboardDictation.shared.endSession()
            let startedAt = Date()
            livePreview = nil
            lastActivityPreviewAt = 0
            try startActivity(at: startedAt)
            let jobID = "runner-\(UUID().uuidString)"
            let stream: TinyAsrLiveAudioStream?
            if configuration.recognition == .tinyAsr {
                TinyAsrTranscriber.prepare()
                let live = TinyAsrLiveAudioStream(vocabulary: AppSettings.vocabularyWords) { preview in
                    Task { @MainActor in
                        DictationRunner.shared.handleLivePreview(preview, jobID: jobID)
                    }
                }
                stream = live
                do {
                    try recorder.start(
                        into: store.newRecordingURL(),
                        limit: Self.limit,
                        onPCM16k: { live.feed(samples16k: $0) }
                    )
                } catch {
                    live.cancel()
                    throw error
                }
            } else {
                stream = nil
                try recorder.start(into: store.newRecordingURL(), limit: Self.limit)
            }
            if configuration.recognition == .parakeet { ParakeetTranscriber.prepare() }
            self.configuration = configuration
            self.startedAt = startedAt
            self.tinyStream = stream
            self.runnerJobID = jobID
            phase = .listening(since: startedAt)
            publishBridgeRecording(jobID: jobID)
            runnerHeartbeat?.invalidate()
            runnerHeartbeat = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { _ in
                MainActor.assumeIsolated {
                    guard case .listening = DictationRunner.shared.phase,
                        let jid = DictationRunner.shared.runnerJobID
                    else { return }
                    DictationRunner.shared.publishBridgeRecording(jobID: jid)
                    DictationRunner.shared.readBridgeCommand()
                }
            }
        } catch {
            // A start that ran during the checks owns the phase and the activity.
            guard !isBusy else { return }
            livePreview = nil
            runnerHeartbeat?.invalidate()
            runnerHeartbeat = nil
            runnerJobID = nil
            tinyStream?.cancel()
            tinyStream = nil
            phase = .oops(DictationFailure(error).message)
            // After the phase, so a start during the wait is not overwritten.
            // Awaited: the shortcut returns right after, and without a
            // recording iOS may suspend the app before a detached task ran.
            await endActivityNow()
            throw DictationFailure(error)
        }
    }

    /// Stops the recording, sends it, copies the result and returns it. Returns
    /// an empty text when nothing was recording.
    /// `forShortcut`: the shortcut waits for the text and copies it itself.
    @discardableResult
    func finish(forShortcut: Bool = false) async throws -> String {
        guard case .listening = phase, let configuration else { return "" }
        // Before the microphone stops: releasing the audio session ends the
        // background mode that kept the app running.
        let background = BackgroundActivity(name: "Dictation")
        defer { background.end() }
        runnerHeartbeat?.invalidate()
        runnerHeartbeat = nil
        let stream = tinyStream
        tinyStream = nil
        let finishedJobID = runnerJobID
        runnerJobID = nil
        livePreview = nil
        guard let recording = recorder.stop() else {
            stream?.cancel()
            if !KeyboardDictation.shared.isWarm { bridge.publish(.off) }
            return ""
        }
        self.configuration = nil
        phase = .writing
        if let finishedJobID, !KeyboardDictation.shared.isWarm {
            let now = Date().timeIntervalSince1970
            bridge.publish(
                KeyboardSnapshot(
                    state: .writing, heartbeat: now, warmUntil: now + 60, jobID: finishedJobID))
        }
        // Even a too short recording is the only copy of what was said. It is
        // kept, but too short to send, so not offered for "Send again".
        let tooShort = recording.duration < Self.minimumDuration
        let kept = store.keep(recording.url, retryable: !tooShort)
        guard !tooShort else {
            stream?.cancel()
            throw await fail(.tooShort, bridgeJobID: finishedJobID)
        }
        var setsUpModel = false
        if configuration.recognition == .parakeet { setsUpModel = await ParakeetTranscriber.setsUpModel() }
        await updateActivity(.writing, setsUpModel: setsUpModel)
        // Not sent, but kept for a deliberate "Send again", as on the Mac.
        let heardSpeech = await Task.detached { SpeechCheck.heardSpeech(at: kept) }.value
        guard heardSpeech else {
            stream?.cancel()
            throw await fail(.tooQuiet, bridgeJobID: finishedJobID)
        }
        guard let audio = try? Data(contentsOf: kept) else {
            stream?.cancel()
            throw await fail(.recordingUnreadable, bridgeJobID: finishedJobID)
        }
        return try await deliver(
            audio,
            keptAt: kept,
            configuration: configuration,
            forShortcut: forShortcut,
            stream: stream,
            bridgeJobID: finishedJobID
        )
    }

    /// The Live Activity's stop button: returns once the recording stopped,
    /// so the button does not wait for the upload.
    func stopFromLiveActivity() {
        guard case .listening = phase else { return }
        Task { try? await finish() }
    }

    /// Sends the newest kept recording again with the current settings.
    func retry() async {
        // The keyboard's dictation may be writing this very recording.
        guard !isBusy, !KeyboardDictation.shared.isBusy else { return }
        guard let entry = pendingRetry() else {
            retryable = nil
            return
        }
        let background = BackgroundActivity(name: "Send again")
        defer { background.end() }
        do {
            let configuration = try DictationConfiguration.current()
            guard let audio = store.authenticatedAudio(at: entry.url) else {
                throw DictationFailure.recordingUnreadable
            }
            phase = .writing
            if handOverUntil != nil {
                handOverUntil = nil
                // The "Done" activity is about the text this replaces.
                await Self.endShownActivities()
            }
            try await deliver(audio, keptAt: entry.url, configuration: configuration)
        } catch {
            phase = .oops(DictationFailure(error).message)
        }
    }

    /// A server in the local network needs iOS's permission, which can only be
    /// asked while the app is open: once per launch and address.
    func reachServer() async {
        guard let endpoint = AppSettings.endpoint, endpoint != reachedServer else { return }
        reachedServer = endpoint
        await client.reach(endpoint)
    }

    /// Syncs "Send again" with the kept recordings, e.g. after one expired
    /// while the app stayed open.
    func refreshRetryable() {
        guard !isBusy, !KeyboardDictation.shared.isBusy else { return }
        retryable = pendingRetry()
    }

    /// Opening the app completes a copy that iOS refused in the background,
    /// while that dictation is the last one shown and nothing, not even the
    /// shortcut, copied anything since.
    func copyUncopied() {
        guard uncopiedRecording != nil, UIPasteboard.general.changeCount == missedClipboard,
            phase == .copied || phase == .oops(DictationFailure.clipboardFailed.message)
        else { return }
        copyAgain()
    }

    /// Only between dictations: a phase change while recording or writing
    /// would orphan the running dictation.
    func copyAgain() {
        guard !isBusy, let lastText else { return }
        do {
            try Self.copy(lastText)
            phase = .copied
            if handOverUntil != nil {
                handOverUntil = nil
                // The "Done" activity asks for a copy that just happened.
                Task { await Self.endShownActivities() }
            }
            // The text is delivered now; its recording need not be sent again.
            if let uncopiedRecording {
                store.remove(uncopiedRecording)
                self.uncopiedRecording = nil
                retryable = pendingRetry()
            }
        } catch {
            phase = .oops(DictationFailure(error).message)
        }
    }

    /// Transcribes, translates if a target is set, and copies. A failed or
    /// empty translation keeps the audio instead of copying the original.
    /// The caller holds a `BackgroundActivity`, so the requests finish even
    /// when the app is in the background.
    @discardableResult
    private func deliver(
        _ audio: Data,
        keptAt url: URL,
        configuration: DictationConfiguration,
        forShortcut: Bool = false,
        stream: TinyAsrLiveAudioStream? = nil,
        bridgeJobID: String? = nil
    ) async throws -> String {
        do {
            // Its own task: when Shortcuts gives up waiting, the requests still
            // finish, and the cancelled caller below hands the text over.
            let job = Task { try await self.write(audio, configuration: configuration, stream: stream) }
            let text = try await job.value
            // A text the app could not copy itself may not have reached the
            // clipboard; once this one replaces it, its recording is offered
            // for "Send again", because the app cannot tell.
            lastText = text
            uncopiedRecording = nil
            handOverUntil = nil

            let resID = UUID().uuidString
            runnerResultID = resID
            if !KeyboardDictation.shared.isWarm {
                let now = Date().timeIntervalSince1970
                bridge.publish(
                    KeyboardSnapshot(
                        state: .off,
                        heartbeat: 0,
                        warmUntil: 0,
                        recordingSince: nil,
                        jobID: bridgeJobID ?? "runner-\(UUID().uuidString)",
                        document: nil,
                        resultID: resID,
                        text: text,
                        resultAt: now,
                        previewText: nil,
                        message: nil,
                        messageAt: nil
                    ))
            }

            do {
                try Self.copy(text)
            } catch {
                // The recording stays until "Copy again" works, in case the
                // shortcut has no copy step and the text lives only here.
                uncopiedRecording = url
                missedClipboard = UIPasteboard.general.changeCount
                retryable = pendingRetry()
                // Unless Shortcuts gave up waiting, it copies the text itself.
                if forShortcut, !Task.isCancelled {
                    phase = .copied
                    await endActivity(.copied, detail: L10n.shortcutCopiesDetail, after: 4)
                    return text
                }
                guard UIApplication.shared.applicationState != .active else {
                    _ = await fail(.clipboardFailed, bridgeJobID: bridgeJobID, preserveResult: true)
                    return text
                }
                // In the background only the shortcut, the open app, or the
                // OpenDictate keyboard offer button can insert/copy.
                handOverUntil = Date() + Self.handOverTime
                phase = .copied
                await endActivity(.done, detail: L10n.handOverDetail, after: Self.handOverTime)
                return text
            }
            store.remove(url)
            retryable = pendingRetry()
            phase = .copied
            await endActivity(.copied, detail: L10n.copiedDetail, after: 4)
            return text
        } catch {
            stream?.cancel()
            throw await fail(DictationFailure(error), bridgeJobID: bridgeJobID)
        }
    }

    private func write(
        _ audio: Data,
        configuration: DictationConfiguration,
        stream: TinyAsrLiveAudioStream? = nil
    ) async throws -> String {
        var text: String
        switch configuration.recognition {
        case .service: text = try await client.transcribe(audio, configuration: configuration)
        case .onDevice: text = try await OnDeviceTranscriber.transcribe(audio)
        case .tinyAsr:
            if let streamed = await stream?.finish(), !streamed.isEmpty {
                text = streamed
            } else {
                text = try await TinyAsrTranscriber.transcribe(
                    audio, language: "de", vocabulary: AppSettings.vocabularyWords)
            }
        case .parakeet: text = try await ParakeetTranscriber.transcribe(audio)
        }
        guard !text.isEmpty else { throw DictationFailure.nothingRecognized }
        text = SpokenNumbers.written(text)
        text = await DictationPostCheckEngine.shared.check(
            text, vocabularyPrompt: AppSettings.effectiveVocabularyPrompt)
        text = AppSettings.applyVocabularyAndLearnedReplacements(text)
        if let target = configuration.translationTarget {
            switch configuration.translationEngine {
            // TinyASR and Parakeet do not translate; `AppSettings.translationEngine` never picks them.
            case .service, .tinyAsr, .parakeet:
                text = try await client.translate(text, into: target, configuration: configuration)
            case .onDevice: text = try await OnDeviceTranslator.translate(text, into: target)
            }
            guard !text.isEmpty else { throw DictationFailure.emptyTranslation }
        }
        return text
    }

    private func fail(
        _ failure: DictationFailure,
        bridgeJobID: String? = nil,
        preserveResult: Bool = false
    ) async -> DictationFailure {
        retryable = pendingRetry()
        phase = .oops(failure.message)
        if !preserveResult, !KeyboardDictation.shared.isWarm {
            let now = Date().timeIntervalSince1970
            bridge.publish(
                KeyboardSnapshot(
                    state: .off,
                    heartbeat: 0,
                    warmUntil: 0,
                    jobID: bridgeJobID,
                    message: failure.message,
                    messageAt: now
                ))
        }
        // A text that missed the clipboard is waiting in the app; no need to send it again.
        // A too short recording is not offered; another one may be, but this
        // message is about this dictation.
        let pointsToRetry = retryable != nil && failure != .clipboardFailed && failure != .tooShort
        let detail = pointsToRetry ? failure.message + " " + L10n.keptDetail : failure.message
        await endActivity(.oops, detail: detail, after: 10)
        return failure
    }

    /// The newest kept recording that still needs sending. The one whose text
    /// only awaits "Copy again" is left out, so it is not sent and billed twice.
    private func pendingRetry() -> RecordingRetention.Entry? {
        store.newest(excluding: uncopiedRecording)
    }

    /// Long enough to paste the text by hand, short enough that it does not
    /// linger on the clipboard for the rest of the day.
    private static let clipboardLifetime: TimeInterval = 10 * 60

    /// The setter reports nothing; an unchanged count means iOS refused the
    /// write. Reading the count, unlike the contents, shows no paste prompt.
    /// "Local only" keeps the text off Universal Clipboard and other devices;
    /// iOS removes it again after `clipboardLifetime`.
    private static func copy(_ text: String) throws {
        let before = UIPasteboard.general.changeCount
        UIPasteboard.general.setItems(
            [[UTType.utf8PlainText.identifier: text]],
            options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(clipboardLifetime)])
        guard UIPasteboard.general.changeCount != before else { throw DictationFailure.clipboardFailed }
    }

    // MARK: Live Activity

    private func state(_ phase: DictationAttributes.ContentState.Phase, detail: String? = nil)
        -> DictationAttributes.ContentState
    {
        .init(phase: phase, startedAt: startedAt, endsAt: startedAt + Self.limit, detail: detail)
    }

    private func startActivity(at date: Date) throws {
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { throw DictationFailure.liveActivitiesOff }
        // A "Copied" or "Oops" of the last dictation may still show.
        activity = nil
        let earlier = Activity<DictationAttributes>.activities
        Task {
            for activity in earlier { await activity.end(nil, dismissalPolicy: .immediate) }
        }
        startedAt = date
        do {
            activity = try Activity.request(
                attributes: DictationAttributes(),
                // Stale once the recording limit passed without an update,
                // e.g. when iOS ended the app while it listened.
                content: ActivityContent(state: state(.listening), staleDate: date + Self.limit + 30))
        } catch {
            throw DictationFailure.liveActivityFailed
        }
    }

    private func updateListeningDetail(_ detail: String) async {
        let content = state(.listening, detail: detail)
        await activity?.update(ActivityContent(state: content, staleDate: startedAt + Self.limit + 30))
    }

    /// "Writing" turns stale after the longest possible request, in case iOS
    /// suspends the app before it could end the activity.
    private func updateActivity(_ phase: DictationAttributes.ContentState.Phase, setsUpModel: Bool) async {
        var content = state(phase)
        content.setsUpModel = setsUpModel
        await activity?.update(ActivityContent(state: content, staleDate: Date() + 150))
    }

    private func endActivity(
        _ phase: DictationAttributes.ContentState.Phase, detail: String, after seconds: TimeInterval
    ) async {
        guard let activity else { return }
        self.activity = nil
        await activity.end(
            ActivityContent(state: state(phase, detail: detail), staleDate: nil),
            dismissalPolicy: .after(Date() + seconds))
    }

    /// Also those whose dismissal was only scheduled.
    /// Not the keyboard's "Mic warm": the warm microphone needs it in the background.
    private static func endShownActivities() async {
        for activity in Activity<DictationAttributes>.activities where activity.content.state.phase != .warm {
            await activity.end(nil, dismissalPolicy: .immediate)
        }
    }

    private func endActivityNow() async {
        guard let activity else { return }
        self.activity = nil
        await activity.end(nil, dismissalPolicy: .immediate)
    }
}

/// Extra time to finish the requests after the app went to the background.
@MainActor
private final class BackgroundActivity {
    private var identifier = UIBackgroundTaskIdentifier.invalid

    init(name: String) {
        identifier = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard identifier != .invalid else { return }
        UIApplication.shared.endBackgroundTask(identifier)
        identifier = .invalid
    }
}
