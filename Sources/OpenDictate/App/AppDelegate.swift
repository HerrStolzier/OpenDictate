import AppKit
import ApplicationServices
import Carbon
import Darwin
import Foundation
import OpenDictateCore

/// App lifecycle and the dictation flow. UI construction lives in
/// `MenuBarController` / `ApplicationMenu`, modals in `AlertPresenter`.
@main
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var menuBar: MenuBarController?
    private lazy var dictationPanel = DictationPanel()
    private let indicator = DictationIndicator()
    /// The latest dictation or retry. "Nochmal senden" offers only the recording
    /// this attempt kept, never one inferred from timestamps.
    private var attempt: Attempt?
    private struct Attempt {
        /// File name of the authenticated recording this attempt kept or retried.
        var recording: String?
        /// The own server wrote this attempt. If it fails, the resend offer
        /// names OpenAI instead, and only for this one recording.
        var viaServer = false
        /// Translating on this Mac failed after the service wrote, so the
        /// service is not the problem and OpenAI is not offered instead.
        var failedOnThisMac = false
    }
    private var pendingRetryFilename: String?
    /// The service the confirmation named, so a switch while it is open
    /// cannot send the recording elsewhere.
    private var pendingRetryService: Settings.Service?
    private let hotKey = HotKeyManager()
    private var modifierMonitor: ModifierKeyMonitor?
    /// Listens only while the first-launch question checks a single key.
    private var testMonitor: ModifierKeyMonitor?
    private var keyPermissionWatch: Task<Void, Never>?
    private var holdControl = HoldControl.none
    private let recorder = AudioRecorder()
    private let transcriber = OpenAITranscriber()
    private let translator = OpenAITranslator()
    private let pasteboard = PasteboardInserter()
    private var previousApplication: NSRunningApplication?
    private var latestExternalApplication: NSRunningApplication?
    private var lastHotKeyAt = Date.distantPast
    private var autoStopTask: Task<Void, Never>?
    private var retentionTask: Task<Void, Never>?
    private let lifecycle = AppLifecycle()
    // Metadata snapshot for UI rendering; no secret is cached here.
    private var apiKeyNeedsSetup = false
    private var apiKeyPresenceTask: Task<Void, Never>?
    private let recordingLibrary = RecordingLibrary()
    private var savedRecordings: [SavedRecording] = []
    private var snapshotNeedsRefresh = false
    private var snapshotTask: Task<Void, Never>?
    private var requestOptions: TranscriptionOptions?
    private lazy var flow = makeFlow()

    private func makeFlow() -> DictationFlow {
        DictationFlow(
            operations: .init(
                start: { [unowned self] in try recorder.start() },
                stop: { [unowned self] in try recorder.stop() },
                prepare: { try await AudioPreprocessor.prepare(audioURL: $0) },
                transcribeFile: { [unowned self] in
                    if requestOptions?.service == .onThisMac {
                        return try await TinyAsrTranscriber.transcribeLocalFile(
                            audioURL: $0, language: requestOptions?.language, prompt: requestOptions?.prompt)
                    }
                    return try await transcriber.transcribe(audioURL: $0, options: requestOptions)
                },
                transcribeRetry: { [unowned self] in
                    if requestOptions?.service == .onThisMac {
                        return try await TinyAsrTranscriber.transcribeLocalData(
                            audioData: $0.data, filename: $0.url.lastPathComponent,
                            language: requestOptions?.language, prompt: requestOptions?.prompt)
                    }
                    return try await transcriber.transcribe(audioData: $0.data, options: requestOptions)
                },
                keep: { [unowned self] in
                    guard let kept = FailedRecordingStore.keep($0, recordedAt: Date()) else { return false }
                    // A retry attempt already names the recording it resent; keep that name.
                    if attempt?.recording == nil { attempt?.recording = kept.lastPathComponent }
                    return true
                },
                isEmpty: { (try? FileManager.default.attributesOfItem(atPath: $0.path))?[.size] as? Int == 0 },
                removeRetry: { _ = FailedRecordingStore.remove($0) },
                clean: { try? FileManager.default.removeItem(at: $0) },
                copy: { [unowned self] in pasteboard.copy($0) },
                paste: { [unowned self] text in
                    guard Config.settings.autoPaste else { return .notAttempted }
                    return await pasteboard.paste(text, into: previousApplication)
                },
                translationTarget: { [unowned self] in requestOptions?.translationTarget },
                translate: { [unowned self] text, target in
                    guard let options = requestOptions, options.translationEngine == .device else {
                        return try await translator.translate(text, into: target, options: requestOptions)
                    }
                    do {
                        return try await OnDeviceTranslator.translate(
                            text, into: target, dictationLanguage: options.language)
                    } catch {
                        attempt?.failedOnThisMac = true
                        throw error
                    }
                },
                postCheck: { text in
                    await DictationPostCheckEngine.shared.check(text, vocabularyPrompt: Config.settings.prompt)
                }
            ))
    }

    static func main() {
        // Credentials are accepted only through the in-app Keychain flow. Drop
        // an inherited legacy value before settings snapshot the environment.
        unsetenv("OPENAI_API_KEY")
        let app = NSApplication.shared
        #if DEBUG
            let executable = Bundle.main.executableURL?.lastPathComponent
            if ProcessInfo.processInfo.arguments.contains("--matrix-fixture")
                || executable == "OpenDictateMatrixFixture"
            {
                DeliveryMatrixPreview.run(app)
                return
            }
            if ProcessInfo.processInfo.arguments.contains("--matrix-host") || executable == "OpenDictateMatrixHost" {
                DeliveryMatrixPreview.runHost(app)
                return
            }
            if ProcessInfo.processInfo.arguments.contains("--processing-focus-preview") {
                ProcessingFocusPreview.run(app)
                return
            }
            if ProcessInfo.processInfo.arguments.contains("--focus-fixture") || executable == "OpenDictateFocusFixture"
            {
                DesignPreview.runFocusFixture(app)
                return
            }
            let arguments = ProcessInfo.processInfo.arguments
            if arguments.contains("--indicator-preview") || arguments.contains("--indicator-snapshots") {
                IndicatorPreview.run(app, arguments: arguments)
                return
            }
            if ProcessInfo.processInfo.arguments.contains("--design-preview") || executable == "OpenDictatePreview" {
                DesignPreview.run(app)
                return
            }
            // Renamed debug helpers must never fall through into production
            // services when Launch Services reopens them without arguments.
            guard executable == "OpenDictate" else { return }
        #endif
        let delegate = AppDelegate()
        app.delegate = delegate
        app.setActivationPolicy(.accessory)
        app.run()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        AppLog.write("App launched from \(Bundle.main.bundlePath)")
        AppLog.write("Build identity: \(AppVersionInfo().summary)")
        let settings = Config.settings
        settings.migrateServiceChoice()
        if !settings.hasStoredService, settings.serverAddress == nil,
            TinyAsrTranscriber.isModelInstalled(), KeychainAPIKeyStore.needsSetup
        {
            _ = settings.select(.onThisMac)
            if OnDeviceTranslator.isSupported {
                settings.translationEngine = .device
            }
            AppLog.write("Adopted local TinyASR-DACH v2 as default keyless service on this Mac")
        }
        if settings.service == .onThisMac {
            TinyAsrTranscriber.warmInBackground()
        }
        let modelSource =
            switch settings.service {
            case .onThisMac: "built-in TinyASR-DACH v2"
            case .openAI: settings.modelSource
            case .server: "own server settings"
            }
        let activeModelName =
            settings.service == .onThisMac ? "opendictate-tinyasr-dach-v2" : Config.model.rawValue
        AppLog.write("Transcription model: \(activeModelName) (from \(modelSource))")
        var translatedBy = "model \(settings.translationModel(for: settings.service))"
        if settings.translationEngine == .device { translatedBy = "on this Mac" }
        AppLog.write("Translation: \(settings.translationTarget ?? "off") (\(translatedBy))")
        AppLog.write("Service: \(Self.serviceDescription)")
        verifyHotKeyConstants()
        BrandFonts.register()
        ApplicationMenu.install()
        latestExternalApplication = currentFrontmostApplication()
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(applicationActivated(_:)),
            name: NSWorkspace.didActivateApplicationNotification, object: nil)
        configureMenuBar()
        configureIndicator()
        configureDictationPanel()
        flow.onStatus = { [weak self] in self?.updateStatus($0) }
        flow.onOutcome = { [weak self] outcome in
            guard let self, !lifecycle.isTerminating else { return }
            dictationPanel.update(outcome: outcome, transcript: flow.lastTranscript)
        }
        flow.onState = { [weak self] state in
            guard let self else { return }
            if state != .recording { cancelAutoStop() }
            if state == .idle {
                requestOptions = nil
                refreshSavedRecordings()
            }
            guard !lifecycle.isTerminating else { return }
            menuBar?.updateState(state)
            dictationPanel.update(state: state)
        }
        recorder.onUnexpectedStop = { [weak self] in
            self?.stopRecordingAutomatically()
        }
        retentionTask = Task { @MainActor in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(60)) } catch { break }
                refreshSavedRecordings()
            }
        }
        refreshSavedRecordings()
        Task.detached(priority: .utility) { FailedRecordingStore.removeExpiredTemporaryOriginals() }
        warnAboutUnusableModelIfNeeded()
        activateTrigger(Config.trigger, announce: true)
        checkAPIKeySetupAtLaunch()
        if ProcessInfo.processInfo.arguments.contains("--show-window") {
            dictationPanel.showForInteraction()
        }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        guard lifecycle.acceptsActions else { return true }
        if menuBar?.reopenSettingsIfVisible() == true { return true }
        menuBar?.showSettings()
        return true
    }

    private func configureMenuBar() {
        let controller = MenuBarController(delegate: self)
        controller.onShowSettings = { [weak self] in self?.dictationPanel.window?.orderOut(nil) }
        controller.install()
        menuBar = controller
    }

    private func configureIndicator() {
        indicator.style = { Config.settings.indicatorStyle }
        indicator.onStatusItemTitle = { [weak self] title, alert in
            self?.menuBar?.setIndicatorTitle(title, alert: alert)
        }
        indicator.onAnnounce = { [weak self] text in
            // The window keeps its own announcements while it is open.
            guard let self, dictationPanel.window?.isVisible != true else { return }
            NSAccessibility.post(
                element: NSApp as Any, notification: .announcementRequested,
                userInfo: [.announcement: text, .priority: NSAccessibilityPriorityLevel.high.rawValue])
        }
        indicator.onRetry = { [weak self] in
            guard let self, lifecycle.acceptsActions, let entry = retryCandidate else { return }
            proposeRetry(filename: entry.filename, service: offersOpenAI ? .openAI : nil)
        }
    }

    /// The own server did not take the latest attempt, so its recording may
    /// go to OpenAI once, never without the user's click.
    private var offersOpenAI: Bool {
        attempt?.viaServer == true && attempt?.failedOnThisMac != true && Config.settings.service == .server
            && retryCandidate != nil
    }

    private func updateRetryOffer() {
        indicator.retryTitle = offersOpenAI ? "Mit OpenAI senden" : "Nochmal senden"
        indicator.canRetry = retryCandidate != nil
    }

    /// The kept recording of the latest failed attempt, if it can be sent again.
    private var retryCandidate: SavedRecording? {
        guard let recording = attempt?.recording, flow.state.canRetry else { return nil }
        return savedRecordings.first { $0.retryable && $0.filename == recording }
    }

    private func configureDictationPanel() {
        dictationPanel.setShortcut(Config.trigger.displayName)
        dictationPanel.onDisplayChange = { [weak self] display, detail in
            guard let self, !lifecycle.isTerminating else { return }
            indicator.follow(display, detail: detail)
        }
        dictationPanel.onRecord = { [weak self] in
            guard let self, lifecycle.canBeginOperation else { return }
            let target = flow.state.canStop ? previousApplication : latestExternalApplication
            toggleRecording(target: target, returnPanelFocus: true)
        }
        dictationPanel.onCancel = { [weak self] in self?.menuBarDidCancel(discard: false) }
        dictationPanel.onCopy = { [weak self] in self?.menuBarDidCopyLastText() }
        dictationPanel.onSetup = { [weak self] in self?.setAPIKey() }
        dictationPanel.onSettings = { [weak self] in
            guard let self, lifecycle.acceptsActions else { return }
            menuBar?.showSettings()
        }
        dictationPanel.onActions = { [weak self] view in
            guard let self, lifecycle.acceptsActions else { return }
            menuBar?.showRecordingActions(at: view)
        }
        dictationPanel.onRecovery = { [weak self] in
            guard let self, lifecycle.acceptsActions else { return }
            lifecycle.cancelPreparation()
            pendingRetryFilename = nil
            pendingRetryService = nil
            menuBar?.showRecordings()
        }
        dictationPanel.onRetry = { [weak self] in
            guard let self, flow.state.canRetry, let filename = pendingRetryFilename,
                let service = pendingRetryService, let operation = lifecycle.beginOperation()
            else { return }
            pendingRetryFilename = nil
            pendingRetryService = nil
            Task { @MainActor in
                await retryLastRecording(filename: filename, service: service, operation: operation)
            }
        }
    }

    /// `service` overrides the chosen service for this resend only.
    private func proposeRetry(filename: String? = nil, service: Settings.Service? = nil) {
        guard flow.state.canRetry, lifecycle.canBeginOperation,
            let entry = savedRecordings.first(where: { $0.retryable && (filename == nil || $0.filename == filename) })
        else { return }
        let chosen = Config.settings.service
        pendingRetryFilename = entry.filename
        pendingRetryService = service ?? chosen
        let retryTarget: DictationPanel.RetryTarget =
            if service == .openAI, chosen != .openAI {
                .openAIInstead
            } else {
                switch service ?? chosen {
                case .onThisMac: .onThisMac
                case .openAI: .openAI
                case .server: .server
                }
            }
        dictationPanel.confirmRetry(
            description: entry.created.formatted(date: .abbreviated, time: .shortened),
            target: retryTarget)
    }

    // MARK: - Hotkey

    /// What a hold of the single-key trigger is responsible for.
    private enum HoldControl {
        case none
        /// The hold began this dictation; the operation is set while it prepares.
        case starting(AppLifecycle.Operation)
        /// A dictation was already running; releasing the key stops it.
        case stopsRecording
    }

    /// Makes `trigger` the active way to start and stop dictation. The working
    /// registration stays in place when the new one cannot be installed.
    @discardableResult
    private func activateTrigger(_ trigger: RecordingTrigger, announce: Bool) -> Bool {
        // A pending watch means the status still warns about the replaced
        // single key's missing permission.
        let replacesKeyWarning = keyPermissionWatch != nil
        switch trigger {
        case .combination(let shortcut):
            guard registerHotKey(announce: announce, shortcut: shortcut) else { return false }
            stopModifierMonitor()
            if replacesKeyWarning, !announce, flow.state == .idle { updateStatus("Bereit") }
        case .modifierKey(let key):
            let monitor = ModifierKeyMonitor(key: key) { [weak self] in self?.handleModifierGesture($0) }
            guard monitor.start() else {
                updateStatus("Tastenkürzel nicht verfügbar")
                AppLog.write("Single-key monitor could not be installed: \(key.rawValue)")
                AlertPresenter.showWarning(
                    title: "Tastenkürzel nicht verfügbar",
                    message: "OpenDictate kann „\(key.displayName)“ gerade nicht überwachen. "
                        + "Die bisherige Einstellung bleibt aktiv.")
                return false
            }
            stopModifierMonitor()
            modifierMonitor = monitor
            hotKey.unregisterCurrent()
            AppLog.write("Single-key trigger active: \(key.rawValue)")
            if ModifierKeyMonitor.hasPermission {
                if announce || (replacesKeyWarning && flow.state == .idle) { updateStatus("Bereit") }
            } else {
                updateStatus("Freigabe für Bedienungshilfen fehlt – Taste wird nicht erkannt")
                watchForKeyPermission()
            }
        }
        return true
    }

    private func stopModifierMonitor() {
        modifierMonitor?.stop()
        modifierMonitor = nil
        keyPermissionWatch?.cancel()
        keyPermissionWatch = nil
        holdControl = .none
    }

    /// Key events reach a global monitor only once the app is trusted. Re-arm
    /// as soon as the permission appears, since monitors installed before the
    /// grant may stay silent.
    private func watchForKeyPermission() {
        keyPermissionWatch?.cancel()
        keyPermissionWatch = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(2)) } catch { return }
                guard let self, let monitor = modifierMonitor else { return }
                guard ModifierKeyMonitor.hasPermission else { continue }
                keyPermissionWatch = nil
                monitor.start()
                AppLog.write("Accessibility granted; single-key trigger re-armed")
                if flow.state == .idle { updateStatus("Bereit") }
                return
            }
        }
    }

    private func handleModifierGesture(_ gesture: ModifierKeyGesture.Gesture) {
        guard lifecycle.acceptsActions else { return }
        switch gesture {
        case .tap:
            toggleRecording()
        case .holdBegan:
            if flow.state.canStop {
                holdControl = .stopsRecording
            } else if let operation = startRecording(target: currentFrontmostApplication()) {
                lastHotKeyAt = Date()
                holdControl = .starting(operation)
            } else {
                holdControl = .none
            }
        case .holdEnded, .holdInterrupted:
            let control = holdControl
            holdControl = .none
            switch control {
            case .none:
                return
            case .starting(let operation):
                if lifecycle.isCurrent(operation) {
                    // Released before the recorder started: drop the preparation.
                    lifecycle.cancelPreparation()
                    return
                }
                guard flow.state == .recording else { return }
                if gesture == .holdInterrupted {
                    // Another key joined the hold, so it was not meant as dictation.
                    // Cancelling keeps the audio for a manual retry.
                    AppLog.write("Hold interrupted by another input; recording cancelled")
                    menuBarDidCancel(discard: false)
                } else {
                    stopRecording()
                }
            case .stopsRecording:
                if gesture == .holdEnded, flow.state == .recording { stopRecording() }
            }
        }
    }

    @discardableResult
    private func registerHotKey(announce: Bool, shortcut: HotKeyShortcut) -> Bool {
        do {
            try hotKey.register(shortcut) { [weak self] in
                // Carbon dispatches the application event target on the main
                // event loop. Admit the action before a modal can finish.
                MainActor.assumeIsolated {
                    self?.toggleRecording()
                }
            }
            if announce {
                updateStatus("Bereit")
            }
            AppLog.write("Global hotkey registered: \(shortcut.displayName)")
            return true
        } catch {
            updateStatus("Tastenkürzel nicht verfügbar")
            AppLog.write("Hotkey registration failed: \(error.localizedDescription)")
            AlertPresenter.showWarning(
                title: "Tastenkürzel nicht verfügbar",
                message:
                    OpenDictateError.userMessage(for: error)
            )
            return false
        }
    }

    /// The key codes live in OpenDictateCore, which cannot see Carbon. If Apple
    /// ever changed them, the shortcuts would silently register the wrong key.
    private func verifyHotKeyConstants() {
        let matches = HotKeyShortcut.carbonConstantsMatch(
            space: UInt32(kVK_Space),
            d: UInt32(kVK_ANSI_D),
            f5: UInt32(kVK_F5),
            shift: UInt32(shiftKey),
            control: UInt32(controlKey),
            option: UInt32(optionKey)
        )
        if !matches {
            AppLog.write("WARNING: hotkey constants in OpenDictateCore no longer match Carbon")
        }
    }

    // MARK: - Dictation flow

    private func toggleRecording(target: NSRunningApplication? = nil, returnPanelFocus: Bool = false) {
        guard lifecycle.canBeginOperation else { return }
        let capturedTarget = target ?? currentFrontmostApplication()
        let now = Date()
        guard now.timeIntervalSince(lastHotKeyAt) > 0.35 else { return }
        lastHotKeyAt = now
        if flow.state.canStop {
            if returnPanelFocus { returnFocusFromPanel(to: capturedTarget) }
            stopRecording()
            return
        }
        startRecording(target: capturedTarget, returnPanelFocus: returnPanelFocus)
    }

    /// Begins preparing a dictation for `target`. Returns the operation while it
    /// prepares, or nil when nothing could start.
    @discardableResult
    private func startRecording(
        target: NSRunningApplication?, returnPanelFocus: Bool = false
    ) -> AppLifecycle.Operation? {
        guard flow.state.canStart, let operation = lifecycle.beginOperation() else { return nil }
        guard lifecycle.isCurrent(operation) else { return nil }
        if returnPanelFocus { returnFocusFromPanel(to: target) }
        Task { @MainActor in
            await prepareRecording(target: target, operation: operation)
        }
        return operation
    }

    private func stopRecording() {
        if flow.stop() { cancelAutoStop() }
    }

    private func returnFocusFromPanel(to target: NSRunningApplication?) {
        // Only an explicit panel action uses this focus-return path. Delivery
        // applies its separate activation and validation rules in PasteboardInserter.
        guard currentFrontmostApplication() == nil, let target, !target.isTerminated,
            PanelTargetPolicy.canReturnFocus(
                target: target.processIdentifier,
                latestExternal: latestExternalApplication?.processIdentifier)
        else { return }
        target.activate()
    }

    private func prepareRecording(
        target: NSRunningApplication?, operation: AppLifecycle.Operation
    ) async {
        defer { lifecycle.finish(operation) }
        guard lifecycle.isCurrent(operation), !Task.isCancelled, flow.state.canStart else { return }
        // A new attempt replaces the old one; a failure before recording keeps nothing to resend.
        attempt = nil
        indicator.canRetry = false
        guard hasUsableServer() else { return }
        let loadedOptions = await loadOptions()
        guard lifecycle.isCurrent(operation), !Task.isCancelled, flow.state.canStart else { return }
        guard let options = usableOptions(loadedOptions, for: operation) else { return }
        let translationProblem = await onDeviceTranslationProblem(options)
        guard lifecycle.isCurrent(operation), !Task.isCancelled, flow.state.canStart else { return }
        if let translationProblem {
            report(translationProblem, log: "Dictation did not start: translation on this Mac is not ready")
            return
        }
        let permitted = await AudioRecorder.requestPermission()
        guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
        guard permitted else {
            AppLog.write("Recording did not start: microphone access denied")
            updateStatus("Mikrofonzugriff fehlt – in den Systemeinstellungen erlauben")
            dictationPanel.updateFailure(
                "Mikrofonzugriff fehlt. Öffne die Systemeinstellungen und erlaube den Zugriff.")
            return
        }
        do {
            try lifecycle.commit(operation) {
                guard flow.state.canStart else { return }
                requestOptions = options
                previousApplication = target
                if try flow.start() {
                    pendingRetryFilename = nil
                    pendingRetryService = nil
                    attempt = Attempt(viaServer: options.service == .server)
                    indicator.setTranslating(options.translationTarget != nil)
                    scheduleAutoStop()
                }
            }
        } catch {
            if flow.state == .idle {
                requestOptions = nil
            }
            AppLog.write("Recording did not start: \(error.localizedDescription)")
            guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
            updateStatus(OpenDictateError.userMessage(for: error))
            dictationPanel.updateFailure(
                "Die Aufnahme konnte nicht gestartet werden. Prüfe Mikrofon und Berechtigungen.")
        }
    }

    private func refreshSavedRecordings() {
        guard !lifecycle.isTerminating else { return }
        guard snapshotTask == nil else {
            snapshotNeedsRefresh = true
            return
        }
        snapshotTask = Task { @MainActor in
            let recordings = await recordingLibrary.snapshot()
            snapshotTask = nil
            guard !Task.isCancelled, !lifecycle.isTerminating else { return }
            savedRecordings = recordings
            updateRetryOffer()
            menuBar?.refresh()
            if snapshotNeedsRefresh {
                snapshotNeedsRefresh = false
                refreshSavedRecordings()
            }
        }
    }

    private func retryLastRecording(
        filename: String, service: Settings.Service, operation: AppLifecycle.Operation
    ) async {
        defer { lifecycle.finish(operation) }
        guard lifecycle.isCurrent(operation), !Task.isCancelled, flow.state.canRetry else { return }
        guard hasUsableServer(for: service) else { return }
        let loadedOptions = await loadOptions(service: service)
        guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
        guard let options = usableOptions(loadedOptions, for: operation) else { return }
        let translationProblem = await onDeviceTranslationProblem(options)
        guard lifecycle.isCurrent(operation), !Task.isCancelled, flow.state.canRetry else { return }
        if let translationProblem {
            report(translationProblem, log: "Saved recording not resent: translation on this Mac is not ready")
            return
        }
        let target = currentFrontmostApplication()
        let loaded = await recordingLibrary.load(filename: filename)
        guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
        guard let payload = loaded else {
            updateStatus("Diese Aufnahme kann nicht nochmal gesendet werden")
            refreshSavedRecordings()
            return
        }
        lifecycle.commit(operation) {
            guard flow.state.canRetry else { return }
            requestOptions = options
            previousApplication = target
            if flow.retry(payload) {
                if service == .openAI, Config.settings.service == .server {
                    AppLog.write("Saved recording resent to OpenAI once")
                }
                attempt = Attempt(recording: filename, viaServer: options.service == .server)
                indicator.canRetry = false
                indicator.setTranslating(options.translationTarget != nil)
            }
        }
    }

    /// Host only, never path or key.
    private static var serviceDescription: String {
        if Config.settings.service == .onThisMac {
            return "on this Mac (TinyASR-DACH v2, no key)"
        }
        guard let endpoint = Config.settings.endpoint else { return "invalid custom address" }
        if endpoint.isOpenAI { return endpoint.host }
        return "custom \(endpoint.host)\(endpoint.isLoopback ? " (this Mac, no key)" : "")"
    }

    private static var localServerReadyMessage: String {
        if Config.settings.service == .onThisMac {
            return "TinyASR DACH v2 schreibt direkt auf diesem Mac — kein Schlüssel nötig."
        }
        return "Dein Server auf diesem Mac braucht keinen Schlüssel."
    }

    /// Only a valid remote server needs a key; on-device TinyASR and local servers
    /// never wait for one unless cloud translation via OpenAI is explicitly enabled.
    private static var needsAPIKey: Bool {
        let settings = Config.settings
        if settings.service == .onThisMac {
            return settings.translationTarget != nil && settings.translationEngine == .service
        }
        return settings.endpoint?.isLoopback == false
    }

    /// Missing languages for translating on this Mac stop before recording or
    /// resending, so no audio is transcribed and paid for only to fail
    /// afterwards. With automatic language the source is known only from the
    /// transcript, so the translation itself checks the pair then.
    private func onDeviceTranslationProblem(_ options: TranscriptionOptions) async -> OpenDictateError? {
        guard options.translationEngine == .device, let target = options.translationTarget else { return nil }
        guard OnDeviceTranslator.isSupported else { return .translationUnavailable }
        guard let language = options.language else { return nil }
        switch await OnDeviceTranslator.readiness(into: target, dictationLanguage: language) {
        case .ready: return nil
        case .needsLanguages: return .translationLanguagesMissing
        case .unavailable: return .translationUnavailable
        }
    }

    private func report(_ problem: OpenDictateError, log: String) {
        AppLog.write(log)
        let message = problem.errorDescription ?? ""
        updateStatus(message)
        dictationPanel.updateFailure(message)
        indicator.showProblem(message)
    }

    /// An invalid configured address stops before the key or microphone is
    /// asked for; neither would help.
    private func hasUsableServer(for service: Settings.Service? = nil) -> Bool {
        let effective = service ?? Config.settings.service
        if effective == .onThisMac {
            guard TinyAsrTranscriber.isModelInstalled() else {
                let message =
                    "Das lokale Sprachmodell (TinyASR DACH · 31 MB) fehlt auf diesem Mac. "
                    + "Wähl unter Dienst OpenAI oder einen eigenen Server."
                AppLog.write("Dictation did not start: local TinyASR model missing")
                updateStatus(message)
                dictationPanel.updateFailure(message)
                indicator.showProblem(message)
                return false
            }
            return true
        }
        guard Config.settings.endpoint(for: effective) == nil else { return true }
        AppLog.write("Dictation did not start: invalid custom server address")
        let message = OpenDictateError.invalidServerAddress.errorDescription ?? ""
        updateStatus(message)
        dictationPanel.updateFailure(message)
        indicator.showProblem(message)
        return false
    }

    /// Reads the key once per attempt, off the main actor: any Keychain read can
    /// wait for a macOS access prompt, and in a signed build it also starts the
    /// helper process (bounded by `KeychainBridge.timeout`).
    private func loadOptions(service: Settings.Service? = nil) async -> Result<TranscriptionOptions, any Error> {
        // A pending launch check must not overwrite what this attempt finds.
        apiKeyPresenceTask?.cancel()
        apiKeyPresenceTask = nil
        return await Task.detached(priority: .userInitiated) {
            Result<TranscriptionOptions, any Error> { try TranscriptionOptions.current(service: service) }
        }.value
    }

    /// Shows what the user must fix before this attempt can run; nil stops it.
    private func usableOptions(
        _ loaded: Result<TranscriptionOptions, any Error>, for operation: AppLifecycle.Operation
    ) -> TranscriptionOptions? {
        switch loaded {
        case .success(let options):
            return showAPIKey(available: true, for: operation) ? options : nil
        case .failure(let error):
            switch error as? OpenDictateError {
            case .missingAPIKey?:
                _ = showAPIKey(available: false, for: operation)
            case .unusableTranscriptionModel?:
                // The key was read before the model was checked.
                guard showAPIKey(available: true, for: operation) else { return nil }
                warnAboutUnusableModelIfNeeded()
            default:
                guard lifecycle.isCurrent(operation) else { return nil }
                updateStatus(OpenDictateError.userMessage(for: error))
            }
            return nil
        }
    }

    private func showAPIKey(available: Bool, for operation: AppLifecycle.Operation) -> Bool {
        guard lifecycle.isCurrent(operation) else { return false }
        if available {
            if apiKeyNeedsSetup { menuBar?.updateStatus("Bereit") }
            apiKeyNeedsSetup = false
            dictationPanel.updateAPIKeySetup(
                needsSetup: false,
                message: Self.needsAPIKey ? "Der API-Schlüssel ist verfügbar." : Self.localServerReadyMessage)
            menuBar?.refresh()
            return true
        }
        menuBar?.updateStatus("API-Schlüssel nicht verfügbar")
        let message =
            "OpenDictate kommt nicht an deinen API-Schlüssel. "
            + "Richte ihn über „API-Schlüssel einrichten“ neu ein."
        dictationPanel.updateAPIKeySetup(needsSetup: true, message: apiKeyNeedsSetup ? nil : message)
        apiKeyNeedsSetup = true
        indicator.canRetry = false
        indicator.showProblem("Der API-Schlüssel fehlt. Richte ihn im Menü unter „API-Schlüssel einrichten“ ein.")
        menuBar?.refresh()
        return false
    }

    private func checkAPIKeySetupAtLaunch() {
        let needsKey = Self.needsAPIKey
        apiKeyPresenceTask = Task { @MainActor [weak self] in
            let needsSetup = await Task.detached(priority: .utility) {
                needsKey && KeychainAPIKeyStore.needsSetup
            }.value
            guard let self, !Task.isCancelled, lifecycle.acceptsActions else { return }
            apiKeyPresenceTask = nil
            apiKeyNeedsSetup = needsSetup
            menuBar?.refresh()
            if needsSetup {
                menuBar?.updateStatus("API-Schlüssel einrichten")
                dictationPanel.updateAPIKeySetup(needsSetup: true)
            } else {
                if !Config.settings.hasStoredTrigger, flow.state == .idle, let operation = lifecycle.beginOperation() {
                    defer { lifecycle.finish(operation) }
                    askForTrigger(operation: operation)
                }
                requestAccessibilityPermissionIfNeeded()
            }
        }
    }

    private func scheduleAutoStop() {
        cancelAutoStop()
        autoStopTask = Task { @MainActor [weak self] in
            let start = ContinuousClock.now
            while !Task.isCancelled {
                guard let self, flow.state == .recording else { return }
                let elapsed = start.duration(to: .now)
                let seconds = Double(elapsed.components.seconds) + Double(elapsed.components.attoseconds) / 1e18
                let level = recorder.level()
                menuBar?.updateState(.recording, elapsed: seconds, level: level)
                dictationPanel.updateRecording(elapsed: seconds, level: level)
                indicator.updateRecording(elapsed: seconds)
                if seconds >= Config.maximumRecordingDuration {
                    stopRecordingAutomatically()
                    return
                }
                do { try await Task.sleep(for: .milliseconds(200)) } catch { return }
            }
        }
    }

    private func cancelAutoStop() {
        autoStopTask?.cancel()
        autoStopTask = nil
    }

    private func stopRecordingAutomatically() {
        lifecycle.automaticStop { [weak self] in _ = self?.flow.stop() }
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        let result = lifecycle.requestTermination(
            hasActiveDictation: flow.state != .idle,
            confirm: AlertPresenter.confirmQuitWithActiveDictation,
            cancel: {
                self.cancelAutoStop()
                self.flow.cancel()
                return self.flow.task
            }, reply: { sender.reply(toApplicationShouldTerminate: true) })
        if lifecycle.isTerminating { stopBackgroundCallbacks() }
        switch result {
        case .now: return .terminateNow
        case .later: return .terminateLater
        case .cancel: return .terminateCancel
        }
    }

    private func stopBackgroundCallbacks() {
        cancelAutoStop()
        retentionTask?.cancel()
        retentionTask = nil
        apiKeyPresenceTask?.cancel()
        apiKeyPresenceTask = nil
        snapshotTask?.cancel()
        snapshotTask = nil
        snapshotNeedsRefresh = false
        pendingRetryFilename = nil
        pendingRetryService = nil
        recorder.onUnexpectedStop = nil
        stopModifierMonitor()
    }

    func applicationWillTerminate(_ notification: Notification) {
        lifecycle.finishTermination()
        stopBackgroundCallbacks()
        NSWorkspace.shared.notificationCenter.removeObserver(self)
        flow.clearLastTranscript()
    }

    @objc private func applicationActivated(_ notification: Notification) {
        guard !lifecycle.isTerminating,
            let app = notification.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication,
            app.processIdentifier != ProcessInfo.processInfo.processIdentifier
        else { return }
        latestExternalApplication = app
    }

    private func currentFrontmostApplication() -> NSRunningApplication? {
        let currentPID = ProcessInfo.processInfo.processIdentifier
        let app = NSWorkspace.shared.frontmostApplication
        return app?.processIdentifier == currentPID ? nil : app
    }

    private func requestAccessibilityPermissionIfNeeded() {
        guard lifecycle.acceptsActions, flow.state == .idle,
            Config.settings.autoPaste || Config.trigger.needsAccessibility, !AXIsProcessTrusted()
        else {
            return
        }
        AXIsProcessTrustedWithOptions(["AXTrustedCheckOptionPrompt": true] as CFDictionary)
    }

    /// OPENAI_TRANSCRIBE_MODEL accepts anything, so catch the one mistake that
    /// would otherwise only surface as an API error after the first dictation.
    private func warnAboutUnusableModelIfNeeded() {
        guard Config.settings.service != .onThisMac else { return }
        guard let reason = Config.model.uploadRejectionReason else { return }
        AppLog.write("Configured model is not usable: \(reason.replacingOccurrences(of: "\n", with: " "))")
        AlertPresenter.showWarning(title: "Dieses Modell funktioniert nicht", message: reason)
    }

    private func updateStatus(_ value: String) {
        guard !lifecycle.isTerminating else { return }
        menuBar?.updateStatus(value)
        dictationPanel.setStatus(value)
    }

    private func setAPIKey() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        apiKeyPresenceTask?.cancel()
        apiKeyPresenceTask = nil
        Task { @MainActor in
            // The modal runs a nested event loop; a hotkey must not start a dictation
            // while credential setup has temporarily moved focus away from its target.
            defer {
                lifecycle.finish(operation)
                if !lifecycle.isTerminating { menuBar?.refresh() }
            }
            await setAPIKey(operation: operation)
        }
    }

    /// Keychain reads and writes can wait for the helper process or a macOS
    /// prompt, so they run off the main actor; the dialog and all UI stay here.
    private func setAPIKey(operation: AppLifecycle.Operation) async {
        // Only a masked hint reaches the dialog, never the stored key.
        let stored = await Task.detached(priority: .userInitiated) { () -> APIKeyEntry.Stored in
            switch KeychainAPIKeyStore.stored() {
            case .present(let key): .readable(hint: APIKeyEntry.maskedHint(for: key))
            case .missing: .missing
            case .unreadable: .unreadable
            }
        }.value
        guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
        let settingUp = stored.hint == nil || dictationPanel.display == .setup
        if settingUp {
            apiKeyNeedsSetup = true
            dictationPanel.updateAPIKeySetup(needsSetup: true)
        }
        let entered = AlertPresenter.promptForAPIKey(stored: stored)
        guard lifecycle.isCurrent(operation) else { return }
        guard let entered else {
            if settingUp {
                dictationPanel.updateAPIKeySetup(
                    needsSetup: true,
                    message:
                        "Einrichtung abgebrochen. Mit „API-Schlüssel einrichten“ "
                        + "machst du jederzeit weiter.")
            }
            return
        }
        let key: String
        switch APIKeyEntry.decision(for: entered, hasStoredKey: stored != .missing) {
        case .empty:
            if settingUp {
                dictationPanel.updateAPIKeySetup(
                    needsSetup: true, message: "Das Feld war leer. Füge deinen API-Schlüssel von OpenAI ein.")
            }
            AlertPresenter.showWarning(title: "Kein API-Schlüssel gespeichert", message: "Das Feld war leer.")
            return
        case .keep:
            // An empty field never deletes or rewrites the stored key.
            guard stored != .unreadable else {
                AppLog.write("API key left unchanged; it could not be read")
                menuBar?.updateStatus("API-Schlüssel unverändert")
                if settingUp {
                    dictationPanel.updateAPIKeySetup(
                        needsSetup: true,
                        message:
                            "Dein gespeicherter Schlüssel ließ sich gerade nicht lesen. Prüf die Abfrage von macOS "
                            + "oder gib ihn über „API-Schlüssel einrichten“ neu ein.")
                }
                return
            }
            AppLog.write("API key left unchanged")
            apiKeyIsReady(status: "API-Schlüssel unverändert", settingUp: settingUp, operation: operation)
            return
        case .save(let value):
            key = value
        }
        let saved = await Task.detached(priority: .userInitiated) {
            Result<KeychainAPIKeyStore.SaveResult, any Error> { try KeychainAPIKeyStore.save(key) }
        }.value
        guard lifecycle.isCurrent(operation) else { return }
        switch saved {
        case .success(let result):
            AppLog.write("API key saved to Keychain")
            if case .savedWithLegacyCleanupPending(let status) = result {
                AppLog.write("API key legacy cleanup pending: \(status)")
            }
            apiKeyIsReady(status: "API-Schlüssel gespeichert", settingUp: settingUp, operation: operation) {
                guard case .savedWithLegacyCleanupPending = result else { return true }
                AlertPresenter.showWarning(
                    title: "API-Schlüssel gespeichert",
                    message:
                        "Dein neuer Schlüssel ist gespeichert. Der alte Eintrag im Schlüsselbund "
                        + "ließ sich noch nicht entfernen. Gib den Schlüssel beim nächsten Einrichten "
                        + "einfach nochmal ein, dann versucht OpenDictate es wieder.")
                return lifecycle.isCurrent(operation)
            }
        case .failure(let error):
            AppLog.write("Could not save API key: \(error.localizedDescription)")
            if settingUp {
                dictationPanel.updateAPIKeySetup(
                    needsSetup: true,
                    message:
                        "Der Schlüssel konnte nicht gespeichert werden. "
                        + "Über „API-Schlüssel einrichten“ kannst du es nochmal versuchen.")
            }
            AlertPresenter.showWarning(
                title: "API-Schlüssel konnte nicht gespeichert werden",
                message: OpenDictateError.userMessage(for: error))
        }
    }

    /// A stored key, new or kept, ends setup. `beforeFollowUp` may show a
    /// modal and returns false when the operation is no longer current.
    private func apiKeyIsReady(
        status: String, settingUp: Bool, operation: AppLifecycle.Operation, beforeFollowUp: () -> Bool = { true }
    ) {
        apiKeyNeedsSetup = false
        menuBar?.updateStatus(status)
        if settingUp { dictationPanel.updateAPIKeySetup(needsSetup: false) }
        // A resend that stopped for the missing key can be offered again.
        updateRetryOffer()
        guard beforeFollowUp() else { return }
        if settingUp, !Config.settings.hasStoredTrigger { askForTrigger(operation: operation) }
        requestAccessibilityPermissionIfNeeded()
    }

    private func deleteSavedRecordings() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        let count = FailedRecordingStore.storedFileCount
        guard count > 0, AlertPresenter.confirmDeleteSavedRecordings(count: count),
            lifecycle.isCurrent(operation)
        else { return }
        let removed = FailedRecordingStore.removeAll()
        refreshSavedRecordings()
        updateStatus(
            removed == count ? "Gesicherte Aufnahmen gelöscht" : "Einige Aufnahmen konnten nicht gelöscht werden")
        AppLog.write("User deleted \(removed) of \(count) saved recording(s)")
    }
}

// MARK: - MenuBarControllerDelegate

extension AppDelegate: MenuBarControllerDelegate {
    func menuBarDidConfigureShortcut() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        if let shortcut = ShortcutCaptureView.prompt(), lifecycle.isCurrent(operation) {
            applyTrigger(.combination(shortcut), operation: operation)
            menuBar?.refresh()
        }
    }

    func menuBarDidConfigureVocabulary() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        guard let value = AlertPresenter.promptForVocabulary(initialValue: Config.prompt),
            lifecycle.isCurrent(operation)
        else { return }
        guard value.count <= 2000 else {
            updateStatus("Vokabular nicht gespeichert: maximal 2.000 Zeichen")
            return
        }
        Config.settings.prompt = value
        updateStatus("Vokabular gespeichert")
    }

    func menuBarDidConfigureCustomServer() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        let settings = Config.settings
        let current = AlertPresenter.CustomServer(
            address: settings.serverAddress ?? "",
            transcriptionModel: settings.serverModel == .default ? "" : settings.serverModel.rawValue,
            translationModel: settings.serverTranslationModel == Translation.defaultModel
                ? "" : settings.serverTranslationModel)
        guard let value = AlertPresenter.promptForCustomServer(initialValue: current), lifecycle.isCurrent(operation)
        else { return }
        // Validate everything before saving anything, so a typo keeps the
        // previous working configuration.
        for model in [value.transcriptionModel, value.translationModel] where !model.isEmpty {
            guard ModelName.isValid(model) else {
                updateStatus("Eigener Server nicht gespeichert: ungültiger Modellname")
                return
            }
        }
        guard settings.setServerAddress(value.address) else {
            updateStatus("Eigener Server nicht gespeichert: nur https:// oder http:// auf diesem Mac")
            return
        }
        settings.serverModel =
            value.transcriptionModel.isEmpty ? .default : TranscriptionModel(rawValue: value.transcriptionModel)
        settings.serverTranslationModel = value.translationModel
        let status: String
        if settings.service == .server {
            status = "Eigener Server gespeichert, er schreibt jetzt"
        } else if settings.serverAddress == nil {
            status = "OpenAI als Dienst gespeichert"
        } else {
            status = "Eigener Server gespeichert, es schreibt weiter OpenAI"
        }
        applyServiceChange(status: status)
    }

    /// Follow-up after the service, its address or its models changed.
    private func applyServiceChange(status: String) {
        AppLog.write("Service changed to \(Self.serviceDescription); model \(Config.model.rawValue)")
        warnAboutUnusableModelIfNeeded()
        // The offer to send to OpenAI instead only makes sense while the own server writes.
        updateRetryOffer()
        updateStatus(status)
        checkAPIKeyRequirement()
        if menuBar?.hasVisibleSettings == true { menuBar?.showSettings() }
    }

    /// Re-evaluates the setup reminder after the server changed; the
    /// Keychain presence check stays off the main thread. When this ends the
    /// first-run key setup, onboarding continues as after saving a key.
    private func checkAPIKeyRequirement() {
        let needsKey = Self.needsAPIKey
        let wasSettingUp = apiKeyNeedsSetup
        apiKeyPresenceTask?.cancel()
        apiKeyPresenceTask = Task { @MainActor [weak self] in
            let needsSetup = await Task.detached(priority: .utility) {
                needsKey && KeychainAPIKeyStore.needsSetup
            }.value
            guard let self, !Task.isCancelled, lifecycle.acceptsActions else { return }
            apiKeyPresenceTask = nil
            apiKeyNeedsSetup = needsSetup
            dictationPanel.updateAPIKeySetup(
                needsSetup: needsSetup, message: needsKey ? nil : Self.localServerReadyMessage)
            menuBar?.refresh()
            guard wasSettingUp, !needsSetup else { return }
            if !Config.settings.hasStoredTrigger, flow.state == .idle, let operation = lifecycle.beginOperation() {
                defer { lifecycle.finish(operation) }
                askForTrigger(operation: operation)
            }
            requestAccessibilityPermissionIfNeeded()
        }
    }

    func menuBarDidCancel(discard: Bool) {
        lifecycle.cancelDictation {
            pendingRetryFilename = nil
            pendingRetryService = nil
            flow.cancel(discardRecording: discard)
        }
    }
    func menuBarDidCopyLastText() {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        _ = flow.copyLastTranscript()
    }
    func menuBarDidClearLastText() {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        flow.clearLastTranscript()
        dictationPanel.clearText()
    }
    func menuBarDidToggleAutoPaste() {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        Config.settings.autoPaste.toggle()
        if menuBar?.hasVisibleSettings == true { menuBar?.showSettings() }
        requestAccessibilityPermissionIfNeeded()
    }
    var menuBarRecordings: [SavedRecording] { savedRecordings }
    func menuBarDidRetry(filename: String) { proposeRetry(filename: filename) }
    func menuBarDidDelete(filename: String) {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        Task { @MainActor in
            defer { lifecycle.finish(operation) }
            guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
            guard AlertPresenter.confirmDeleteSavedRecordings(count: 1), lifecycle.isCurrent(operation) else { return }
            await recordingLibrary.delete(filename: filename)
            guard lifecycle.isCurrent(operation), !Task.isCancelled else { return }
            refreshSavedRecordings()
        }
    }
    var menuBarState: DictationState { flow.state }
    var menuBarHasTranscript: Bool { flow.lastTranscript != nil }
    var menuBarAutoPaste: Bool { Config.settings.autoPaste }
    var menuBarNeedsAPIKeySetup: Bool { apiKeyNeedsSetup }

    func menuBarDidTriggerToggleRecording() {
        guard lifecycle.acceptsActions else { return }
        AppLog.write("Start/Stop Recording selected from menu")
        toggleRecording()
    }

    func menuBarDidTriggerRetry() {
        proposeRetry()
    }

    func menuBarDidTriggerDeleteSavedRecordings() {
        deleteSavedRecordings()
    }

    func menuBarDidTriggerSetAPIKey() {
        guard flow.state == .idle else { return }
        setAPIKey()
    }

    func menuBarDidSelect(trigger: RecordingTrigger) {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        if trigger.needsAccessibility, !ModifierKeyMonitor.hasPermission {
            // Switching now would leave no working key until the permission arrives.
            AlertPresenter.explainMissingKeyPermission(for: trigger, keeping: Config.trigger)
            return
        }
        applyTrigger(trigger, operation: operation)
    }

    private func applyTrigger(_ trigger: RecordingTrigger, operation: AppLifecycle.Operation) {
        guard trigger != Config.trigger else { return }
        if activateTrigger(trigger, announce: false), lifecycle.isCurrent(operation) {
            Config.settings.trigger = trigger
            dictationPanel.setShortcut(trigger.displayName)
            AppLog.write("Recording trigger changed to \(trigger.displayName)")
        }
    }

    /// First-launch question. Closing it keeps and stores the current trigger,
    /// so it is asked only once.
    private func askForTrigger(operation: AppLifecycle.Operation) {
        let previous = Config.trigger
        let tester = ShortcutSetupPrompt.Tester(
            arm: { [unowned self] trigger, arrived in armForTest(trigger, arrived: arrived) },
            disarm: { [unowned self] in
                testMonitor?.stop()
                testMonitor = nil
                // The check may have borrowed the hotkey manager; give it back.
                switch Config.trigger {
                case .combination(let shortcut): registerHotKey(announce: false, shortcut: shortcut)
                case .modifierKey: hotKey.unregisterCurrent()
                }
            })
        let keyboards = KeyboardInventory.connectedKeyboards()
        let recommended = ModifierKey.recommended(for: keyboards)
        let devices = keyboards.map {
            "\(String($0.vendorID, radix: 16)):\(String($0.productID, radix: 16))\($0.isBuiltIn ? " built-in" : "")"
        }
        AppLog.write(
            "Shortcut recommendation: \(recommended.rawValue) for keyboards [\(devices.joined(separator: ", "))]")
        let chosen = ShortcutSetupPrompt.run(tester: tester, recommended: recommended)
        guard lifecycle.isCurrent(operation) else { return }
        guard let chosen, chosen != previous else {
            Config.settings.trigger = previous
            AppLog.write("First-launch shortcut question closed; keeping \(previous.displayName)")
            return
        }
        applyTrigger(chosen, operation: operation)
        if Config.trigger != chosen {
            // Activation failed and already explained itself; keep the previous one.
            Config.settings.trigger = previous
        }
        menuBar?.refresh()
    }

    /// Listens for `trigger` without starting a dictation. A combination is
    /// registered on the real hotkey manager so a conflict shows up exactly as
    /// it would in daily use.
    private func armForTest(
        _ trigger: RecordingTrigger, arrived: @escaping () -> Void
    ) -> ShortcutSetupPrompt.ArmResult {
        testMonitor?.stop()
        testMonitor = nil
        switch trigger {
        case .combination(let shortcut):
            do {
                try hotKey.register(shortcut) { MainActor.assumeIsolated { arrived() } }
                return .listening
            } catch {
                AppLog.write("Shortcut check could not register: \(error.localizedDescription)")
                return .failed("Diese Kombination ist belegt oder nicht verfügbar.")
            }
        case .modifierKey(let key):
            let monitor = ModifierKeyMonitor(key: key) { _ in }
            // This window's own events arrive even without the permission; only
            // count a press once other apps would deliver it too.
            monitor.onPress = { if ModifierKeyMonitor.hasPermission { arrived() } }
            guard monitor.start() else { return .failed("OpenDictate kann diese Taste gerade nicht überwachen.") }
            testMonitor = monitor
            guard ModifierKeyMonitor.hasPermission else {
                ModifierKeyMonitor.requestPermission()
                return .needsPermission
            }
            return .listening
        }
    }

    /// The model menu lists OpenAI models; the own server's model is set
    /// with its address.
    func menuBarDidSelect(model: TranscriptionModel) {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        guard model != Config.settings.model else { return }
        Config.settings.model = model
        AppLog.write("Transcription model changed to \(model.rawValue)")
    }

    func menuBarDidSelect(service: Settings.Service) {
        guard flow.state == .idle, let operation = lifecycle.beginOperation() else { return }
        defer { lifecycle.finish(operation) }
        let settings = Config.settings
        guard service != settings.service else { return }
        if service == .onThisMac, !TinyAsrTranscriber.isModelInstalled() {
            updateStatus("TinyASR DACH (31 MB) ist auf diesem Mac noch nicht installiert")
            return
        }
        guard settings.select(service) else {
            updateStatus("Richte zuerst unter Erweitert → Eigener Server eine Adresse ein")
            return
        }
        if service == .onThisMac {
            TinyAsrTranscriber.warmInBackground()
        }
        let statusMessage =
            switch service {
            case .onThisMac: "TinyASR DACH (31 MB) schreibt jetzt direkt auf diesem Mac"
            case .openAI: "OpenAI schreibt jetzt"
            case .server: "Dein eigener Server schreibt jetzt"
            }
        applyServiceChange(status: statusMessage)
    }

    func menuBarDidSelect(language: String?) {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        guard language != Config.language else { return }
        Config.settings.language = language
        AppLog.write("Transcription language changed to \(language ?? "auto")")
    }

    func menuBarDidSelect(translationTarget: String?) {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        guard translationTarget != Config.settings.translationTarget else { return }
        Config.settings.translationTarget = translationTarget
        AppLog.write("Translation target changed to \(translationTarget ?? "off")")
        checkTranslationOnThisMac()
    }

    func menuBarDidSelect(translationEngine: Settings.TranslationEngine) {
        guard lifecycle.canBeginOperation, flow.state == .idle else { return }
        guard translationEngine != Config.settings.translationEngine else { return }
        guard translationEngine == .service || OnDeviceTranslator.isSupported else {
            updateStatus(OpenDictateError.translationUnavailable.errorDescription ?? "")
            return
        }
        Config.settings.translationEngine = translationEngine
        AppLog.write("Translation engine changed to \(translationEngine.rawValue)")
        checkTranslationOnThisMac()
    }

    /// Says right after the choice what translating on this Mac still needs,
    /// instead of only at the next dictation.
    private func checkTranslationOnThisMac() {
        let settings = Config.settings
        guard settings.translationEngine == .device, let target = settings.translationTarget else { return }
        let language = Config.language
        Task { @MainActor in
            let readiness = await OnDeviceTranslator.readiness(into: target, dictationLanguage: language)
            guard Config.settings.translationEngine == .device, Config.settings.translationTarget == target else {
                return
            }
            AppLog.write("Translation on this Mac for \(target): \(readiness)")
            switch readiness {
            case .ready: break
            case .needsLanguages:
                if AlertPresenter.offerTranslationLanguages() { SystemSettings.openTranslationLanguages() }
            case .unavailable:
                AlertPresenter.showWarning(
                    title: "Übersetzen auf dem Mac geht hier nicht",
                    message: OpenDictateError.translationUnavailable.errorDescription ?? "")
            }
        }
    }

    func menuBarDidSelect(indicatorStyle: IndicatorStyle) {
        guard indicatorStyle != Config.settings.indicatorStyle else { return }
        Config.settings.indicatorStyle = indicatorStyle
        AppLog.write("Indicator style changed to \(indicatorStyle.rawValue)")
    }

    func menuBarDidShowLastText() {
        guard lifecycle.acceptsActions, flow.state == .idle, let text = flow.lastTranscript else { return }
        dictationPanel.presentLastText(text)
    }

    var menuBarIndicatorStyle: IndicatorStyle { Config.settings.indicatorStyle }
    var menuBarStateWord: String {
        if indicator.phase != .closed { return indicator.phase.word }
        return apiKeyNeedsSetup ? "Einrichten" : "Bereit"
    }
    var menuBarTrigger: RecordingTrigger { Config.trigger }
    var menuBarModel: TranscriptionModel { Config.settings.model }
    var menuBarService: Settings.Service { Config.settings.service }
    /// Host of the own server for the menu; nil while none is set up.
    var menuBarServerHost: String? {
        Config.settings.serverAddress.map { ServiceEndpoint($0)?.host ?? "ungültige Adresse" }
    }
    var menuBarLanguage: String? { Config.language }
    var menuBarTranslationTarget: String? { Config.settings.translationTarget }
    var menuBarTranslationEngine: Settings.TranslationEngine { Config.settings.translationEngine }
    var menuBarCanTranslateOnDevice: Bool { OnDeviceTranslator.isSupported }
    var menuBarHasLocalTinyAsr: Bool { TinyAsrTranscriber.isModelInstalled() }
}
