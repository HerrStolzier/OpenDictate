import Foundation
import Testing

@testable import OpenDictate

@Suite("TinyASR macOS Dynamic Runtime & Apple GCD")
struct TinyAsrTranscriberTests {
    @Test("Loads native TinyASR dylib and executes via Apple GCD when local runtime is built")
    func loadsAndRunsViaGcdWhenAvailable() throws {
        guard TinyAsrTranscriber.isRuntimeAvailable else {
            return
        }
        #expect(TinyAsrTranscriber.runtimeVersion == 10)

        let benchDir = URL(
            fileURLWithPath: "/Users/basti/opendictate-models/tinyasr-dach-phase0-bench", isDirectory: true)
        let smokeTzf = benchDir.appendingPathComponent("smoke_dach.tzf.gz")
        let stockTzf = benchDir.appendingPathComponent("models/fr-de.tzf.gz")
        let vadGz = benchDir.appendingPathComponent("models/silero_vad.onnx.gz")
        let fm = FileManager.default
        let chosenTzf: URL? =
            if fm.isReadableFile(atPath: smokeTzf.path) {
                smokeTzf
            } else if fm.isReadableFile(atPath: stockTzf.path) {
                stockTzf
            } else {
                nil
            }

        guard let chosenTzf, fm.isReadableFile(atPath: vadGz.path) else {
            return
        }

        let tempDir = fm.temporaryDirectory.appendingPathComponent(
            "tinyasr-macos-test-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: tempDir) }

        try fm.copyItem(at: chosenTzf, to: tempDir.appendingPathComponent("opendictate-dach-v1.tzf.gz"))
        try fm.copyItem(at: vadGz, to: tempDir.appendingPathComponent("silero_vad.onnx.gz"))

        let transcriber = try TinyAsrTranscriber(directory: tempDir)
        #expect(transcriber.supportsLanguage("de-CH"))

        let silence = [Float](repeating: 0, count: 8_000)
        let batch = try transcriber.transcribe(
            samples16k: silence,
            language: "de",
            vocabulary: ["open diktat -> OpenDictate", "Grüezi"]
        )
        #expect(batch.isEmpty)

        let live = try transcriber.startLiveSession(language: "de", vocabulary: ["OpenDictate"])
        let state = try live.push(samples16k: silence)
        #expect(state.previewText.isEmpty)
        #expect(try live.finish().isEmpty)
    }
}
