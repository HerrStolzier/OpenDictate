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
        try Data([1, 2, 3]).write(to: dir.appendingPathComponent("opendictate-dach-v1-qat.tzf.gz"))
        #expect(!TinyAsrTranscriber.hasModelFiles(in: dir))
        try Data([4, 5, 6]).write(to: dir.appendingPathComponent("silero_vad.onnx"))
        #expect(TinyAsrTranscriber.hasModelFiles(in: dir))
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
