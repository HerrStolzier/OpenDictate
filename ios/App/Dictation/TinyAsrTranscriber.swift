import AVFoundation
import Darwin
import Dispatch
import Foundation
import OpenDictateCore
import zlib

private typealias IOSTinyAsrTaskFn = @convention(c) (UnsafeMutableRawPointer?, Int) -> Void
private typealias IOSTinyAsrParallelForFn =
    @convention(c) (
        UnsafeMutableRawPointer?, Int, IOSTinyAsrTaskFn?, UnsafeMutableRawPointer?
    ) -> Void

private let iosTinyAsrGcdParallelFor: IOSTinyAsrParallelForFn = { _, count, task, ctx in
    guard let task, count > 0 else { return }
    let ctxBits = Int(bitPattern: ctx)
    DispatchQueue.concurrentPerform(iterations: count) { index in
        task(UnsafeMutableRawPointer(bitPattern: ctxBits), index)
    }
}

/// Compact (~36 MB INT4 `.tzf.gz`, Apache-2.0) Zapformer/Zipformer speech recognizer on iPhone.
///
/// Runs zero-dependency `tinyasr` scheduled onto Apple performance cores via GCD `dispatch_apply_f`,
/// enabling instant `< 100 ms` startup, `< 80 MB` RAM footprint, personal vocabulary biasing,
/// and live partial-word streaming without waiting for a 500 MB Core ML Neural Engine compile.
enum TinyAsrTranscriber {
    static var directory: URL {
        let caches =
            FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return caches.appendingPathComponent("TinyASR/tinyasr-dach-v1", isDirectory: true)
    }

    static var bundledDirectory: URL? {
        if let dir = Bundle.main.resourceURL?.appendingPathComponent("TinyASRModels", isDirectory: true),
            resolveFiles(in: dir) != nil
        {
            return dir
        }
        if let root = Bundle.main.resourceURL, resolveFiles(in: root) != nil {
            return root
        }
        return nil
    }

    static var activeDirectory: URL? {
        if resolveFiles(in: directory) != nil { return directory }
        return bundledDirectory
    }

    static var isRuntimeLinked: Bool { TinyAsrIOSBridge.shared != nil }

    static var isBundled: Bool { isRuntimeLinked && bundledDirectory != nil }

    static var isInstalled: Bool {
        isRuntimeLinked && activeDirectory != nil
    }

    static func hasModelFiles(in dir: URL) -> Bool {
        resolveFiles(in: dir) != nil
    }

    static func prepare() {
        guard let dir = activeDirectory else { return }
        Task { _ = try? await LoadedTinyAsr.shared.instance(directory: dir) }
    }

    static func transcribe(
        _ audio: Data,
        language: String = "de",
        vocabulary: [String] = []
    ) async throws -> String {
        guard !audio.isEmpty else { throw DictationFailure.tooShort }
        guard let dir = activeDirectory else { throw DictationFailure.localModelMissing }
        let samples = try decodeAudioDataTo16kMono(audio)
        return try await transcribe(samples: samples, language: language, vocabulary: vocabulary, in: dir)
    }

    static func transcribe(
        samples: [Float],
        language: String = "de",
        vocabulary: [String] = [],
        in modelDirectory: URL? = nil
    ) async throws -> String {
        if samples.isEmpty { return "" }
        guard let dir = modelDirectory ?? activeDirectory else { throw DictationFailure.localModelMissing }
        let runtime = try await LoadedTinyAsr.shared.instance(directory: dir)
        return try runtime.transcribe(samples16k: samples, language: language, vocabulary: vocabulary)
    }

    static func startLiveSession(
        language: String = "de",
        vocabulary: [String] = [],
        in modelDirectory: URL? = nil
    ) async throws -> TinyAsrIOSInstance.LiveSession {
        guard let dir = modelDirectory ?? activeDirectory else { throw DictationFailure.localModelMissing }
        let runtime = try await LoadedTinyAsr.shared.instance(directory: dir)
        return try runtime.startLiveSession(language: language, vocabulary: vocabulary)
    }

    private static func decodeAudioDataTo16kMono(_ audio: Data) throws -> [Float] {
        let scratch = FileManager.default.temporaryDirectory.appendingPathComponent(
            "TinyAsrDecode", isDirectory: true)
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        let tmp = scratch.appendingPathComponent(UUID().uuidString).appendingPathExtension("m4a")
        defer { try? FileManager.default.removeItem(at: tmp) }
        try audio.write(to: tmp, options: [.completeFileProtectionUntilFirstUserAuthentication])

        let file = try AVAudioFile(forReading: tmp)
        let srcFormat = file.processingFormat
        guard
            let dstFormat = AVAudioFormat(
                commonFormat: .pcmFormatFloat32, sampleRate: 16_000, channels: 1, interleaved: false),
            let converter = AVAudioConverter(from: srcFormat, to: dstFormat)
        else {
            throw DictationFailure.recordingUnreadable
        }
        let estimatedOutFrames = AVAudioFrameCount(
            max(1024, Int((Double(file.length) * 16_000.0 / max(srcFormat.sampleRate, 1.0)).rounded(.up)) + 1024))
        guard let outBuf = AVAudioPCMBuffer(pcmFormat: dstFormat, frameCapacity: estimatedOutFrames) else {
            throw DictationFailure.recordingUnreadable
        }
        var decodeError: NSError?
        var reachedEOF = false
        let status = converter.convert(to: outBuf, error: &decodeError) { _, outStatus in
            if reachedEOF {
                outStatus.pointee = .endOfStream
                return nil
            }
            let chunkFrames: AVAudioFrameCount = 4096
            guard let inBuf = AVAudioPCMBuffer(pcmFormat: srcFormat, frameCapacity: chunkFrames) else {
                outStatus.pointee = .endOfStream
                reachedEOF = true
                return nil
            }
            do {
                try file.read(into: inBuf, frameCount: chunkFrames)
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
        if status == .error || decodeError != nil || outBuf.frameLength == 0 {
            throw DictationFailure.recordingUnreadable
        }
        guard let channel = outBuf.floatChannelData?[0] else {
            throw DictationFailure.recordingUnreadable
        }
        return Array(UnsafeBufferPointer(start: channel, count: Int(outBuf.frameLength)))
    }

    fileprivate static func resolveFiles(in dir: URL) -> (asr: URL, vad: URL, para: URL?)? {
        let fm = FileManager.default
        let asrCandidates = [
            "opendictate-tinyasr-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2-schweiz.tzf.gz",
            "opendictate-dach-v2.tzf.gz",
            "opendictate-dach-v1-qat.tzf.gz",
            "opendictate-dach-v1.tzf.gz",
            "opendictate-tinyasr-dach-v2.tzf",
            "opendictate-dach-v1-qat.tzf",
            "opendictate-dach-v1.tzf",
            "model.tzf.gz",
            "model.tzf"
        ]
        let vadCandidates = ["silero_vad.onnx.gz", "silero_vad.onnx"]
        let paraCandidates = ["tinypar.tpar.gz", "tinypar.tpar"]
        guard
            let asr = asrCandidates.map({ dir.appendingPathComponent($0) })
                .first(where: { fm.isReadableFile(atPath: $0.path) }),
            let vad = vadCandidates.map({ dir.appendingPathComponent($0) })
                .first(where: { fm.isReadableFile(atPath: $0.path) })
        else {
            return nil
        }
        let para = paraCandidates.map { dir.appendingPathComponent($0) }
            .first(where: { fm.isReadableFile(atPath: $0.path) })
        return (asr, vad, para)
    }
}

private actor LoadedTinyAsr {
    static let shared = LoadedTinyAsr()
    private var cached: (path: String, instance: TinyAsrIOSInstance)?

    func instance(directory: URL) throws -> TinyAsrIOSInstance {
        if let cached, cached.path == directory.path {
            return cached.instance
        }
        let fresh = try TinyAsrIOSInstance(directory: directory)
        cached = (directory.path, fresh)
        return fresh
    }
}

private final class TinyAsrIOSBridge: @unchecked Sendable {
    static let shared: TinyAsrIOSBridge? = TinyAsrIOSBridge.open()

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
            OpaquePointer?, IOSTinyAsrParallelForFn?, UnsafeMutableRawPointer?, UInt32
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
            let _: FnVersion = sym("tinyasr_version"),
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

    private static func open() -> TinyAsrIOSBridge? {
        if let selfImage = dlopen(nil, RTLD_NOW), dlsym(selfImage, "tinyasr_version") != nil,
            let bridge = TinyAsrIOSBridge(handle: selfImage)
        {
            return bridge
        }
        if let fw = Bundle.main.privateFrameworksPath {
            let path = (fw as NSString).appendingPathComponent("TinyAsr.framework/TinyAsr")
            if let handle = dlopen(path, RTLD_NOW | RTLD_LOCAL), let bridge = TinyAsrIOSBridge(handle: handle) {
                return bridge
            }
        }
        return nil
    }
}

final class TinyAsrIOSInstance: @unchecked Sendable {
    private let bridge: TinyAsrIOSBridge
    private let modelsPtr: OpaquePointer
    private let supportedLanguages: [String]
    private let lock = NSLock()

    init(directory: URL) throws {
        guard let bridge = TinyAsrIOSBridge.shared else {
            throw DictationFailure.localModelMissing
        }
        guard let files = TinyAsrTranscriber.resolveFiles(in: directory) else {
            throw DictationFailure.localModelMissing
        }
        let asrData = try Self.readPlainOrGzip(files.asr, maxBytes: 128 * 1024 * 1024)
        let vadData = try Self.readPlainOrGzip(files.vad, maxBytes: 16 * 1024 * 1024)
        var errBuf = [CChar](repeating: 0, count: 512)
        let ptr: OpaquePointer? = asrData.withUnsafeBytes { asrRaw in
            vadData.withUnsafeBytes { vadRaw in
                bridge.load(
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
            throw DictationFailure.localModelFailed(Self.decodeCString(errBuf))
        }
        if let paraURL = files.para, let paraData = try? Self.readPlainOrGzip(paraURL, maxBytes: 16 * 1024 * 1024) {
            _ = paraData.withUnsafeBytes { paraRaw in
                bridge.setPara(
                    modelsPtr,
                    paraRaw.bindMemory(to: UInt8.self).baseAddress,
                    paraData.count,
                    &errBuf,
                    errBuf.count
                )
            }
        }
        var perfCores: Int32 = 2
        var size = MemoryLayout<Int32>.size
        if sysctlbyname("hw.perflevel0.physicalcpu", &perfCores, &size, nil, 0) != 0 || perfCores <= 0 {
            perfCores = 2
        }
        bridge.setParallelFor(modelsPtr, iosTinyAsrGcdParallelFor, nil, UInt32(min(max(perfCores, 1), 4)))

        var langs: [String] = []
        for idx in 0..<bridge.langCount(modelsPtr) {
            if let cStr = bridge.lang(modelsPtr, idx) {
                langs.append(String(cString: cStr))
            }
        }
        self.bridge = bridge
        self.modelsPtr = modelsPtr
        self.supportedLanguages = langs
    }

    deinit {
        bridge.free(modelsPtr)
    }

    func transcribe(samples16k: [Float], language: String, vocabulary: [String]) throws -> String {
        let prepared = TinyAsrAudioConditioner.prepareBatchPcm16k(samples16k)
        if prepared.isEmpty { return "" }
        let lang = matchLanguage(language) ?? supportedLanguages.first ?? "de"
        let hint = TinyAsrAudioConditioner.contextHint(from: vocabulary)

        lock.lock()
        defer { lock.unlock() }

        var errBuf = [CChar](repeating: 0, count: 512)
        guard
            let filePtr = lang.withCString({ langCStr in
                bridge.fileNew(modelsPtr, langCStr, 4, &errBuf, errBuf.count)
            })
        else {
            throw DictationFailure.localModelFailed(Self.decodeCString(errBuf))
        }
        defer { bridge.fileFree(filePtr) }

        if !hint.isEmpty {
            hint.withCString { ctxCStr in
                "".withCString { emptyCStr in
                    bridge.fileSetContext(filePtr, ctxCStr, emptyCStr, emptyCStr, 1.5)
                }
            }
        }
        var words: [TinyAsrWord] = []
        var offset = 0
        while offset < prepared.count {
            let end = min(offset + 32_000, prepared.count)
            prepared[offset..<end].withUnsafeBufferPointer { buf in
                bridge.filePush(filePtr, buf.baseAddress, buf.count)
            }
            while let jsonPtr = bridge.fileNext(filePtr) {
                words.append(contentsOf: try TinyAsrLiveState.parseFileWords(json: String(cString: jsonPtr)))
            }
            offset = end
        }
        bridge.fileFinish(filePtr)
        while let jsonPtr = bridge.fileNext(filePtr) {
            words.append(contentsOf: try TinyAsrLiveState.parseFileWords(json: String(cString: jsonPtr)))
        }
        return TranscriptText.sanitize(TinyAsrLiveState.formatWords(words))
    }

    func startLiveSession(language: String, vocabulary: [String]) throws -> LiveSession {
        let lang = matchLanguage(language) ?? supportedLanguages.first ?? "de"
        let hint = TinyAsrAudioConditioner.contextHint(from: vocabulary)
        var errBuf = [CChar](repeating: 0, count: 512)

        lock.lock()
        defer { lock.unlock() }

        guard
            let ptr = lang.withCString({ langCStr in
                bridge.sessionNew(modelsPtr, langCStr, nil, 4, 0, &errBuf, errBuf.count)
            })
        else {
            throw DictationFailure.localModelFailed(Self.decodeCString(errBuf))
        }
        if !hint.isEmpty {
            hint.withCString { ctxCStr in
                "".withCString { emptyCStr in
                    bridge.sessionSetContext(ptr, ctxCStr, emptyCStr, emptyCStr, 1.5)
                }
            }
        }
        return LiveSession(owner: self, bridge: bridge, ptr: ptr)
    }

    final class LiveSession {
        private let owner: TinyAsrIOSInstance
        private let bridge: TinyAsrIOSBridge
        private var ptr: OpaquePointer?
        private var state = TinyAsrLiveState()
        private var dcFilter = TinyAsrAudioConditioner.StreamingDcFilter()

        fileprivate init(owner: TinyAsrIOSInstance, bridge: TinyAsrIOSBridge, ptr: OpaquePointer) {
            self.owner = owner
            self.bridge = bridge
            self.ptr = ptr
        }

        deinit {
            if let ptr {
                owner.lock.lock()
                bridge.sessionFree(ptr)
                owner.lock.unlock()
            }
        }

        func push(samples16k: [Float]) throws -> TinyAsrLiveState {
            guard !samples16k.isEmpty else { return state }
            let clean = dcFilter.process(samples16k)
            owner.lock.lock()
            defer { owner.lock.unlock() }
            guard let ptr else { return state }
            let jsonPtr = clean.withUnsafeBufferPointer { buf in
                bridge.sessionPush(ptr, buf.baseAddress, buf.count)
            }
            if let jsonPtr {
                try state.applyEventsJSON(String(cString: jsonPtr))
            }
            return state
        }

        func finish() throws -> String {
            owner.lock.lock()
            defer { owner.lock.unlock() }
            guard let current = ptr else { return state.committedText }
            let json = bridge.sessionFinish(current).map { String(cString: $0) }
            let final = try state.finish(eventsJSON: json)
            bridge.sessionFree(current)
            ptr = nil
            return TranscriptText.sanitize(final)
        }
    }

    private func matchLanguage(_ code: String) -> String? {
        let primary =
            code.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map { $0.lowercased() } ?? code.lowercased()
        return supportedLanguages.first {
            let cand =
                $0.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map { $0.lowercased() } ?? $0.lowercased()
            return cand == primary
        }
    }

    private static func decodeCString(_ buf: [CChar]) -> String {
        String(decoding: buf.prefix(while: { $0 != 0 }).map(UInt8.init(bitPattern:)), as: UTF8.self)
    }

    private static func readPlainOrGzip(_ url: URL, maxBytes: Int) throws -> Data {
        let raw = try Data(contentsOf: url)
        guard raw.count >= 2, raw[raw.startIndex] == 0x1f, raw[raw.index(after: raw.startIndex)] == 0x8b else {
            return raw
        }
        var stream = z_stream()
        guard inflateInit2_(&stream, 15 + 32, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else {
            throw DictationFailure.localModelFailed("zlib init")
        }
        defer { inflateEnd(&stream) }
        var output = Data()
        let cap = 65_536
        var chunk = [UInt8](repeating: 0, count: cap)
        try raw.withUnsafeBytes { inBuf in
            guard let base = inBuf.bindMemory(to: Bytef.self).baseAddress else { return }
            stream.next_in = UnsafeMutablePointer<Bytef>(mutating: base)
            stream.avail_in = uInt(raw.count)
            while true {
                let status: Int32 = chunk.withUnsafeMutableBufferPointer { outBuf in
                    stream.next_out = outBuf.baseAddress
                    stream.avail_out = uInt(cap)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                let produced = cap - Int(stream.avail_out)
                if produced > 0 {
                    if output.count + produced > maxBytes {
                        throw DictationFailure.localModelFailed("gzip size limit")
                    }
                    output.append(chunk, count: produced)
                }
                if status == Z_STREAM_END { break }
                if status != Z_OK { throw DictationFailure.localModelFailed("gzip corrupt") }
            }
        }
        return output
    }
}

/// Strictly ordered FIFO live audio streamer for 16 kHz mono microphone chunks.
/// Appends synchronously on the CoreAudio realtime tap thread under a lock without spawning
/// unordered unstructured tasks, then drains sequentially on a single actor into `TinyASR`.
final class TinyAsrLiveAudioStream: @unchecked Sendable {
    fileprivate final class SampleQueue: @unchecked Sendable {
        private let lock = NSLock()
        private var samples: [Float] = []
        private var draining = false
        private var closed = false

        /// Appends samples in exact arrival order. Returns `true` when the caller
        /// should wake the single serial drain task.
        func enqueue(_ chunk: [Float], wakeThreshold: Int = 1600) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            guard !closed else { return false }
            samples.append(contentsOf: chunk)
            guard !draining, samples.count >= wakeThreshold else { return false }
            draining = true
            return true
        }

        /// Takes the next batch if at least `minCount` samples are waiting;
        /// otherwise marks draining idle atomically so the next `enqueue` wakes it.
        func takeBatchOrIdle(minCount: Int = 1600) -> [Float]? {
            lock.lock()
            defer { lock.unlock() }
            guard !closed, samples.count >= minCount else {
                draining = false
                return nil
            }
            let out = samples
            samples.removeAll(keepingCapacity: true)
            return out
        }

        func closeAndDrainRemaining() -> [Float] {
            lock.lock()
            defer { lock.unlock() }
            closed = true
            draining = false
            let out = samples
            samples.removeAll(keepingCapacity: false)
            return out
        }
    }

    private let queue = SampleQueue()
    private let worker: TinyAsrLiveStreamActor

    init(vocabulary: [String], onPreview: @escaping @Sendable (String) -> Void) {
        self.worker = TinyAsrLiveStreamActor(vocabulary: vocabulary, onPreview: onPreview)
    }

    func feed(samples16k: [Float]) {
        guard !samples16k.isEmpty else { return }
        guard queue.enqueue(samples16k) else { return }
        let q = queue
        let actor = worker
        Task { await actor.drain(from: q) }
    }

    func finish() async -> String? {
        let q = queue
        return await worker.finish(from: q)
    }

    func cancel() {
        _ = queue.closeAndDrainRemaining()
        let actor = worker
        Task { await actor.cancel() }
    }
}

private actor TinyAsrLiveStreamActor {
    private let vocabulary: [String]
    private let onPreview: @Sendable (String) -> Void
    private var session: TinyAsrIOSInstance.LiveSession?
    private var closed = false
    private var failed = false
    private var lastPublishTime: TimeInterval = 0
    private var lastPublishedText = ""

    init(vocabulary: [String], onPreview: @escaping @Sendable (String) -> Void) {
        self.vocabulary = vocabulary
        self.onPreview = onPreview
    }

    func drain(from queue: TinyAsrLiveAudioStream.SampleQueue) async {
        while let batch = queue.takeBatchOrIdle(minCount: 1600) {
            guard !closed, !failed else { return }
            do {
                if session == nil {
                    session = try await TinyAsrTranscriber.startLiveSession(
                        language: "de", vocabulary: vocabulary)
                }
                if let state = try session?.push(samples16k: batch) {
                    let preview = state.previewText.trimmingCharacters(in: .whitespacesAndNewlines)
                    let now = Date().timeIntervalSince1970
                    if !preview.isEmpty, preview != lastPublishedText,
                        lastPublishedText.isEmpty || now - lastPublishTime >= 0.14
                    {
                        lastPublishedText = preview
                        lastPublishTime = now
                        onPreview(preview)
                    }
                }
            } catch {
                failed = true
                session = nil
                return
            }
        }
    }

    func finish(from queue: TinyAsrLiveAudioStream.SampleQueue) async -> String? {
        let tail = queue.closeAndDrainRemaining()
        guard !closed else { return nil }
        closed = true
        guard !failed else {
            session = nil
            return nil
        }
        do {
            if session == nil, !tail.isEmpty {
                session = try await TinyAsrTranscriber.startLiveSession(
                    language: "de", vocabulary: vocabulary)
            }
            if !tail.isEmpty {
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
        session = nil
    }
}
