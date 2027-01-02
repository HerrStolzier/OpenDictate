import OpenDictateCore
import PhotosUI
import SwiftUI
import UIKit

/// Recognition, API key, translation and the custom server. Empty fields
/// mean the default.
struct SettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @AppStorage(AppSettings.recognitionKey) private var recognition = ""
    @AppStorage(AppSettings.translationTargetKey) private var translationTarget = ""
    @AppStorage(AppSettings.translationEngineKey) private var translationEngine = ""
    @AppStorage(AppSettings.serverAddressKey) private var serverAddress = ""
    @AppStorage(AppSettings.transcriptionModelKey) private var transcriptionModel = ""
    @AppStorage(AppSettings.translationModelKey) private var translationModel = ""
    @AppStorage(AppSettings.vocabularyPromptKey) private var vocabularyPrompt = KeyboardBridge().personalVocabulary
    @State private var warmDuration = KeyboardBridge().warmDuration
    @State private var oneHandedMode = KeyboardBridge().oneHandedMode
    @State private var swipeTyping = KeyboardBridge().swipeTypingEnabled
    @State private var doubleSpacePeriod = KeyboardBridge().doubleSpacePeriod
    @State private var learnsTyping = KeyboardBridge().learnsTyping
    @State private var backsUpTyping = KeyboardBridge().backsUpTyping
    @State private var learnedTaps = KeyboardBridge().typingModel.tapCount
    @State private var hasLearnedCorrections =
        !KeyboardBridge().suppressedPairsTSV.isEmpty || !KeyboardBridge().dictationReplacementsTSV.isEmpty
    @State private var onlineGifSearch = KeyboardBridge().onlineGifSearchEnabled
    @State private var customStickerCount = KeyboardBridge().listCustomStickerFiles().count
    @State private var pickedStickerItem: PhotosPickerItem?
    @State private var keyInput = ""
    @State private var hasKey = KeychainStore.apiKey() != nil
    @State private var keyRefused = false
    /// nil while the check runs.
    @State private var onDevice: OnDeviceTranscriber.Readiness?
    @State private var language: Locale?
    @State private var loadFailed = false
    /// nil while the check runs.
    @State private var translationReadiness: OnDeviceTranslator.Readiness?
    /// Set to ask iOS for the languages; cleared when it answered.
    @State private var translationDownload: String?

    var body: some View {
        NavigationStack {
            Form {
                recognitionSection
                vocabularySection
                keyboardSection
                keySection
                translationSection
                serverSection
                aboutSection
            }
            .navigationTitle(L10n.pick("Settings", "Einstellungen"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.pick("Done", "Fertig")) { dismiss() }
                }
            }
        }
    }

    private var recognitionSection: some View {
        Section {
            Picker(L10n.pick("Recognition", "Erkennung"), selection: $recognition) {
                engineOptions
                Text(L10n.pick("TinyASR DACH (31 MB)", "TinyASR DACH (31 MB)")).tag(Engine.tinyAsr.rawValue)
                Text(verbatim: "Parakeet").tag(Engine.parakeet.rawValue)
            }
            .accessibilityIdentifier("recognition")
            if recognition == Engine.onDevice.rawValue {
                onDeviceState
            } else if recognition == Engine.tinyAsr.rawValue {
                tinyAsrState
            } else if recognition == Engine.parakeet.rawValue {
                parakeetState
            }
        } header: {
            Text(L10n.pick("Recognition", "Erkennung"))
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                if recognition == Engine.parakeet.rawValue, ParakeetModel.shared.failed {
                    Text(
                        L10n.pick(
                            "The model could not be loaded. Check your connection, keep the app open and try again.",
                            "Das Modell ließ sich nicht laden. Prüf deine Verbindung, lass die App offen und "
                                + "versuch es nochmal.")
                    )
                    .foregroundStyle(.red)
                } else if loadFailed, recognition == Engine.onDevice.rawValue {
                    Text(
                        L10n.pick(
                            "The language could not be loaded. Check your connection and try again.",
                            "Die Sprache ließ sich nicht laden. Prüf deine Verbindung und versuch es nochmal.")
                    )
                    .foregroundStyle(.red)
                }
                Text(recognitionNote)
            }
        }
        .task(id: recognition) { await checkOnDevice() }
    }

    private var recognitionNote: String {
        switch Engine(rawValue: recognition) ?? .service {
        case .service:
            L10n.pick(
                "The recording goes to \(AppSettings.serviceName). Change the server below.",
                "Die Aufnahme geht an \(AppSettings.serviceName). Den Server stellst du unten ein.")
        case .onDevice:
            L10n.pick(
                "Free and offline with Apple's speech recognition: the recording stays on this iPhone.",
                "Kostenlos und offline mit Apples Spracherkennung: Die Aufnahme bleibt auf diesem iPhone.")
        case .tinyAsr:
            L10n.pick(
                "Free and instant offline with OpenDictate TinyASR-DACH v2 (31 MB, Apache 2.0, with live word "
                    + "preview): the recording stays on this iPhone.",
                "Kostenlos und sofort offline mit OpenDictate TinyASR-DACH v2 (31 MB, Apache 2.0, mit Live-"
                    + "Wortvorschau): Die Aufnahme bleibt auf diesem iPhone.")
        case .parakeet:
            L10n.pick(
                "A trial: free and offline with NVIDIA's Parakeet model, the recording stays on this iPhone. "
                    + "The model (about 500 MB, CC BY 4.0) comes once from Hugging Face.",
                "Eine Probe: kostenlos und offline mit NVIDIAs Parakeet-Modell, die Aufnahme bleibt auf diesem "
                    + "iPhone. Das Modell (etwa 500 MB, CC BY 4.0) kommt einmalig von Hugging Face.")
        }
    }

    @ViewBuilder private var tinyAsrState: some View {
        if TinyAsrTranscriber.isInstalled {
            LabeledContent(
                L10n.pick("Model", "Modell"),
                value: TinyAsrTranscriber.isBundled
                    ? L10n.pick("Ready (built in · 31 MB)", "Bereit (enthalten · 31 MB)")
                    : L10n.pick("Ready (31 MB)", "Bereit (31 MB)"))
        } else {
            Text(
                L10n.pick(
                    "TinyASR-DACH v2 is not bundled in this build yet. Choose Parakeet or On this iPhone above.",
                    "TinyASR-DACH v2 ist in diesem Build noch nicht enthalten. Wähl oben Parakeet oder Auf diesem iPhone."
                )
            )
            .foregroundStyle(.secondary)
        }
    }

    @ViewBuilder private var parakeetState: some View {
        let model = ParakeetModel.shared
        if let progress = model.progress {
            ProgressView(value: progress) {
                Text(
                    L10n.pick(
                        "Loading the model, keep the app open …", "Modell wird geladen, lass die App offen …"))
            }
        } else if model.isInstalled {
            LabeledContent(L10n.pick("Model", "Modell"), value: L10n.pick("Ready", "Bereit"))
            // The way back when a dictation reports that the model did not work.
            Button(L10n.pick("Load the model again", "Modell neu laden")) { model.install(again: true) }
                .disabled(DictationRunner.shared.isBusy)
        } else {
            Button(L10n.pick("Load model (once, about 500 MB)", "Modell laden (einmalig, etwa 500 MB)")) {
                model.install()
            }
        }
    }

    @ViewBuilder private var onDeviceState: some View {
        switch onDevice {
        case nil:
            ProgressView()
        case .unavailable:
            Text(
                L10n.pick(
                    "Not on this iPhone: it needs iOS 26 and a supported language. Choose the service above.",
                    "Geht auf diesem iPhone nicht: Es braucht iOS 26 und eine unterstützte Sprache. "
                        + "Wähl oben den Dienst.")
            )
            .foregroundStyle(.red)
        case .needsModel:
            Button(L10n.pick("Load language (once, from Apple)", "Sprache laden (einmalig, von Apple)")) {
                Task { await loadLanguage() }
            }
        case .downloading:
            HStack(spacing: 8) {
                ProgressView()
                Text(L10n.pick("Loading the language …", "Sprache wird geladen …"))
            }
        case .ready:
            LabeledContent(L10n.pick("Language", "Sprache"), value: languageName)
        }
    }

    private var languageName: String {
        guard let language else { return "?" }
        let locale = Locale(identifier: L10n.isGerman ? "de" : "en")
        return locale.localizedString(forIdentifier: language.identifier) ?? language.identifier
    }

    private func checkOnDevice() async {
        ParakeetModel.shared.refresh()
        guard recognition == Engine.onDevice.rawValue else { return }
        language = await OnDeviceTranscriber.supportedLanguage()
        onDevice = await OnDeviceTranscriber.readiness()
    }

    private func loadLanguage() async {
        loadFailed = false
        onDevice = .downloading
        do {
            try await OnDeviceTranscriber.installModel()
        } catch {
            loadFailed = true
        }
        await checkOnDevice()
    }

    private var keySection: some View {
        Section {
            if hasKey {
                LabeledContent(
                    L10n.pick("API key", "API-Schlüssel"),
                    value: L10n.pick("Saved on this iPhone", "Auf diesem iPhone gespeichert"))
                Button(L10n.pick("Remove API key", "API-Schlüssel entfernen"), role: .destructive) {
                    KeychainStore.deleteAPIKey()
                    hasKey = false
                }
            } else {
                SecureField(text: $keyInput, prompt: Text(verbatim: "sk-…")) {
                    Text(L10n.pick("API key", "API-Schlüssel"))
                }
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                Button(L10n.pick("Save", "Speichern")) {
                    keyRefused = !KeychainStore.save(apiKey: keyInput)
                    hasKey = !keyRefused
                    keyInput = ""
                }
                .disabled(keyInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        } header: {
            Text(L10n.pick("OpenAI API key", "OpenAI-API-Schlüssel"))
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                if keyRefused {
                    Text(L10n.pick("The key could not be saved.", "Der Schlüssel konnte nicht gespeichert werden."))
                        .foregroundStyle(.red)
                }
                Text(
                    L10n.pick(
                        "Stays in this iPhone's Keychain and goes only to the service. OpenAI bills you directly.",
                        "Bleibt im Schlüsselbund dieses iPhones und geht nur an den Dienst. "
                            + "Die Kosten rechnet OpenAI direkt mit dir ab."))
                Link(
                    L10n.pick("Create a key at OpenAI", "Schlüssel bei OpenAI anlegen"),
                    destination: URL(string: "https://platform.openai.com/api-keys")!)
            }
        }
    }

    private var translationSection: some View {
        Section {
            Picker(L10n.pick("Translate into", "Übersetzen nach"), selection: $translationTarget) {
                Text(L10n.pick("Off", "Aus")).tag("")
                ForEach(Translation.languages, id: \.code) { language in
                    Text(Self.name(of: language)).tag(language.code)
                }
            }
            .accessibilityIdentifier("translationTarget")
            if !translationTarget.isEmpty {
                Picker(L10n.pick("Translate with", "Übersetzen mit"), selection: $translationEngine) {
                    engineOptions
                }
                .accessibilityIdentifier("translationEngine")
                if translationEngine == Engine.onDevice.rawValue {
                    translationState
                }
            }
        } header: {
            Text(L10n.pick("Translation", "Übersetzung"))
        } footer: {
            Text(
                translationEngine == Engine.onDevice.rawValue && !translationTarget.isEmpty
                    ? L10n.pick(
                        "After you speak, Apple's translation on this iPhone translates the text before it is "
                            + "copied: free, offline, and the text stays here.",
                        "Nach dem Sprechen übersetzt Apples Übersetzung auf diesem iPhone den Text, bevor er "
                            + "kopiert wird: kostenlos, offline, und der Text bleibt hier.")
                    : L10n.pick(
                        "After you speak, the text is translated before it is copied.",
                        "Nach dem Sprechen wird der Text übersetzt, bevor er kopiert wird."))
        }
        .task(id: "\(translationTarget) \(translationEngine)") {
            translationReadiness = nil
            await checkTranslation()
        }
        .modifier(
            TranslationDownload(target: translationDownload) {
                translationDownload = nil
                Task { await checkTranslation() }
            })
    }

    /// The service as it is set right now, then this iPhone.
    @ViewBuilder private var engineOptions: some View {
        Text(AppSettings.serviceName).tag(Engine.service.rawValue)
        Text(L10n.pick("On this iPhone", "Auf dem iPhone")).tag(Engine.onDevice.rawValue)
    }

    @ViewBuilder private var translationState: some View {
        switch translationReadiness {
        case nil:
            ProgressView()
        case .unavailable:
            Text(
                L10n.pick(
                    "Not on this iPhone: it needs iOS 26 and languages Apple translates. Choose the service above.",
                    "Geht auf diesem iPhone nicht: Es braucht iOS 26 und Sprachen, die Apple übersetzt. "
                        + "Wähl oben den Dienst.")
            )
            .foregroundStyle(.red)
        case .needsLanguages where translationDownload != nil:
            HStack(spacing: 8) {
                ProgressView()
                Text(L10n.pick("Loading the languages …", "Sprachen werden geladen …"))
            }
        case .needsLanguages:
            Button(L10n.pick("Load languages (once, from Apple)", "Sprachen laden (einmalig, von Apple)")) {
                translationDownload = translationTarget
            }
        case .ready:
            LabeledContent(L10n.pick("Languages", "Sprachen"), value: L10n.pick("Ready", "Bereit"))
        }
    }

    private func checkTranslation() async {
        guard !translationTarget.isEmpty, translationEngine == Engine.onDevice.rawValue else { return }
        translationReadiness = await OnDeviceTranslator.readiness(into: translationTarget)
    }

    private var serverSection: some View {
        Section {
            TextField(
                L10n.pick("Server address", "Server-Adresse"), text: $serverAddress,
                prompt: Text(verbatim: ServiceEndpoint.openAI.baseURL.absoluteString)
            )
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            TextField(
                L10n.pick("Transcription model", "Modell für die Erkennung"), text: $transcriptionModel,
                prompt: Text(verbatim: TranscriptionModel.default.rawValue)
            )
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            TextField(
                L10n.pick("Translation model", "Modell für die Übersetzung"), text: $translationModel,
                prompt: Text(verbatim: Translation.defaultModel)
            )
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
        } header: {
            Text(L10n.pick("Custom server", "Eigener Server"))
        } footer: {
            if !Self.isUsable(serverAddress) {
                Text(
                    L10n.pick(
                        "This address does not work. Use https:// (http:// only for a server on this iPhone).",
                        "Diese Adresse geht nicht. Nutze https:// (http:// nur für einen Server auf diesem iPhone).")
                )
                .foregroundStyle(.red)
            } else {
                Text(
                    L10n.pick(
                        "Empty means OpenAI. For your own OpenAI-compatible server, enter its address including /v1.",
                        "Leer bedeutet OpenAI. Für einen eigenen OpenAI-kompatiblen Server trag seine Adresse "
                            + "mit /v1 ein."))
            }
        }
    }

    private var vocabularySection: some View {
        Section {
            TextField(
                L10n.pick("Words and shortcuts", "Wörter und Kürzel"),
                text: $vocabularyPrompt,
                prompt: Text(verbatim: "OpenDictate, Zürich, sigi -> Siggi"),
                axis: .vertical
            )
            .lineLimit(3...6)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .accessibilityIdentifier("personalVocabulary")
            .onAppear {
                let bridged = KeyboardBridge().personalVocabulary
                if vocabularyPrompt.isEmpty, !bridged.isEmpty {
                    vocabularyPrompt = bridged
                } else if bridged != vocabularyPrompt {
                    KeyboardBridge().personalVocabulary = vocabularyPrompt
                }
            }
            .onChange(of: vocabularyPrompt) { _, updated in
                KeyboardBridge().personalVocabulary = updated
            }
        } header: {
            Text(L10n.pick("Personal vocabulary", "Eigenes Vokabular"))
        } footer: {
            Text(
                L10n.pick(
                    "Names, technical terms, and rules like old -> New, separated by commas or new lines. "
                        + "Used right away for dictation and the keyboard.",
                    "Namen, Fachbegriffe und Regeln wie alt -> Neu, getrennt durch Komma oder neue Zeile. "
                        + "Gelten sofort beim Diktieren und auf der Tastatur."))
        }
    }

    private var keyboardSection: some View {
        Section {
            Picker(L10n.pick("Keep microphone warm", "Mikro warm halten"), selection: $warmDuration) {
                Text(L10n.pick("Off (one dictation)", "Aus (ein Diktat)")).tag(WarmDuration.off)
                Text(L10n.pick("5 minutes", "5 Minuten")).tag(WarmDuration.fiveMinutes)
                Text(L10n.pick("15 minutes", "15 Minuten")).tag(WarmDuration.fifteenMinutes)
                Text(L10n.pick("1 hour", "1 Stunde")).tag(WarmDuration.oneHour)
            }
            .accessibilityIdentifier("warmDuration")
            .onChange(of: warmDuration) { _, duration in KeyboardBridge().warmDuration = duration }
            Picker(L10n.pick("One-handed keyboard", "Einhand-Modus"), selection: $oneHandedMode) {
                Text(L10n.pick("Off", "Aus")).tag(OneHandedMode.off)
                Text(L10n.pick("Left", "Links")).tag(OneHandedMode.left)
                Text(L10n.pick("Right", "Rechts")).tag(OneHandedMode.right)
            }
            .accessibilityIdentifier("oneHandedMode")
            .onChange(of: oneHandedMode) { _, mode in KeyboardBridge().oneHandedMode = mode }
            Toggle(L10n.pick("Glide typing (swipe)", "Wischen zum Tippen"), isOn: $swipeTyping)
                .accessibilityIdentifier("swipeTyping")
                .onChange(of: swipeTyping) { _, on in KeyboardBridge().swipeTypingEnabled = on }
            Toggle(L10n.pick("Double-space for period", "Doppel-Leerzeichen für Punkt"), isOn: $doubleSpacePeriod)
                .accessibilityIdentifier("doubleSpacePeriod")
                .onChange(of: doubleSpacePeriod) { _, on in KeyboardBridge().doubleSpacePeriod = on }
            Toggle(L10n.pick("Learn how I type", "Tippen lernen"), isOn: $learnsTyping)
                .accessibilityIdentifier("learnsTyping")
                .onChange(of: learnsTyping) { _, on in KeyboardBridge().learnsTyping = on }
            // Also while learning is off: what was learned may still be there.
            if learnsTyping || learnedTaps > 0 || hasLearnedCorrections {
                Toggle(L10n.pick("Include in backups", "Gelerntes im Backup sichern"), isOn: $backsUpTyping)
                    .accessibilityIdentifier("backsUpTyping")
                    .onChange(of: backsUpTyping) { _, on in KeyboardBridge().backsUpTyping = on }
            }
            if learnedTaps > 0 || hasLearnedCorrections {
                Button(L10n.pick("Delete what was learned", "Gelerntes löschen"), role: .destructive) {
                    KeyboardBridge().forgetTyping()
                    learnedTaps = 0
                    hasLearnedCorrections = false
                }
            }
            Toggle(
                L10n.pick("Online GIF search (0-log proxy)", "Online-GIF-Suche (0-Log-Proxy)"),
                isOn: $onlineGifSearch
            )
            .accessibilityIdentifier("onlineGifSearch")
            .onChange(of: onlineGifSearch) { _, on in KeyboardBridge().onlineGifSearchEnabled = on }

            PhotosPicker(
                selection: $pickedStickerItem,
                matching: .images
            ) {
                Label(
                    L10n.pick("Add photo or GIF as sticker", "Eigenes Foto oder GIF als Sticker hinzufügen"),
                    systemImage: "face.smiling"
                )
            }
            .onChange(of: pickedStickerItem) { _, item in
                guard let item else { return }
                Task { await importPickedSticker(item) }
            }

            if customStickerCount > 0 {
                Button(
                    L10n.pick(
                        "Delete custom stickers (\(customStickerCount))",
                        "Eigene Sticker löschen (\(customStickerCount))"
                    ),
                    role: .destructive
                ) {
                    KeyboardBridge().deleteAllCustomStickers()
                    customStickerCount = 0
                }
            }
        } header: {
            Text(L10n.pick("Keyboard", "Tastatur"))
        } footer: {
            let modelSentence =
                recognition == Engine.tinyAsr.rawValue
                ? L10n.pick(
                    "TinyASR writes the text live on this iPhone; nothing is sent.",
                    "TinyASR schreibt den Text direkt beim Sprechen auf diesem iPhone; nichts wird gesendet.")
                : L10n.pick(
                    "Parakeet writes the text on this iPhone; nothing is sent.",
                    "Parakeet schreibt den Text auf diesem iPhone; nichts wird gesendet.")
            Text(
                L10n.pick(
                    "While the microphone is warm, the OpenDictate keyboard dictates without opening the app. "
                        + "\(modelSentence) iOS shows the orange dot "
                        + "the whole time. “Learn how I type” keeps only where you hit each key, never the "
                        + "text, and only on this iPhone.",
                    "Solange das Mikro warm ist, diktiert die OpenDictate-Tastatur, ohne die App zu öffnen. "
                        + "\(modelSentence) iOS zeigt die "
                        + "ganze Zeit den orangen Punkt. „Tippen lernen“ merkt sich nur, wo du jede Taste "
                        + "triffst, nie den Text, und nur auf diesem iPhone."))
        }
    }

    private var aboutSection: some View {
        Section {
            Link(
                L10n.pick("Privacy", "Datenschutz"),
                destination: URL(string: "https://support.opendictate.app/datenschutz")!)
            Link(L10n.pick("Contact", "Kontakt"), destination: URL(string: "https://support.opendictate.app/kontakt")!)
            LabeledContent(L10n.pick("Version", "Version"), value: Self.version)
        }
    }

    private static func isUsable(_ address: String) -> Bool {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty || ServiceEndpoint(trimmed) != nil
    }

    private static func name(of language: Translation.Language) -> String {
        let locale = Locale(identifier: L10n.isGerman ? "de" : "en")
        return locale.localizedString(forLanguageCode: language.code)?.capitalized(with: locale) ?? language.title
    }

    private func importPickedSticker(_ item: PhotosPickerItem) async {
        defer { pickedStickerItem = nil }
        guard let rawData = try? await item.loadTransferable(type: Data.self), !rawData.isEmpty else { return }
        let isGif = rawData.count >= 6 && rawData.prefix(3) == Data("GIF".utf8) && rawData.count <= 490 * 1024
        if isGif {
            _ = KeyboardBridge().saveCustomStickerData(rawData, isGif: true)
            customStickerCount = KeyboardBridge().listCustomStickerFiles().count
            return
        }
        guard let img = UIImage(data: rawData) else { return }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = false
        let rendered = UIGraphicsImageRenderer(size: CGSize(width: 512, height: 512), format: format).image { _ in
            let maxSide: CGFloat = 444
            let ratio = min(maxSide / max(1, img.size.width), maxSide / max(1, img.size.height))
            let w = img.size.width * ratio
            let h = img.size.height * ratio
            let rect = CGRect(x: (512 - w) / 2, y: (512 - h) / 2, width: w, height: h)
            UIColor.white.setFill()
            UIBezierPath(roundedRect: rect.insetBy(dx: -10, dy: -10), cornerRadius: 36).fill()
            UIBezierPath(roundedRect: rect, cornerRadius: 28).addClip()
            img.draw(in: rect)
        }
        if let png = rendered.pngData() {
            _ = KeyboardBridge().saveCustomStickerData(png, isGif: false)
            customStickerCount = KeyboardBridge().listCustomStickerFiles().count
        }
    }

    private static var version: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "\(short) (\(build))"
    }
}
