import OpenDictateCore
import XCTest

@testable import OpenDictateiOS

final class LiveChunkSessionTests: XCTestCase {
    private let windowSamples = 800  // 50 ms at 16 kHz

    private func feed(_ session: LiveChunkSession, seconds: TimeInterval, db: Float, sampleValue: Float) {
        let windows = Int((seconds / 0.05).rounded())
        let block = [Float](repeating: sampleValue, count: windowSamples)
        for _ in 0..<windows {
            session.feed(samples16k: block, db: db)
        }
    }

    func testLongDictationWithPausesStreamsBackgroundChunksAndJoinsTail() async {
        let counter = Counter()
        let session = LiveChunkSession { samples in
            let index = await counter.next()
            XCTAssertFalse(samples.isEmpty)
            return "Satz \(index)."
        }

        feed(session, seconds: 4.0, db: -18, sampleValue: 0.2)
        feed(session, seconds: 0.7, db: -68, sampleValue: 0.0)
        feed(session, seconds: 4.0, db: -18, sampleValue: 0.2)
        feed(session, seconds: 0.7, db: -68, sampleValue: 0.0)
        feed(session, seconds: 2.0, db: -18, sampleValue: 0.2)

        let result = await session.finish()
        XCTAssertEqual(result, ChunkedDictationResult(text: "Satz 1. Satz 2. Satz 3.", chunkCount: 3))
    }

    func testShortDictationWithoutBackgroundChunkFallsBackToFullFile() async {
        let session = LiveChunkSession { _ in
            XCTFail("Short dictation should not dispatch live chunks")
            return ""
        }

        feed(session, seconds: 1.5, db: -18, sampleValue: 0.2)
        let result = await session.finish()
        XCTAssertNil(result)
    }

    func testChunkFailureFallsBackCleanlyToFullRecording() async {
        enum SampleError: Error { case failed }
        let counter = Counter()
        let session = LiveChunkSession { _ in
            let idx = await counter.next()
            if idx == 1 { throw SampleError.failed }
            return "Weiter."
        }

        feed(session, seconds: 4.0, db: -18, sampleValue: 0.2)
        feed(session, seconds: 0.7, db: -68, sampleValue: 0.0)
        feed(session, seconds: 2.0, db: -18, sampleValue: 0.2)

        let result = await session.finish()
        XCTAssertNil(result)
    }
}

private actor Counter {
    private var value = 0
    func next() -> Int {
        value += 1
        return value
    }
}
