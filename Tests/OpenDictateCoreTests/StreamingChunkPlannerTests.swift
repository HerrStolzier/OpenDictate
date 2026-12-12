import Foundation
import OpenDictateCore
import Testing

@Suite("Streaming pause chunking")
struct StreamingChunkPlannerTests {
    private let sampleRate = 16_000
    private let windowSamples = 800  // 50 ms at 16 kHz

    private mutating func feed(
        _ planner: inout StreamingChunkPlanner,
        seconds: TimeInterval,
        db: Float,
        into spans: inout [AudioChunkSpan]
    ) {
        let windows = Int((seconds / 0.05).rounded())
        for _ in 0..<windows {
            if let span = planner.append(sampleCount: windowSamples, db: db) {
                spans.append(span)
            }
        }
    }

    @Test func splitsFortyFiveSecondDictationAtNaturalPausesUnderWindowLimit() {
        var planner = StreamingChunkPlanner()
        var spans: [AudioChunkSpan] = []

        // Three spoken sentences (~12 s, ~11 s, ~10 s) separated by 0.7 s pauses,
        // plus a short 4 s tail at the end.
        let pattern: [(TimeInterval, Float)] = [
            (0.4, -70),
            (12.0, -18),
            (0.7, -65),
            (11.0, -20),
            (0.7, -68),
            (10.0, -19),
            (0.7, -66),
            (4.0, -21),
            (0.2, -65)
        ]

        var helper = self
        for (duration, db) in pattern {
            helper.feed(&planner, seconds: duration, db: db, into: &spans)
        }
        if let tail = planner.finish() {
            spans.append(tail)
        }

        #expect(spans.count == 4)
        for span in spans {
            let duration = span.duration(sampleRate: sampleRate)
            #expect(duration >= 3.0)
            #expect(duration <= planner.config.maxChunkDuration)
        }
        // Chunks stay strictly ordered and non-overlapping.
        for idx in 1..<spans.count {
            #expect(spans[idx].startSample >= spans[idx - 1].endSample)
        }
    }

    @Test func hardSplitsContinuousSpeechAtMaxChunkDuration() {
        var planner = StreamingChunkPlanner()
        var spans: [AudioChunkSpan] = []

        var helper = self
        helper.feed(&planner, seconds: 33.0, db: -16, into: &spans)
        if let tail = planner.finish() {
            spans.append(tail)
        }

        #expect(spans.count == 3)
        #expect(abs(spans[0].duration(sampleRate: sampleRate) - 14.5) < 0.1)
        #expect(abs(spans[1].duration(sampleRate: sampleRate) - 14.5) < 0.1)
        #expect(abs(spans[2].duration(sampleRate: sampleRate) - 4.0) < 0.15)
    }

    @Test func trimsLeadingSilenceAndKeepsRollingBufferBounded() {
        var planner = StreamingChunkPlanner()
        var spans: [AudioChunkSpan] = []

        var helper = self
        helper.feed(&planner, seconds: 6.0, db: -72, into: &spans)
        #expect(spans.isEmpty)
        // Retained start advances with silence so callers can drop stale RAM.
        #expect(planner.retainedStartSample >= 5 * sampleRate)

        helper.feed(&planner, seconds: 2.0, db: -18, into: &spans)
        if let tail = planner.finish() {
            spans.append(tail)
        }
        #expect(spans.count == 1)
        let duration = spans[0].duration(sampleRate: sampleRate)
        #expect(duration >= 2.0 && duration <= 2.35)
    }

    @Test func silenceOnlyProducesNoChunks() {
        var planner = StreamingChunkPlanner()
        var spans: [AudioChunkSpan] = []

        var helper = self
        helper.feed(&planner, seconds: 10.0, db: -70, into: &spans)
        if let tail = planner.finish() {
            spans.append(tail)
        }
        #expect(spans.isEmpty)
    }

    @Test func assemblerJoinsAndDeduplicatesBoundaryOverlapWithoutRewriting() {
        let joined = ChunkedTranscriptAssembler.join([
            "Wir treffen uns heute Nachmittag",
            "heute Nachmittag am Bahnhof.",
            "Bring bitte die Unterlagen mit."
        ])
        #expect(joined == "Wir treffen uns heute Nachmittag am Bahnhof. Bring bitte die Unterlagen mit.")

        // Terminal punctuation prevents deduplicating intentional repetition.
        let preserved = ChunkedTranscriptAssembler.join([
            "Klar.",
            "Klar machen wir das."
        ])
        #expect(preserved == "Klar. Klar machen wir das.")
    }

    @Test func coordinatorRunsSequentiallyAndFallsBackOnChunkFailure() async {
        let coordinator = ChunkedDictationCoordinator { samples in
            let tag = Int(samples.first ?? 0)
            return "Abschnitt \(tag)."
        }
        await coordinator.enqueue(samples: [1])
        await coordinator.enqueue(samples: [2])
        let result = await coordinator.finish(finalSamples: [3])
        #expect(result == ChunkedDictationResult(text: "Abschnitt 1. Abschnitt 2. Abschnitt 3.", chunkCount: 3))

        enum ChunkError: Error { case boom }
        let failing = ChunkedDictationCoordinator { samples in
            if samples.first == 2 { throw ChunkError.boom }
            return "Ok."
        }
        await failing.enqueue(samples: [1])
        await failing.enqueue(samples: [2])
        let fallback = await failing.finish(finalSamples: [3])
        #expect(fallback == nil)
    }

    @Test func resamplerConverts48kTo16kMono() {
        let input = [Float](repeating: 0.5, count: 48_000)
        let output = PCMResampler.resampleTo16k(mono: input, sourceSampleRate: 48_000)
        #expect(output.count == 16_000)
        #expect(abs(output[8_000] - 0.5) < 0.001)

        let passthrough = PCMResampler.resampleTo16k(mono: [0.25, -0.25], sourceSampleRate: 16_000)
        #expect(passthrough == [0.25, -0.25])
    }
}
