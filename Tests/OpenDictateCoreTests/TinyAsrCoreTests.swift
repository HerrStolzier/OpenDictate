import Foundation
import OpenDictateCore
import Testing

@Suite("TinyASR Core Protocol & Audio Conditioning")
struct TinyAsrCoreTests {
    @Test("Reduces streaming partial, commit, and replace events cleanly")
    func reducesStreamingEvents() throws {
        var state = TinyAsrLiveState()
        try state.applyEventsJSON(
            #"[{"type":"partial","open":[{"text":"Ich","start":0.1,"end":0.3}],"tail":[{"text":"bin...","start":0.3,"end":0.6}]}]"#
        )
        #expect(state.committedText.isEmpty)
        #expect(state.partialText == "Ich bin...")
        #expect(state.previewText == "Ich bin...")

        try state.applyEventsJSON(
            #"[{"type":"commit","words":[{"text":"Ich","start":0.1,"end":0.3},{"text":"bin","start":0.3,"end":0.5},{"text":"bereit.","start":0.5,"end":0.9}]},{"type":"eou","at":1.1,"p":0.94}]"#
        )
        #expect(state.committedText == "Ich bin bereit.")
        #expect(state.partialText.isEmpty)
        #expect(state.previewText == "Ich bin bereit.")
        #expect((state.lastEouProbability ?? 0) > 0.9)

        let finished = try state.finish(
            eventsJSON:
                #"[{"type":"replace","words":[{"text":"Ich","start":0.1,"end":0.3},{"text":"bin","start":0.3,"end":0.5},{"text":"\n\n","start":0.5,"end":0.5,"join":true},{"text":"bereit","start":0.5,"end":0.9},{"text":"!","start":0.9,"end":0.9,"join":true}]}]"#
        )
        #expect(finished == "Ich bin\n\nbereit!")
    }

    @Test("Removes DC bias and gently lifts quiet audio without trimming outer silence")
    func conditionsQuietBatchAudio() {
        var raw = [Float](repeating: 0.04, count: 8_000)
        for i in 0..<16_000 {
            let phase = 2.0 * Float.pi * 200.0 * Float(i) / 16_000.0
            raw.append(0.04 + 0.015 * sin(phase))
        }
        raw.append(contentsOf: [Float](repeating: 0.04, count: 8_000))

        let prepared = TinyAsrAudioConditioner.prepareBatchPcm16k(raw)
        #expect(prepared.count == raw.count)
        let mean = prepared.reduce(0, +) / Float(prepared.count)
        #expect(abs(mean) < 1e-4)
        let speechPeak = prepared[8_000..<24_000].reduce(Float(0)) { max($0, abs($1)) }
        #expect(speechPeak > 0.06 && speechPeak <= 0.98)
    }

    @Test("Extracts deduplicated targets from personal vocabulary rules")
    func buildsVocabularyContextHint() {
        let hint = TinyAsrAudioConditioner.contextHint(from: [
            "open diktat -> OpenDictate",
            "Zürich",
            "OpenDictate",
            "x",
            "sigi -> Siggi"
        ])
        #expect(hint == "OpenDictate, Zürich, Siggi")
    }
}
