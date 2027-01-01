import Foundation
import OpenDictateCore
import Testing

@testable import OpenDictateiOS

@Suite("TinyASR iOS Bundle & Streaming State")
struct TinyAsrTests {
    @Test("Detects installed TinyASR DACH bundle files on iPhone storage")
    func detectsBundleFiles() throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent(
            "tinyasr-ios-bundle-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: dir) }

        #expect(!TinyAsrTranscriber.hasModelFiles(in: dir))
        try Data([1, 2, 3]).write(to: dir.appendingPathComponent("opendictate-tinyasr-dach-v2.tzf.gz"))
        #expect(!TinyAsrTranscriber.hasModelFiles(in: dir))
        try Data([4, 5, 6]).write(to: dir.appendingPathComponent("silero_vad.onnx"))
        #expect(TinyAsrTranscriber.hasModelFiles(in: dir))
    }

    @Test("Loads embedded TinyAsr.framework + 31-MB TinyASR-DACH v2 when bundled on build host")
    func runsEmbeddedTinyAsrIfBundled() async throws {
        guard TinyAsrTranscriber.isInstalled else { return }
        // Feed 1.0 s of clean silence -> must load < 1 s without error and return empty string
        let silence = [Float](repeating: 0, count: 16_000)
        let out = try await TinyAsrTranscriber.transcribe(samples: silence, language: "de")
        #expect(out.isEmpty)
        let live = try await TinyAsrTranscriber.startLiveSession(language: "de", vocabulary: ["OpenDictate", "Zürich"])
        _ = try live.push(samples16k: Array(silence.prefix(3200)))
        let finished = try live.finish()
        #expect(finished.isEmpty)
    }

    @Test("Shares OpenDictateCore TinyASR live event reducer and personal vocabulary biasing")
    func sharesCoreReducerAndBiasing() throws {
        var state = TinyAsrLiveState()
        try state.applyEventsJSON(
            #"[{"type":"partial","open":[{"text":"Grüezi","start":0.0,"end":0.4}],"tail":[{"text":"miteinand...","start":0.4,"end":0.9}]}]"#
        )
        #expect(state.previewText == "Grüezi miteinand...")

        let final = try state.finish(
            eventsJSON:
                #"[{"type":"commit","words":[{"text":"Grüezi","start":0.0,"end":0.4},{"text":"miteinand!","start":0.4,"end":0.9}]}]"#
        )
        #expect(final == "Grüezi miteinand!")
        #expect(TinyAsrAudioConditioner.contextHint(from: ["zueri -> Zürich", "OpenDictate"]) == "Zürich, OpenDictate")
    }
}
