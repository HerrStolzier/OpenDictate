import Foundation
import OpenDictateCore

struct TranscriptionOptions: Sendable {
    let service: Settings.Service
    /// nil for on-device recognition or a server on this Mac: it gets no key, and none is required.
    let apiKey: String?
    let endpoint: ServiceEndpoint
    let model: TranscriptionModel
    let language: String?
    let prompt: String?
    /// Captured with the other options, so a menu change during processing
    /// applies to the next dictation.
    let translationTarget: String?
    let translationModel: String
    let translationEngine: Settings.TranslationEngine

    init(
        apiKey: String?, model: TranscriptionModel, language: String?, prompt: String?,
        translationTarget: String? = nil, translationModel: String = Translation.defaultModel,
        translationEngine: Settings.TranslationEngine = .service, endpoint: ServiceEndpoint = .openAI,
        service: Settings.Service = .openAI
    ) {
        self.service = service
        self.apiKey = apiKey
        self.endpoint = endpoint
        self.model = model
        self.language = language
        self.prompt = prompt
        self.translationTarget = translationTarget
        self.translationModel = translationModel
        self.translationEngine = translationEngine
    }

    /// Options for the chosen service, or for `service` when the user picked
    /// another one for a single resend.
    static func current(service: Settings.Service? = nil) throws -> Self {
        let settings = Config.settings
        let service = service ?? settings.service
        // An invalid configured address stops the dictation; falling back to
        // OpenAI would send audio where the user chose not to.
        guard let endpoint = settings.endpoint(for: service) else { throw OpenDictateError.invalidServerAddress }
        let needsCloudTranslationKey =
            service == .onThisMac && settings.translationTarget != nil && settings.translationEngine == .service
            && !endpoint.isLoopback
        let key: String?
        if service == .onThisMac && !needsCloudTranslationKey {
            key = nil
        } else if endpoint.isLoopback {
            key = nil
        } else {
            guard let stored = Config.apiKey else { throw OpenDictateError.missingAPIKey }
            key = stored
        }
        let model = settings.model(for: service)
        if service != .onThisMac {
            guard model.isUsableForUpload else { throw OpenDictateError.unusableTranscriptionModel }
        }
        return Self(
            apiKey: key, model: model, language: Config.language, prompt: Config.prompt,
            translationTarget: settings.translationTarget,
            translationModel: settings.translationModel(for: service),
            translationEngine: settings.translationEngine, endpoint: endpoint, service: service)
    }

    /// Sets the bearer header only when a key belongs to this request.
    func authorize(_ request: inout URLRequest) {
        guard let apiKey, !endpoint.isLoopback else { return }
        request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
    }
}

/// Refuses HTTP redirects, so audio and text go only to the validated address
/// and never on to a host the user did not configure. The redirect response
/// itself is then reported as a service error.
final class RedirectBlocker: NSObject, URLSessionTaskDelegate, Sendable {
    static func session(_ configuration: URLSessionConfiguration) -> URLSession {
        URLSession(configuration: configuration, delegate: RedirectBlocker(), delegateQueue: nil)
    }

    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest
    ) async -> URLRequest? { nil }
}

struct OpenAITranscriber: Sendable {
    private let session: URLSession

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = 30
            configuration.timeoutIntervalForResource = 120
            configuration.urlCache = nil
            configuration.httpCookieStorage = nil
            self.session = RedirectBlocker.session(configuration)
        }
    }

    func transcribe(audioURL: URL, options: TranscriptionOptions? = nil) async throws -> String {
        try Task.checkCancellation()
        let resolved = try options ?? .current()
        if resolved.endpoint.isLoopback,
            let chunked = await transcribeLocalServerInPauseChunks(audioURL: audioURL, options: resolved)
        {
            return chunked
        }
        return try await transcribe(audioData: Data(contentsOf: audioURL), options: resolved)
    }

    /// Splits long recordings (>18 s) at natural pauses when sending to a local
    /// desktop server so up to two chunks transcribe concurrently while keeping
    /// the original file untouched. Falls back to `nil` on any chunk error.
    private func transcribeLocalServerInPauseChunks(
        audioURL: URL,
        options: TranscriptionOptions
    ) async -> String? {
        guard let plan = AudioPreprocessor.planPauseChunks(audioURL: audioURL), plan.spans.count >= 2 else {
            return nil
        }
        var exported: [(index: Int, url: URL)] = []
        defer {
            for item in exported {
                try? FileManager.default.removeItem(at: item.url)
            }
        }
        do {
            for span in plan.spans {
                try Task.checkCancellation()
                let start = Double(span.startSample) / plan.sampleRate
                let duration = Double(span.sampleCount) / plan.sampleRate
                guard duration >= 0.25 else { continue }
                let chunkURL = try await AudioPreprocessor.exportTrimmedAudio(
                    from: audioURL, start: start, duration: duration)
                exported.append((span.index, chunkURL))
            }
            guard exported.count >= 2 else { return nil }

            let maxConcurrent = 2
            var results: [Int: String] = [:]
            try await withThrowingTaskGroup(of: (Int, String).self) { group in
                var nextIndex = 0
                while nextIndex < min(maxConcurrent, exported.count) {
                    let item = exported[nextIndex]
                    nextIndex += 1
                    group.addTask {
                        let text = try await self.transcribe(audioData: Data(contentsOf: item.url), options: options)
                        return (item.index, text)
                    }
                }
                while let (idx, text) = try await group.next() {
                    results[idx] = text
                    if nextIndex < exported.count {
                        let item = exported[nextIndex]
                        nextIndex += 1
                        group.addTask {
                            let text = try await self.transcribe(
                                audioData: Data(contentsOf: item.url), options: options)
                            return (item.index, text)
                        }
                    }
                }
            }
            let ordered = exported.compactMap { results[$0.index] }
            guard ordered.count == exported.count else { return nil }
            let joined = ChunkedTranscriptAssembler.join(ordered)
            return joined.isEmpty ? nil : joined
        } catch {
            return nil
        }
    }

    func transcribe(audioData: Data, options: TranscriptionOptions? = nil) async throws -> String {
        let options = try options ?? .current()
        let request = try Self.request(audioData: audioData, options: options)
        try Task.checkCancellation()
        let timing = PhaseTiming(phase: "request")
        defer { timing.finish() }
        let (data, response) = try await session.data(for: request)
        guard let response = response as? HTTPURLResponse else { throw OpenDictateError.invalidResponse }
        return try Self.decode(
            data: data, statusCode: response.statusCode, joinSegments: options.endpoint != .openAI)
    }

    static func request(audioData: Data, options: TranscriptionOptions) throws -> URLRequest {
        guard options.model.isUsableForUpload else { throw OpenDictateError.unusableTranscriptionModel }
        guard !audioData.isEmpty, audioData.count <= 25 * 1_024 * 1_024 else {
            throw OpenDictateError.audioNotEligibleForUpload
        }
        let boundary = "OpenDictateBoundary-\(UUID().uuidString)"
        var request = URLRequest(url: options.endpoint.transcriptionURL)
        request.httpMethod = "POST"
        request.timeoutInterval = 30
        options.authorize(&request)
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        var body = Data()
        func field(_ name: String, _ value: String) {
            body.appendString("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(name)\"\r\n\r\n\(value)\r\n")
        }
        field("model", options.model.rawValue)
        field("response_format", "json")
        if let language = options.language, !language.isEmpty {
            field(options.model == .gptTranscribe ? "languages[]" : "language", language)
        }
        if let prompt = options.prompt, !prompt.isEmpty { field("prompt", prompt) }
        // The endpoint detects the container. A fixed transport filename avoids
        // carrying local paths or multipart syntax into the request headers.
        body.appendString(
            "--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.m4a\"\r\nContent-Type: audio/mp4\r\n\r\n"
        )
        body.append(audioData)
        body.appendString("\r\n--\(boundary)--\r\n")
        request.httpBody = body
        return request
    }

    /// `joinSegments` is set for a server of the user's own, whose segment line
    /// breaks would otherwise reach the target as paragraphs.
    static func decode(data: Data, statusCode: Int, joinSegments: Bool = false) throws -> String {
        guard 200..<300 ~= statusCode else {
            throw OpenDictateError.apiError(
                OpenAIAPIErrorMessage.humanReadableMessage(from: data, statusCode: statusCode))
        }
        struct Response: Decodable { let text: String }
        guard let result = try? JSONDecoder().decode(Response.self, from: data) else {
            throw OpenDictateError.invalidResponse
        }
        let text = TranscriptText.sanitize(result.text)
        return joinSegments ? TranscriptText.joiningSegments(text) : text
    }
}
