import Foundation
import Testing

@testable import OpenDictateCore

/// Stand-in for UserDefaults. Locked because `KeyValueStore` is Sendable, not
/// because the tests are concurrent.
private final class MemoryStore: KeyValueStore, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: Any] = [:]

    init(_ initial: [String: Any] = [:]) {
        values = initial
    }

    func object(forKey defaultName: String) -> Any? {
        lock.lock()
        defer { lock.unlock() }
        return values[defaultName]
    }

    func set(_ value: Any?, forKey defaultName: String) {
        lock.lock()
        defer { lock.unlock() }
        values[defaultName] = value
    }

    func removeObject(forKey defaultName: String) {
        lock.lock()
        defer { lock.unlock() }
        values.removeValue(forKey: defaultName)
    }
}

@Suite("Settings")
struct SettingsTests {
    private func settings(stored: [String: Any] = [:], env: [String: String] = [:]) -> Settings {
        Settings(store: MemoryStore(stored), environment: env)
    }

    // MARK: - Model

    @Test("A menu choice beats the environment variable")
    func storedModelWinsOverEnvironment() {
        let s = settings(env: ["OPENAI_TRANSCRIBE_MODEL": "whisper-1"])
        s.model = .gpt4oMiniTranscribe
        #expect(s.model == .gpt4oMiniTranscribe)
        #expect(s.modelSource == "menu")
    }

    // MARK: - Language

    @Test("No language configured means automatic detection")
    func languageDefaultsToAuto() {
        #expect(settings().language == nil)
    }

    @Test("Picking Auto overrides an environment language instead of falling through")
    func explicitAutoBeatsEnvironment() {
        let s = settings(env: ["OPENAI_TRANSCRIBE_LANGUAGE": "de"])
        s.language = nil
        #expect(s.language == nil)
    }

    // MARK: - Hotkey

    @Test("A stored shortcut that matches no preset falls back to the default")
    func unknownStoredShortcutFallsBack() {
        let s = settings(stored: ["hotKeyCode": 999, "hotKeyModifiers": 7])
        #expect(s.shortcut == .default)
    }

    @Test("A half-written shortcut falls back instead of registering a stray key")
    func partialStoredShortcutFallsBack() {
        let s = settings(stored: ["hotKeyCode": 96])
        #expect(s.shortcut == .default)
    }

    @Test("Without a stored choice the first-launch question is due and the default applies")
    func noStoredTrigger() {
        let s = settings()
        #expect(!s.hasStoredTrigger)
        #expect(s.trigger == .default)
    }

    @Test("A combination stored by an earlier version stays active and counts as chosen")
    func existingCombinationIsKept() {
        let s = settings(stored: ["hotKeyCode": 2, "hotKeyModifiers": 6144])
        #expect(s.hasStoredTrigger)
        #expect(s.trigger == .combination(.controlOptionD))
    }

    @Test("A single key wins over the combination kept next to it, and switching back clears it")
    func modifierKeyRoundTrip() {
        let s = settings()
        s.trigger = .combination(.f5)
        s.trigger = .modifierKey(.fn)
        #expect(s.trigger == .modifierKey(.fn))
        #expect(s.shortcut == .f5)
        s.trigger = .combination(.controlOptionD)
        #expect(s.trigger == .combination(.controlOptionD))
        #expect(settings(stored: ["recordingModifierKey": "capsLock"]).trigger == .default)
    }

    // MARK: - Translation

    @Test("Translation is off until a target is chosen, and off again when cleared")
    func translationTargetRoundTrip() {
        let s = settings()
        #expect(s.translationTarget == nil)
        s.translationTarget = "en"
        #expect(s.translationTarget == "en")
        s.translationTarget = nil
        #expect(s.translationTarget == nil)
    }

    @Test("A malformed stored target or model is ignored instead of being sent")
    func malformedTranslationValuesFallBack() {
        let s = settings(stored: ["translationTarget": "en; drop", "translationModel": "../model"])
        #expect(s.translationTarget == nil)
        #expect(s.translationModel == Translation.defaultModel)
        #expect(settings(stored: ["translationModel": "gpt-test-1"]).translationModel == "gpt-test-1")
    }

    // MARK: - Indicator

    @Test("Screens without a notch show the floating indicator until the user picks another style")
    func indicatorStyle() {
        let s = settings()
        #expect(s.indicatorStyle == .floating)
        s.indicatorStyle = .menuBar
        #expect(s.indicatorStyle == .menuBar)
        #expect(settings(stored: ["indicatorStyle": "off"]).indicatorStyle == .off)
        #expect(settings(stored: ["indicatorStyle": "bubble"]).indicatorStyle == .floating)
    }

    // MARK: - Server

    @Test("Without an address dictations go to OpenAI")
    func endpointDefaultsToOpenAI() {
        #expect(settings().endpoint == .openAI)
        #expect(settings().serverAddress == nil)
    }

    @Test("OPENAI_BASE_URL is used until a stored choice exists; an empty choice means OpenAI")
    func storedAddressBeatsEnvironment() {
        let s = settings(env: ["OPENAI_BASE_URL": "http://127.0.0.1:8080/v1"])
        #expect(s.endpoint?.isLoopback == true)
        #expect(s.setServerAddress(""))
        #expect(s.endpoint == .openAI)
        #expect(s.setServerAddress("https://example.com/v1/"))
        #expect(s.endpoint?.baseURL.absoluteString == "https://example.com/v1")
    }

    @Test("A rejected address keeps the previous one")
    func rejectedAddressKeepsPrevious() {
        let s = settings()
        #expect(s.setServerAddress("http://127.0.0.1:8080/v1"))
        #expect(!s.setServerAddress("http://192.168.1.5/v1"))
        #expect(s.endpoint?.baseURL.absoluteString == "http://127.0.0.1:8080/v1")
    }

    @Test("An invalid address from the environment stops instead of falling back to OpenAI")
    func invalidEnvironmentAddressHasNoEndpoint() {
        #expect(settings(env: ["OPENAI_BASE_URL": "http://192.168.1.5/v1"]).endpoint == nil)
    }

    @Test("A translation model can be stored and an empty one restores the default")
    func translationModelSetter() {
        let s = settings()
        s.translationModel = "qwen/qwen3-8b"
        #expect(s.translationModel == "qwen/qwen3-8b")
        s.translationModel = ""
        #expect(s.translationModel == Translation.defaultModel)
    }

    @Test("The service translates until the Mac is chosen, and an unknown stored value falls back")
    func translationEngineChoice() {
        let s = settings()
        #expect(s.translationEngine == .service)
        s.translationEngine = .device
        #expect(s.translationEngine == .device)
        // Translating on the Mac is its own choice: switching the service keeps it.
        #expect(s.select(.openAI))
        #expect(s.translationEngine == .device)
        s.translationEngine = .service
        #expect(s.translationEngine == .service)
        #expect(settings(stored: [Settings.Key.translationEngine: "cloud"]).translationEngine == .service)
    }

    // MARK: - Service choice

    @Test("Switching to OpenAI keeps the own server, and switching back needs no new entry")
    func switchingKeepsTheServer() {
        let s = settings()
        #expect(s.setServerAddress("http://127.0.0.1:8080/v1"))
        s.serverModel = TranscriptionModel(rawValue: "Systran/faster-whisper-small")
        s.model = .gpt4oMiniTranscribe
        #expect(s.service == .server)
        #expect(s.endpoint?.isLoopback == true)
        #expect(s.model(for: s.service).rawValue == "Systran/faster-whisper-small")

        #expect(s.select(.openAI))
        #expect(s.endpoint == .openAI)
        #expect(s.model(for: s.service) == .gpt4oMiniTranscribe)
        #expect(s.serverAddress == "http://127.0.0.1:8080/v1")

        #expect(s.select(.server))
        #expect(s.endpoint?.isLoopback == true)
        #expect(s.model(for: s.service).rawValue == "Systran/faster-whisper-small")
    }

    @Test("Editing the server while OpenAI writes does not switch back to it")
    func editingTheServerKeepsTheChoice() {
        let s = settings()
        s.setServerAddress("http://127.0.0.1:8080/v1")
        s.select(.openAI)
        #expect(s.setServerAddress("http://127.0.0.1:9000/v1"))
        #expect(s.service == .openAI)
        #expect(s.serverAddress == "http://127.0.0.1:9000/v1")
    }

    @Test("A single resend to OpenAI leaves the own server chosen")
    func singleResendToOpenAI() {
        let s = settings()
        s.setServerAddress("http://127.0.0.1:8080/v1")
        s.serverModel = TranscriptionModel(rawValue: "local-model")
        s.model = .gpt4oMiniTranscribe
        #expect(s.endpoint(for: .openAI) == .openAI)
        #expect(s.model(for: .openAI) == .gpt4oMiniTranscribe)
        #expect(s.translationModel(for: .openAI) == Translation.defaultModel)
        #expect(s.service == .server)
    }

    @Test("The own server can be chosen only once it has an address")
    func serverNeedsAnAddress() {
        let s = settings()
        #expect(s.service == .openAI)
        #expect(!s.hasStoredService)
        #expect(!s.select(.server))
        #expect(s.service == .openAI)
        #expect(s.endpoint == .openAI)
        #expect(s.select(.onThisMac))
        #expect(s.hasStoredService)
        #expect(s.service == .onThisMac)
        #expect(s.endpoint == .openAI)
    }

    @Test("An address from OPENAI_BASE_URL selects the server until OpenAI is chosen")
    func environmentAddressSelectsTheServer() {
        let s = settings(env: ["OPENAI_BASE_URL": "http://127.0.0.1:8080/v1"])
        #expect(s.service == .server)
        #expect(s.select(.openAI))
        #expect(s.endpoint == .openAI)
        #expect(s.serverAddress == "http://127.0.0.1:8080/v1")
    }

    @Test("Emptying the address removes the server and selects OpenAI")
    func emptyAddressSelectsOpenAI() {
        let s = settings()
        s.setServerAddress("https://example.com/v1")
        #expect(s.service == .server)
        s.setServerAddress("")
        #expect(s.service == .openAI)
        #expect(s.serverAddress == nil)
        #expect(!s.select(.server))
    }

    @Test("The own server's translation model is separate from OpenAI's")
    func serverTranslationModelIsSeparate() {
        let s = settings()
        s.serverTranslationModel = "llama3:8b"
        #expect(s.translationModel(for: .server) == "llama3:8b")
        #expect(s.translationModel(for: .openAI) == Translation.defaultModel)
        s.serverTranslationModel = ""
        #expect(s.translationModel(for: .server) == Translation.defaultModel)
    }

    @Test("Model names saved for a server by older builds move to the server once")
    func migrationMovesServerModels() {
        let store = MemoryStore([
            "serverAddress": "http://127.0.0.1:8080/v1", "transcriptionModel": "Systran/faster-whisper-small",
            "translationModel": "llama3:8b"
        ])
        let s = Settings(store: store, environment: [:])
        s.migrateServiceChoice()
        #expect(s.service == .server)
        #expect(s.serverModel.rawValue == "Systran/faster-whisper-small")
        #expect(s.serverTranslationModel == "llama3:8b")
        #expect(s.model == .default)
        #expect(s.translationModel == Translation.defaultModel)
        #expect(s.select(.openAI))
        // Running again must not touch a choice the user has made since.
        s.migrateServiceChoice()
        #expect(s.service == .openAI)
        #expect(s.serverModel.rawValue == "Systran/faster-whisper-small")
    }

    @Test("A model saved with a server from OPENAI_BASE_URL moves to the server too")
    func migrationCoversEnvironmentServers() {
        let s = settings(
            stored: ["transcriptionModel": "Systran/faster-whisper-small"],
            env: ["OPENAI_BASE_URL": "http://127.0.0.1:8080/v1"])
        s.migrateServiceChoice()
        #expect(s.service == .server)
        #expect(s.serverModel.rawValue == "Systran/faster-whisper-small")
        #expect(s.model == .default)
    }

    @Test("The default server model can be restored over OPENAI_TRANSCRIBE_MODEL")
    func defaultServerModelBeatsEnvironment() {
        let s = settings(env: ["OPENAI_TRANSCRIBE_MODEL": "whisper-1"])
        #expect(s.serverModel == .whisper1)
        s.serverModel = .default
        #expect(s.serverModel == .default)
    }

    @Test("A known OpenAI model saved with a server stays for OpenAI too")
    func migrationKeepsAKnownOpenAIModel() {
        let s = settings(stored: ["serverAddress": "https://example.com/v1", "transcriptionModel": "whisper-1"])
        s.migrateServiceChoice()
        #expect(s.model == .whisper1)
        #expect(s.serverModel == .whisper1)
    }

    @Test("Without a stored server the migration changes nothing")
    func migrationWithoutServerIsANoOp() {
        // A stored empty address wins over OPENAI_BASE_URL.
        let s = settings(
            stored: ["serverAddress": "", "transcriptionModel": "whisper-1"],
            env: ["OPENAI_BASE_URL": "http://127.0.0.1:8080/v1"])
        s.migrateServiceChoice()
        #expect(s.service == .openAI)
        #expect(s.model == .whisper1)
        #expect(s.serverModel == .default)
    }

    // MARK: - Reset

    @Test("Resetting clears every stored preference and hands control back to the environment")
    func resetToEnvironment() {
        let s = settings(env: [
            "OPENAI_TRANSCRIBE_MODEL": "whisper-1",
            "OPENAI_TRANSCRIBE_LANGUAGE": "de",
            "OPENAI_TRANSCRIBE_PROMPT": "environment prompt"
        ])
        s.model = .gpt4oMiniTranscribe
        s.language = "en"
        s.shortcut = .f5
        s.trigger = .modifierKey(.rightOption)
        s.autoPaste = false
        s.prompt = "stored prompt"
        s.translationTarget = "fr"
        s.translationEngine = .device
        s.indicatorStyle = .off
        s.setServerAddress("http://127.0.0.1:8080/v1")
        s.serverModel = TranscriptionModel(rawValue: "local-model")
        s.serverTranslationModel = "llama3:8b"
        s.resetToEnvironment()
        #expect(s.model == .whisper1)
        #expect(s.language == "de")
        #expect(s.trigger == .default)
        #expect(!s.hasStoredTrigger)
        #expect(s.autoPaste)
        #expect(s.prompt == "environment prompt")
        #expect(s.translationTarget == nil)
        #expect(s.translationEngine == .service)
        #expect(s.indicatorStyle == .floating)
        #expect(s.endpoint == .openAI)
        #expect(s.service == .openAI)
        // The environment model applies to the own server too, as before the split.
        #expect(s.serverModel == .whisper1)
        #expect(s.serverTranslationModel == Translation.defaultModel)
    }

}
