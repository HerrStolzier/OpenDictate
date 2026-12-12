import Foundation
import OpenDictateCore

/// Coordinates one operation at a time. Hardware, transport and delivery are
/// injected so races and recovery behavior can be tested without a microphone.
@MainActor
final class DictationFlow {
    struct Operations {
        var start: @MainActor () throws -> Void
        var stop: @MainActor () throws -> URL
        var prepare: @MainActor (URL) async throws -> PreparedAudio
        var transcribeFile: @MainActor (URL) async throws -> String
        var transcribeRetry: @MainActor (FailedRecordingStore.RetryPayload) async throws -> String
        var keep: @MainActor (URL) -> Bool
        /// True only for a file known to hold no bytes. It has nothing to keep or
        /// resend, but stays on disk like any temporary original.
        var isEmpty: @MainActor (URL) -> Bool = { _ in false }
        var removeRetry: @MainActor (FailedRecordingStore.RetryPayload) -> Void
        var clean: @MainActor (URL) -> Void
        var copy: @MainActor (String) -> Bool
        var paste: @MainActor (String) async -> InsertionSubmission
        /// Target language captured for this dictation; nil skips translation.
        var translationTarget: @MainActor () -> String? = { nil }
        var translate: @MainActor (String, String) async throws -> String = { text, _ in text }
        /// Optional pre-transcribed live-chunk result collected while recording.
        /// Returning nil falls back transparently to transcribing `original`.
        var consumeStreamingTranscript: (@MainActor () async -> String?)? = nil
        var cancelStreaming: (@MainActor () -> Void)? = nil
        /// Optional local post-dictation check (homophones, capitalization, personal vocabulary).
        var postCheck: @MainActor (String) async -> String = { $0 }
    }

    private let operations: Operations
    private(set) var state: DictationState = .idle {
        didSet { onState?(state) }
    }
    private(set) var lastTranscript: String?
    private(set) var task: Task<Void, Never>?
    var onState: ((DictationState) -> Void)?
    var onStatus: ((String) -> Void)?
    var onOutcome: ((DictationOutcome) -> Void)?
    private var discardOnCancel = false

    init(operations: Operations) { self.operations = operations }

    @discardableResult
    func start() throws -> Bool {
        guard state.canStart else { return false }
        try operations.start()
        state = .recording
        onStatus?("Aufnahme läuft")
        return true
    }

    @discardableResult
    func stop() -> Bool {
        guard state.canStop else { return false }
        state = .processing
        do {
            let original = try operations.stop()
            discardOnCancel = false
            task = Task { await process(original: original) }
        } catch {
            state = .idle
            onStatus?("Aufnahmefehler: \(OpenDictateError.userMessage(for: error))")
            onOutcome?(.failed)
        }
        return true
    }

    @discardableResult
    func retry(_ payload: FailedRecordingStore.RetryPayload) -> Bool {
        guard state.canRetry else { return false }
        state = .processing
        discardOnCancel = false
        task = Task {
            defer {
                state = .idle
                task = nil
            }
            do {
                onStatus?("Wird nochmal gesendet …")
                try Task.checkCancellation()
                let transcript = try await operations.transcribeRetry(payload)
                try Task.checkCancellation()
                let text = try await translateIfRequested(transcript)
                try Task.checkCancellation()
                let result = await deliver(text, allowPaste: false)
                if result.canRemoveRecoveryAudio { operations.removeRetry(payload) }
            } catch is CancellationError {
                onStatus?("Abgebrochen – Aufnahme bleibt gesichert")
                onOutcome?(.cancelled)
            } catch {
                onStatus?(
                    Task.isCancelled
                        ? "Abgebrochen – Aufnahme bleibt gesichert"
                        : "Nochmal senden hat nicht geklappt: \(OpenDictateError.userMessage(for: error))")
                onOutcome?(Task.isCancelled ? .cancelled : .failed)
            }
        }
        return true
    }

    /// Cancellation keeps audio by default. Only an explicit discard action
    /// removes an active recording. A retry never silently deletes its source.
    func cancel(discardRecording: Bool = false) {
        operations.cancelStreaming?()
        if state == .recording {
            state = .processing
            do {
                let audio = try operations.stop()
                let empty = !discardRecording && operations.isEmpty(audio)
                if discardRecording || (!empty && operations.keep(audio)) {
                    operations.clean(audio)
                } else if !empty {
                    onStatus?("Aufnahme konnte nicht gesichert werden. Sie liegt noch unter \(audio.path)")
                    onOutcome?(.failed)
                    state = .idle
                    return
                }
                if discardRecording {
                    onStatus?("Aufnahme verworfen")
                } else if empty {
                    onStatus?("Abgebrochen – die Aufnahme war leer")
                } else {
                    onStatus?("Abgebrochen – Aufnahme gesichert, du kannst sie nochmal senden")
                }
                onOutcome?(.cancelled)
            } catch {
                onStatus?(OpenDictateError.userMessage(for: error))
                onOutcome?(.failed)
            }
            state = .idle
        } else if state.isBusy {
            discardOnCancel = discardRecording
            task?.cancel()
        }
    }

    func copyLastTranscript() -> Bool {
        guard let lastTranscript else { return false }
        let copied = operations.copy(lastTranscript)
        onStatus?(copied ? "Letzter Text kopiert" : "Zwischenablage nicht verfügbar – Text bleibt erhalten")
        return copied
    }

    func clearLastTranscript() { lastTranscript = nil }

    private func process(original: URL) async {
        let timing = PhaseTiming(phase: "stop-to-result")
        defer { timing.finish() }
        var preparedURL: URL?
        var mayCleanOriginal = false
        defer {
            if let preparedURL, preparedURL != original { operations.clean(preparedURL) }
            if mayCleanOriginal { operations.clean(original) }
            state = .idle
            task = nil
        }
        do {
            let transcript: String
            if let consumeStreaming = operations.consumeStreamingTranscript,
                let streamed = await consumeStreaming(),
                !streamed.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            {
                try Task.checkCancellation()
                transcript = streamed
            } else {
                onStatus?("Wird vorbereitet …")
                try Task.checkCancellation()
                let prepared = try await operations.prepare(original)
                preparedURL = prepared.url
                try Task.checkCancellation()
                onStatus?("Wird zu Text …")
                transcript = try await operations.transcribeFile(prepared.url)
            }
            try Task.checkCancellation()
            let text = try await translateIfRequested(transcript)
            try Task.checkCancellation()
            let result = await deliver(text)
            mayCleanOriginal = result.canRemoveRecoveryAudio
            if !mayCleanOriginal { mayCleanOriginal = preserve(original) }
        } catch {
            if Task.isCancelled && discardOnCancel {
                mayCleanOriginal = true
                onStatus?("Aufnahme verworfen")
                onOutcome?(.cancelled)
            } else if operations.isEmpty(original) {
                // No audio arrived, so there is nothing to resend. The original
                // stays on disk; only the misleading backup warning is avoided.
                onStatus?(
                    Task.isCancelled
                        ? "Abgebrochen – die Aufnahme war leer"
                        : OpenDictateError.userMessage(for: OpenDictateError.noAudioFile))
                onOutcome?(Task.isCancelled ? .cancelled : .failed)
            } else {
                mayCleanOriginal = preserve(original)
                if mayCleanOriginal {
                    onStatus?(
                        Task.isCancelled
                            ? "Abgebrochen – Aufnahme gesichert, du kannst sie nochmal senden"
                            : "Deine Aufnahme ist gesichert. \(OpenDictateError.userMessage(for: error))"
                    )
                    onOutcome?(Task.isCancelled ? .cancelled : .failed)
                }
            }
        }
    }

    /// Returns the transcript with German numbers as digits, or its translation
    /// when a target is set. As on iOS, the digits come before translation. A
    /// failed or empty translation throws instead of falling back to the
    /// original text, so the caller keeps the audio for retry.
    private func translateIfRequested(_ transcript: String) async throws -> String {
        let written = SpokenNumbers.written(transcript.trimmingCharacters(in: .whitespacesAndNewlines))
        let transcript = await operations.postCheck(written)
        guard !transcript.isEmpty, let target = operations.translationTarget() else { return transcript }
        onStatus?("Wird übersetzt …")
        let translation = try await operations.translate(transcript, target)
        guard !translation.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw OpenDictateError.emptyTranslation
        }
        return translation
    }

    private func preserve(_ url: URL) -> Bool {
        if operations.keep(url) { return true }
        // Do not destroy the only surviving audio when the recovery store fails.
        onStatus?("Sicherung fehlgeschlagen – die Aufnahme liegt noch unter \(url.path)")
        onOutcome?(.failed)
        return false
    }

    private func deliver(_ text: String, allowPaste: Bool = true) async -> TranscriptDelivery {
        let timing = PhaseTiming(phase: "delivery")
        defer { timing.finish() }
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else {
            onStatus?("Kein Text erkannt – Aufnahme gesichert, du kannst sie nochmal senden")
            onOutcome?(.failed)
            return .empty
        }
        lastTranscript = text
        state = .delivering
        guard operations.copy(text) else {
            onStatus?("Zwischenablage nicht verfügbar – kopier den letzten Text nochmal")
            onOutcome?(.textAvailable)
            return .clipboardFailed
        }
        guard !Task.isCancelled, allowPaste else {
            onStatus?(
                allowPaste
                    ? "Text kopiert – automatisches Einfügen abgebrochen"
                    : "Nochmal gesendet – Text kopiert, nicht automatisch eingefügt")
            onOutcome?(.textAvailable)
            return .copied(.notAttempted)
        }
        let submission = await operations.paste(text)
        switch submission {
        case .notAttempted:
            onStatus?("Text kopiert – nicht automatisch eingefügt")
        case .submitted:
            onStatus?("Per ⌘V eingefügt – Text auch in der Zwischenablage")
        }
        let result = TranscriptDelivery.copied(submission)
        onOutcome?(.delivery(result))
        return result
    }
}
