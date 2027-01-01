import AVFoundation
import Darwin
import Dispatch
import Foundation
import OpenDictateCore
import zlib

public enum TinyAsrError: LocalizedError, Equatable, Sendable {
    case runtimeUnavailable
    case modelFilesMissing(String)
    case decompressionFailed(String)
    case loadFailed(String)
    case recognitionFailed(String)
    case invalidAudioFile

    public var errorDescription: String? {
        switch self {
        case .runtimeUnavailable:
            return "Die lokale TinyASR-Laufzeitbibliothek ist nicht geladen."
        case .modelFilesMissing(let path):
            return "Kompaktes Sprachmodell (TinyASR) fehlt unter \(path)."
        case .decompressionFailed(let file):
            return "Komprimierte Modelldatei ist beschädigt: \(file)."
        case .loadFailed(let reason):
            return "TinyASR-Modell konnte nicht geladen werden: \(reason)."
        case .recognitionFailed(let reason):
            return "TinyASR-Erkennung fehlgeschlagen: \(reason)."
        case .invalidAudioFile:
            return "Audiodatei konnte nicht auf 16 kHz Mono konvertiert werden."
        }
    }
}

private typealias TinyAsrTaskFn = @convention(c) (UnsafeMutableRawPointer?, Int) -> Void
private typealias TinyAsrParallelForFn =
    @convention(c) (
        UnsafeMutableRawPointer?, Int, TinyAsrTaskFn?, UnsafeMutableRawPointer?
    ) -> Void

private let tinyAsrGcdParallelFor: TinyAsrParallelForFn = { _, count, task, ctx in
    guard let task, count > 0 else { return }
    let ctxBits = Int(bitPattern: ctx)
    DispatchQueue.concurrentPerform(iterations: count) { index in
        task(UnsafeMutableRawPointer(bitPattern: ctxBits), index)
    }
}

private final class TinyAsrDylib: @unchecked Sendable {
    static let shared: TinyAsrDylib? = TinyAsrDylib.openDefault()

    typealias FnVersion = @convention(c) () -> UInt32
    typealias FnLoad =
        @convention(c) (
            UnsafePointer<UInt8>?, Int, UnsafePointer<UInt8>?, Int, UnsafeMutablePointer<CChar>?, Int
        ) -> OpaquePointer?
    typealias FnSetPara =
        @convention(c) (
            OpaquePointer?, UnsafePointer<UInt8>?, Int, UnsafeMutablePointer<CChar>?, Int
        ) -> Int32
    typealias FnFree = @convention(c) (OpaquePointer?) -> Void
    typealias FnLangCount = @convention(c) (OpaquePointer?) -> UInt32
    typealias FnLang = @convention(c) (OpaquePointer?, UInt32) -> UnsafePointer<CChar>?
    typealias FnSetParallelFor =
        @convention(c) (
            OpaquePointer?, TinyAsrParallelForFn?, UnsafeMutableRawPointer?, UInt32
        ) -> Void

    typealias FnSessionNew =
        @convention(c) (
            OpaquePointer?, UnsafePointer<CChar>?, (@convention(c) () -> Double)?, UInt32, Int32,
            UnsafeMutablePointer<CChar>?, Int
        ) -> OpaquePointer?
    typealias FnSessionSetContext =
        @convention(c) (
            OpaquePointer?, UnsafePointer<CChar>?, UnsafePointer<CChar>?, UnsafePointer<CChar>?, Float
        ) -> Void
    typealias FnSessionPush =
        @convention(c) (OpaquePointer?, UnsafePointer<Float>?, Int) -> UnsafePointer<CChar>?
    typealias FnSessionFinish = @convention(c) (OpaquePointer?) -> UnsafePointer<CChar>?
    typealias FnSessionFree = @convention(c) (OpaquePointer?) -> Void

    typealias FnFileNew =
        @convention(c) (
            OpaquePointer?, UnsafePointer<CChar>?, UInt32, UnsafeMutablePointer<CChar>?, Int
        ) -> OpaquePointer?
    typealias FnFileSetContext =
        @convention(c) (
            OpaquePointer?, UnsafePointer<CChar>?, UnsafePointer<CChar>?, UnsafePointer<CChar>?, Float
        ) -> Void
    typealias FnFilePush = @convention(c) (OpaquePointer?, UnsafePointer<Float>?, Int) -> Void
    typealias FnFileFinish = @convention(c) (OpaquePointer?) -> Void
    typealias FnFileNext = @convention(c) (OpaquePointer?) -> UnsafePointer<CChar>?
    typealias FnFileFree = @convention(c) (OpaquePointer?) -> Void

    let handle: UnsafeMutableRawPointer
    let version: FnVersion
    let load: FnLoad
    let setPara: FnSetPara
    let free: FnFree
    let langCount: FnLangCount
    let lang: FnLang
    let setParallelFor: FnSetParallelFor
    let sessionNew: FnSessionNew
    let sessionSetContext: FnSessionSetContext
    let sessionPush: FnSessionPush
    let sessionFinish: FnSessionFinish
    let sessionFree: FnSessionFree
    let fileNew: FnFileNew
    let fileSetContext: FnFileSetContext
    let filePush: FnFilePush
    let fileFinish: FnFileFinish
    let fileNext: FnFileNext
    let fileFree: FnFileFree

    private init?(handle: UnsafeMutableRawPointer) {
        func sym<T>(_ name: String) -> T? {
            guard let raw = dlsym(handle, name) else { return nil }
            return unsafeBitCast(raw, to: T.self)
        }
        guard
            let version: FnVersion = sym("tinyasr_version"),
            let load: FnLoad = sym("tinyasr_load"),
            let setPara: FnSetPara = sym("tinyasr_set_para"),
            let free: FnFree = sym("tinyasr_free"),
            let langCount: FnLangCount = sym("tinyasr_lang_count"),
            let lang: FnLang = sym("tinyasr_lang"),
            let setParallelFor: FnSetParallelFor = sym("tinyasr_set_parallel_for"),
            let sessionNew: FnSessionNew = sym("tinyasr_session_new"),
            let sessionSetContext: FnSessionSetContext = sym("tinyasr_session_set_context"),
            let sessionPush: FnSessionPush = sym("tinyasr_session_push"),
            let sessionFinish: FnSessionFinish = sym("tinyasr_session_finish"),
            let sessionFree: FnSessionFree = sym("tinyasr_session_free"),
            let fileNew: FnFileNew = sym("tinyasr_file_new"),
            let fileSetContext: FnFileSetContext = sym("tinyasr_file_set_context"),
            let filePush: FnFilePush = sym("tinyasr_file_push"),
            let fileFinish: FnFileFinish = sym("tinyasr_file_finish"),
            let fileNext: FnFileNext = sym("tinyasr_file_next"),
            let fileFree: FnFileFree = sym("tinyasr_file_free")
        else {
            return nil
        }
        self.handle = handle
        self.version = version
        self.load = load
        self.setPara = setPara
        self.free = free
        self.langCount = langCount
        self.lang = lang
        self.setParallelFor = setParallelFor
        self.sessionNew = sessionNew
        self.sessionSetContext = sessionSetContext
        self.sessionPush = sessionPush
        self.sessionFinish = sessionFinish
        self.sessionFree = sessionFree
        self.fileNew = fileNew
        self.fileSetContext = fileSetContext
        self.filePush = filePush
        self.fileFinish = fileFinish
        self.fileNext = fileNext
        self.fileFree = fileFree
    }

    private static func openDefault() -> TinyAsrDylib? {
        if let mainHandle = dlopen(nil, RTLD_NOW), dlsym(mainHandle, "tinyasr_version") != nil,
            let loaded = TinyAsrDylib(handle: mainHandle)
        {
            return loaded
        }
        var candidates: [String] = []
        if let frameworks = Bundle.main.privateFrameworksPath {
            candidates.append((frameworks as NSString).appendingPathComponent("libopendictate_tinyasr_jni.dylib"))
            candidates.append((frameworks as NSString).appendingPathComponent("libtinyasr.dylib"))
        }
        let bundleFrameworks = Bundle.main.bundleURL.appendingPathComponent("Contents/Frameworks", isDirectory: true)
        candidates.append(bundleFrameworks.appendingPathComponent("libopendictate_tinyasr_jni.dylib").path)
        candidates.append(bundleFrameworks.appendingPathComponent("libtinyasr.dylib").path)
        if let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            for rel in ["OpenDictate/Models/tinyasr-dach-v2", "OpenDictate/models/tinyasr"] {
                let dir = appSupport.appendingPathComponent(rel, isDirectory: true)
                candidates.append(dir.appendingPathComponent("libopendictate_tinyasr_jni.dylib").path)
                candidates.append(dir.appendingPathComponent("libtinyasr.dylib").path)
            }
        }
        let cwd = FileManager.default.currentDirectoryPath
        candidates.append(
            (cwd as NSString).appendingPathComponent(".build/tinyasr-native/host/libopendictate_tinyasr_jni.dylib"))
        candidates.append(
            (cwd as NSString).appendingPathComponent("../.build/tinyasr-native/host/libopendictate_tinyasr_jni.dylib"))

        for path in candidates where FileManager.default.isReadableFile(atPath: path) {
            if let handle = dlopen(path, RTLD_NOW | RTLD_LOCAL), let loaded = TinyAsrDylib(handle: handle) {
                return loaded
            }
        }
        return nil
    }
}

/// Compact (~36 MB INT4 `.tzf.gz`, Apache-2.0) on-device Zapformer/Zipformer speech recognizer
/// for macOS, scheduled directly onto Apple Silicon performance cores via GCD `dispatch_apply_f`.
public final class TinyAsrTranscriber: @unchecked Sendable {
    public static var isRuntimeAvailable: Bool { TinyAsrDylib.shared != nil }
    public static var runtimeVersion: UInt32 { TinyAsrDylib.shared?.version() ?? 0 }

    public let supportedLanguages: [String]
    private let dylib: TinyAsrDylib
    private let modelsPtr: OpaquePointer
    private let lock = NSLock()

    public init(directory: URL) throws {
        guard let dylib = TinyAsrDylib.shared else {
            throw TinyAsrError.runtimeUnavailable
        }
        guard let resolved = Self.resolveModelFiles(in: directory) else {
            throw TinyAsrError.modelFilesMissing(directory.path)
        }
        let asrData = try Self.readPlainOrGzip(url: resolved.asr, maxBytes: 128 * 1024 * 1024)
        let vadData = try Self.readPlainOrGzip(url: resolved.vad, maxBytes: 16 * 1024 * 1024)

        var errBuf = [CChar](repeating: 0, count: 512)
        let ptr: OpaquePointer? = asrData.withUnsafeBytes { asrRaw in
            vadData.withUnsafeBytes { vadRaw in
                dylib.load(
                    asrRaw.bindMemory(to: UInt8.self).baseAddress,
                    asrData.count,
                    vadRaw.bindMemory(to: UInt8.self).baseAddress,
                    vadData.count,
                    &errBuf,
                    errBuf.count
                )
            }
        }
        guard let modelsPtr = ptr else {
            let reason = Self.decodeCString(errBuf)
            throw TinyAsrError.loadFailed(reason.isEmpty ? "corrupt or unsupported model" : reason)
        }

        if let paraURL = resolved.para,
            let paraData = try? Self.readPlainOrGzip(url: paraURL, maxBytes: 16 * 1024 * 1024)
        {
            _ = paraData.withUnsafeBytes { paraRaw in
                dylib.setPara(
                    modelsPtr,
                    paraRaw.bindMemory(to: UInt8.self).baseAddress,
                    paraData.count,
                    &errBuf,
                    errBuf.count
                )
            }
        }

        let perfCores = Self.applePerformanceCoreCount()
        dylib.setParallelFor(modelsPtr, tinyAsrGcdParallelFor, nil, UInt32(perfCores))

        let count = dylib.langCount(modelsPtr)
        var langs: [String] = []
        for idx in 0..<count {
            if let cStr = dylib.lang(modelsPtr, idx) {
                langs.append(String(cString: cStr))
            }
        }

        self.dylib = dylib
        self.modelsPtr = modelsPtr
        self.supportedLanguages = langs
    }

    deinit {
        dylib.free(modelsPtr)
    }

    public static func defaultModelDirectory() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("OpenDictate/Models/tinyasr-dach-v2", isDirectory: true)
    }

    public static func candidateModelDirectories() -> [URL] {
        var dirs: [URL] = []
        if let bundled = Bundle.main.resourceURL?.appendingPathComponent("TinyASRModels", isDirectory: true) {
            dirs.append(bundled)
        }
        if let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            dirs.append(appSupport.appendingPathComponent("OpenDictate/Models/tinyasr-dach-v2", isDirectory: true))
            dirs.append(appSupport.appendingPathComponent("OpenDictate/models/tinyasr", isDirectory: true))
        }
        return dirs
    }

    public static func resolvedModelDirectory() -> URL? {
        candidateModelDirectories().first { resolveModelFiles(in: $0) != nil }
    }

    public static func isModelInstalled(in directory: URL? = nil) -> Bool {
        guard isRuntimeAvailable else { return false }
        if let directory {
            return resolveModelFiles(in: directory) != nil
        }
        return resolvedModelDirectory() != nil
    }

    private static let sharedLock = NSLock()
    private nonisolated(unsafe) static var cachedShared: (dir: URL, instance: TinyAsrTranscriber)?

    public static func shared() throws -> TinyAsrTranscriber {
        guard isRuntimeAvailable else { throw TinyAsrError.runtimeUnavailable }
        guard let dir = resolvedModelDirectory() else {
            let fallback =
                defaultModelDirectory()?.path ?? "~/Library/Application Support/OpenDictate/Models/tinyasr-dach-v2"
            throw TinyAsrError.modelFilesMissing(fallback)
        }
        sharedLock.lock()
        defer { sharedLock.unlock() }
        if let cached = cachedShared, cached.dir == dir {
            return cached.instance
        }
        let loaded = try TinyAsrTranscriber(directory: dir)
        cachedShared = (dir, loaded)
        return loaded
    }

    public static func warmInBackground() {
        guard isModelInstalled() else { return }
        Task.detached(priority: .utility) {
            _ = try? shared()
        }
    }

    public static func parseVocabularyEntries(_ prompt: String?) -> [String] {
        guard let prompt else { return [] }
        return
            prompt
            .components(separatedBy: CharacterSet(charactersIn: ",;\n"))
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
    }

    public static func transcribeLocalFile(
        audioURL: URL,
        language: String?,
        prompt: String?
    ) async throws -> String {
        let vocab = parseVocabularyEntries(prompt)
        let raw = try await Task.detached(priority: .userInitiated) {
            let engine = try shared()
            let pcm = try decodeAudioTo16kMono(url: audioURL)
            return try engine.transcribe(samples16k: pcm, language: language, vocabulary: vocab)
        }.value
        if language == nil || language?.lowercased().hasPrefix("de") == true {
            return TranscriptText.sanitize(SpokenNumbers.written(raw))
        }
        return TranscriptText.sanitize(raw)
    }

    public static func transcribeLocalData(
        audioData: Data,
        filename: String,
        language: String?,
        prompt: String?
    ) async throws -> String {
        let ext = (filename as NSString).pathExtension
        let suffix = ext.isEmpty ? "m4a" : ext
        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("opendictate-tinyasr-retry-\(UUID().uuidString).\(suffix)")
        try audioData.write(to: tempURL, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: tempURL.path)
        defer { try? FileManager.default.removeItem(at: tempURL) }
        return try await transcribeLocalFile(audioURL: tempURL, language: language, prompt: prompt)
    }

    public func supportsLanguage(_ code: String) -> Bool {
        matchLanguage(code) != nil
    }

    public func matchLanguage(_ code: String) -> String? {
        let trimmed = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if let exact = supportedLanguages.first(where: { $0.caseInsensitiveCompare(trimmed) == .orderedSame }) {
            return exact
        }
        let primary =
            trimmed.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map { $0.lowercased() }
            ?? trimmed.lowercased()
        return supportedLanguages.first {
            let cand =
                $0.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map { $0.lowercased() } ?? $0.lowercased()
            return cand == primary
        }
    }

    public func transcribe(
        samples16k: [Float],
        language: String? = "de",
        vocabulary: [String] = [],
        beam: UInt32 = 4
    ) throws -> String {
        let prepared = TinyAsrAudioConditioner.prepareBatchPcm16k(samples16k)
        if prepared.isEmpty { return "" }
        let resolvedLang = resolveLanguage(requested: language)
        let contextHint = TinyAsrAudioConditioner.contextHint(from: vocabulary)

        lock.lock()
        defer { lock.unlock() }

        var errBuf = [CChar](repeating: 0, count: 512)
        guard
            let filePtr = resolvedLang.withCString({ langCStr in
                dylib.fileNew(modelsPtr, langCStr, beam, &errBuf, errBuf.count)
            })
        else {
            throw TinyAsrError.recognitionFailed(Self.decodeCString(errBuf))
        }
        defer { dylib.fileFree(filePtr) }

        if !contextHint.isEmpty {
            contextHint.withCString { ctxCStr in
                "".withCString { emptyCStr in
                    dylib.fileSetContext(filePtr, ctxCStr, emptyCStr, emptyCStr, 1.5)
                }
            }
        }

        var allWords: [TinyAsrWord] = []
        let chunkSize = 32_000
        var offset = 0
        while offset < prepared.count {
            let end = min(offset + chunkSize, prepared.count)
            prepared[offset..<end].withUnsafeBufferPointer { buf in
                dylib.filePush(filePtr, buf.baseAddress, buf.count)
            }
            while let jsonPtr = dylib.fileNext(filePtr) {
                let words = try TinyAsrLiveState.parseFileWords(json: String(cString: jsonPtr))
                allWords.append(contentsOf: words)
            }
            offset = end
        }
        dylib.fileFinish(filePtr)
        while let jsonPtr = dylib.fileNext(filePtr) {
            let words = try TinyAsrLiveState.parseFileWords(json: String(cString: jsonPtr))
            allWords.append(contentsOf: words)
        }
        return TranscriptText.sanitize(TinyAsrLiveState.formatWords(allWords))
    }

    public func transcribe(
        audioURL: URL,
        language: String? = "de",
        vocabulary: [String] = [],
        beam: UInt32 = 4
    ) async throws -> String {
        let pcm = try Self.decodeAudioTo16kMono(url: audioURL)
        return try transcribe(samples16k: pcm, language: language, vocabulary: vocabulary, beam: beam)
    }

    public func startLiveSession(
        language: String? = "de",
        vocabulary: [String] = [],
        beam: UInt32 = 4
    ) throws -> LiveSession {
        let resolvedLang = resolveLanguage(requested: language)
        let contextHint = TinyAsrAudioConditioner.contextHint(from: vocabulary)
        var errBuf = [CChar](repeating: 0, count: 512)

        lock.lock()
        defer { lock.unlock() }

        guard
            let sessionPtr = resolvedLang.withCString({ langCStr in
                dylib.sessionNew(modelsPtr, langCStr, nil, beam, 0, &errBuf, errBuf.count)
            })
        else {
            throw TinyAsrError.recognitionFailed(Self.decodeCString(errBuf))
        }
        if !contextHint.isEmpty {
            contextHint.withCString { ctxCStr in
                "".withCString { emptyCStr in
                    dylib.sessionSetContext(sessionPtr, ctxCStr, emptyCStr, emptyCStr, 1.5)
                }
            }
        }
        return LiveSession(owner: self, dylib: dylib, sessionPtr: sessionPtr)
    }

    public final class LiveSession {
        private let owner: TinyAsrTranscriber
        private let dylib: TinyAsrDylib
        private var sessionPtr: OpaquePointer?
        private var state = TinyAsrLiveState()
        private var dcFilter = TinyAsrAudioConditioner.StreamingDcFilter()

        fileprivate init(owner: TinyAsrTranscriber, dylib: TinyAsrDylib, sessionPtr: OpaquePointer) {
            self.owner = owner
            self.dylib = dylib
            self.sessionPtr = sessionPtr
        }

        deinit {
            if let ptr = sessionPtr {
                dylib.sessionFree(ptr)
            }
        }

        public func push(samples16k: [Float]) throws -> TinyAsrLiveState {
            guard let ptr = sessionPtr, !samples16k.isEmpty else { return state }
            let clean = dcFilter.process(samples16k)
            let jsonPtr = clean.withUnsafeBufferPointer { buf in
                dylib.sessionPush(ptr, buf.baseAddress, buf.count)
            }
            if let jsonPtr {
                try state.applyEventsJSON(String(cString: jsonPtr))
            }
            return state
        }

        public func finish() throws -> String {
            guard let ptr = sessionPtr else { return state.committedText }
            let jsonStr = dylib.sessionFinish(ptr).map { String(cString: $0) }
            let finalText = try state.finish(eventsJSON: jsonStr)
            dylib.sessionFree(ptr)
            sessionPtr = nil
            return TranscriptText.sanitize(finalText)
        }
    }

    private func resolveLanguage(requested: String?) -> String {
        if let requested, let matched = matchLanguage(requested) {
            return matched
        }
        return matchLanguage("de") ?? supportedLanguages.first ?? "de"
    }

    private static func applePerformanceCoreCount() -> Int {
        var count: Int32 = 0
        var size = MemoryLayout<Int32>.size
        if sysctlbyname("hw.perflevel0.physicalcpu", &count, &size, nil, 0) == 0, count > 0 {
            return min(Int(count), 4)
        }
        return min(max(ProcessInfo.processInfo.activeProcessorCount / 2, 1), 4)
    }

    private static func decodeCString(_ buf: [CChar]) -> String {
        String(decoding: buf.prefix(while: { $0 != 0 }).map(UInt8.init(bitPattern:)), as: UTF8.self)
    }

    private static func resolveModelFiles(in directory: URL) -> (asr: URL, vad: URL, para: URL?)? {
        let fm = FileManager.default
        let asrNames = [
            "opendictate-tinyasr-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2-schweiz.tzf.gz",
            "opendictate-tinyasr-dach-en-v2.tzf.gz",
            "opendictate-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2.tzf",
            "opendictate-dach-v1-qat.tzf.gz",
            "opendictate-dach-v1.tzf.gz",
            "opendictate-dach-v1-qat.tzf",
            "opendictate-dach-v1.tzf",
            "model.tzf.gz",
            "model.tzf"
        ]
        let vadNames = ["silero_vad.onnx.gz", "silero_vad.onnx"]
        let paraNames = ["tinypar.tpar.gz", "tinypar.tpar"]

        guard
            let asr = asrNames.map({ directory.appendingPathComponent($0) })
                .first(where: { fm.isReadableFile(atPath: $0.path) }),
            let vad = vadNames.map({ directory.appendingPathComponent($0) })
                .first(where: { fm.isReadableFile(atPath: $0.path) })
        else {
            return nil
        }
        let para = paraNames.map { directory.appendingPathComponent($0) }
            .first(where: { fm.isReadableFile(atPath: $0.path) })
        return (asr, vad, para)
    }

    private static func readPlainOrGzip(url: URL, maxBytes: Int) throws -> Data {
        let raw = try Data(contentsOf: url)
        guard raw.count >= 2, raw[raw.startIndex] == 0x1f, raw[raw.index(after: raw.startIndex)] == 0x8b else {
            guard raw.count <= maxBytes else {
                throw TinyAsrError.decompressionFailed(url.lastPathComponent)
            }
            return raw
        }
        return try gunzip(raw, maxBytes: maxBytes, label: url.lastPathComponent)
    }

    private static func gunzip(_ compressed: Data, maxBytes: Int, label: String) throws -> Data {
        var stream = z_stream()
        let initStatus = inflateInit2_(&stream, 15 + 32, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard initStatus == Z_OK else {
            throw TinyAsrError.decompressionFailed(label)
        }
        defer { inflateEnd(&stream) }

        var output = Data()
        output.reserveCapacity(min(compressed.count * 2, maxBytes))
        let chunkCap = 65_536
        var chunk = [UInt8](repeating: 0, count: chunkCap)

        try compressed.withUnsafeBytes { inBuf in
            guard let base = inBuf.bindMemory(to: Bytef.self).baseAddress else { return }
            stream.next_in = UnsafeMutablePointer<Bytef>(mutating: base)
            stream.avail_in = uInt(compressed.count)

            while true {
                let status: Int32 = chunk.withUnsafeMutableBufferPointer { outBuf in
                    stream.next_out = outBuf.baseAddress
                    stream.avail_out = uInt(chunkCap)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                let produced = chunkCap - Int(stream.avail_out)
                if produced > 0 {
                    if output.count + produced > maxBytes {
                        throw TinyAsrError.decompressionFailed(label)
                    }
                    output.append(chunk, count: produced)
                }
                if status == Z_STREAM_END {
                    break
                }
                if status != Z_OK {
                    throw TinyAsrError.decompressionFailed(label)
                }
                if stream.avail_in == 0 && produced == 0 {
                    throw TinyAsrError.decompressionFailed(label)
                }
            }
        }
        return output
    }

    private static func decodeAudioTo16kMono(url: URL) throws -> [Float] {
        let file = try AVAudioFile(forReading: url)
        guard
            let targetFormat = AVAudioFormat(
                commonFormat: .pcmFormatFloat32,
                sampleRate: 16_000,
                channels: 1,
                interleaved: false
            ),
            let converter = AVAudioConverter(from: file.processingFormat, to: targetFormat)
        else {
            throw TinyAsrError.invalidAudioFile
        }
        let ratio = 16_000.0 / max(file.processingFormat.sampleRate, 1.0)
        let estimatedFrames = AVAudioFrameCount(Double(file.length) * ratio + 4096)
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: max(estimatedFrames, 4096))
        else {
            throw TinyAsrError.invalidAudioFile
        }

        var readError: NSError?
        var reachedEOF = false
        let status = converter.convert(to: outBuffer, error: &readError) { _, outStatus in
            if reachedEOF {
                outStatus.pointee = .endOfStream
                return nil
            }
            guard let inBuf = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 4096) else {
                outStatus.pointee = .endOfStream
                return nil
            }
            do {
                try file.read(into: inBuf)
                if inBuf.frameLength == 0 {
                    reachedEOF = true
                    outStatus.pointee = .endOfStream
                    return nil
                }
                outStatus.pointee = .haveData
                return inBuf
            } catch {
                reachedEOF = true
                outStatus.pointee = .endOfStream
                return nil
            }
        }
        if status == .error || readError != nil {
            throw TinyAsrError.invalidAudioFile
        }
        guard let channel = outBuffer.floatChannelData?[0] else {
            return []
        }
        return Array(UnsafeBufferPointer(start: channel, count: Int(outBuffer.frameLength)))
    }
}
