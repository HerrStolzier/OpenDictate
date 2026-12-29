import Foundation
import XCTest

@testable import OpenDictateiOS

final class KeyboardMediaTests: XCTestCase {
    private func locateSharedCldrGzip() throws -> URL {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        for _ in 0..<4 {
            let candidate = dir.appendingPathComponent("Keyboard/emoji-cldr-de.tsv.gz")
            if FileManager.default.fileExists(atPath: candidate.path) {
                return candidate
            }
            dir.deleteLastPathComponent()
        }
        throw XCTSkip("Could not locate ios/Keyboard/emoji-cldr-de.tsv.gz from \(#filePath)")
    }

    func testCldrGermanEmojiIndexDecompressesAndFindsDachTermsAndSkinTones() throws {
        let gzURL = try locateSharedCldrGzip()
        let data = try Data(contentsOf: gzURL)
        let index = try XCTUnwrap(CldrEmojiIndex.loadFromGzipData(data))

        XCTAssertGreaterThanOrEqual(index.allEntries.count, 1_800)
        XCTAssertEqual(index.categories.count, CldrEmojiIndex.categoryCount)

        // Skin tones grouped under base emoji rather than cluttering base grid:
        let flat = index.categories.flatMap { $0 }
        XCTAssertFalse(flat.contains("👍🏽"))
        let thumbs = index.variants(for: "👍")
        XCTAssertEqual(thumbs.count, 5)
        XCTAssertTrue(thumbs.contains("👍🏽"))
        XCTAssertEqual(index.base(for: "👍🏽"), "👍")

        // Everyday German & DACH slang search coverage:
        let expected: [String: String] = [
            "augenrollen": "🙄",
            "schulterzucken": "🤷",
            "daumen drücken": "🤞",
            "umarmung": "🤗",
            "kotzen": "🤮",
            "totenkopf": "💀",
            "einhorn": "🦄",
            "brezel": "🥨",
            "prost": "🍻",
            "bussi": "😘",
            "feierabend": "🍻",
            "velo": "🚲"
        ]
        for (query, target) in expected {
            let hits = index.search(query, limit: 12)
            XCTAssertTrue(hits.contains(target), "Expected \(target) for query '\(query)', got \(hits)")
        }
    }

    func testStickerCatalogAndZeroLogGifProxyOriginEnforcement() throws {
        XCTAssertEqual(StickerCatalogSpec.builtins.count, 20)
        XCTAssertTrue(StickerCatalogSpec.filterBuiltins(query: "feierabend").contains { $0.id == "feierabend" })
        XCTAssertTrue(StickerCatalogSpec.filterBuiltins(query: "kaffee").contains { $0.id == "kaffee" })

        let client = ZeroLogGifProxyClient()
        XCTAssertTrue(client.isSameOrigin(URL(string: "https://gifs.opendictate.app/v1/media?u=1")!))
        XCTAssertFalse(client.isSameOrigin(URL(string: "https://static.klipy.com/raw.gif")!))
        XCTAssertFalse(client.isSameOrigin(URL(string: "https://media.giphy.com/raw.gif")!))

        let payload = Data(
            """
            {
              "attribution": "Powered by KLIPY",
              "items": [
                {
                  "id": "ok1",
                  "title": "Prost",
                  "preview_url": "https://gifs.opendictate.app/v1/media?u=1",
                  "gif_url": "https://gifs.opendictate.app/v1/media?u=2"
                },
                {
                  "id": "blocked_tracker",
                  "title": "Direct CDN",
                  "preview_url": "https://media.tenor.com/direct.gif",
                  "gif_url": "https://media.tenor.com/direct.gif"
                }
              ]
            }
            """.utf8
        )
        if case .success(let items, _) = client.parseSearchJSON(payload) {
            XCTAssertEqual(items.count, 1)
            XCTAssertEqual(items.first?.id, "ok1")
        } else {
            XCTFail("Expected .success from parseSearchJSON")
        }
    }
}
