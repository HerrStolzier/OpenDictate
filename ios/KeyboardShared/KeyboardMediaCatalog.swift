import Foundation
import zlib

/// Shared German/DACH + English Unicode CLDR Emoji & Skin-Tone catalog, local DACH sticker
/// specifications, App-Group custom sticker management, and zero-log GIF proxy parser.
struct CldrEmojiIndex: Sendable {
    struct Entry: Sendable, Equatable {
        let category: Int
        let base: String
        let ttsDe: String
        let keywords: [String]
        let skinToneVariants: [String]
    }

    static let categoryCount = 8

    let categories: [[String]]
    let allEntries: [Entry]
    private let entriesByBase: [String: Entry]
    private let tokenIndex: [String: [Entry]]

    init(tsvText: String, canRender: (String) -> Bool = { _ in true }) {
        var groups = Array(repeating: [String](), count: Self.categoryCount)
        var byBase: [String: Entry] = [:]
        var all: [Entry] = []
        var idx: [String: [Entry]] = [:]

        for raw in tsvText.split(separator: "\n", omittingEmptySubsequences: true) {
            if raw.hasPrefix("#") { continue }
            let parts = raw.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            guard parts.count >= 4, let cat = Int(parts[0]), (0..<Self.categoryCount).contains(cat) else { continue }
            let base = parts[1].trimmingCharacters(in: .whitespaces)
            guard !base.isEmpty, canRender(base) else { continue }
            let tts = parts[2].trimmingCharacters(in: .whitespaces)
            let kws = parts[3].split(separator: "|").map { $0.trimmingCharacters(in: .whitespaces).lowercased() }.filter
            { !$0.isEmpty }
            let variants: [String]
            if parts.count >= 5, !parts[4].isEmpty {
                variants = parts[4].split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter {
                    !$0.isEmpty && canRender($0)
                }
            } else {
                variants = []
            }
            let entry = Entry(
                category: cat, base: base, ttsDe: tts.isEmpty ? base : tts, keywords: kws, skinToneVariants: variants)
            groups[cat].append(base)
            byBase[base] = entry
            byBase[Self.stripVS16(base)] = entry
            all.append(entry)

            for kw in kws {
                idx[kw, default: []].append(entry)
                if kw.contains(" ") {
                    for word in kw.split(separator: " ").map(String.init) where word.count >= 2 {
                        if !(idx[word]?.contains(entry) ?? false) {
                            idx[word, default: []].append(entry)
                        }
                    }
                }
            }
        }

        self.categories = groups
        self.allEntries = all
        self.entriesByBase = byBase
        self.tokenIndex = idx
    }

    static func loadFromGzipData(_ gzipData: Data, canRender: (String) -> Bool = { _ in true }) -> CldrEmojiIndex? {
        guard let text = gunzip(gzipData) else { return nil }
        return CldrEmojiIndex(tsvText: text, canRender: canRender)
    }

    func variants(for emojiOrVariant: String) -> [String] {
        if let direct = entriesByBase[emojiOrVariant] ?? entriesByBase[Self.stripVS16(emojiOrVariant)] {
            return direct.skinToneVariants
        }
        let stripped = Self.stripVS16(Self.stripSkinTones(emojiOrVariant))
        return entriesByBase[stripped]?.skinToneVariants ?? []
    }

    func base(for emojiOrVariant: String) -> String {
        if let direct = entriesByBase[emojiOrVariant] ?? entriesByBase[Self.stripVS16(emojiOrVariant)] {
            return direct.base
        }
        let stripped = Self.stripVS16(Self.stripSkinTones(emojiOrVariant))
        return entriesByBase[stripped]?.base ?? emojiOrVariant
    }

    func label(for emoji: String) -> String {
        entriesByBase[emoji]?.ttsDe ?? entriesByBase[Self.stripVS16(emoji)]?.ttsDe ?? emoji
    }

    func search(_ query: String, limit: Int = 48) -> [String] {
        var clean = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if clean.hasPrefix(":") { clean.removeFirst() }
        guard !clean.isEmpty, limit > 0 else { return [] }

        var results: [String] = []
        var seen: Set<String> = []
        func appendUnique(_ emoji: String) {
            if seen.insert(emoji).inserted {
                results.append(emoji)
            }
        }

        if let exact = tokenIndex[clean] {
            for e in exact {
                appendUnique(e.base)
                if results.count >= limit { return results }
            }
        }

        let queryParts = clean.split(whereSeparator: \.isWhitespace).map(String.init)
        if queryParts.count >= 2 {
            for entry in allEntries {
                let allMatch = queryParts.allSatisfy { part in
                    entry.keywords.contains { $0.contains(part) }
                }
                if allMatch {
                    appendUnique(entry.base)
                    if results.count >= limit { return results }
                }
            }
        }

        for entry in allEntries {
            if entry.keywords.contains(where: {
                $0.hasPrefix(clean) || $0.split(separator: " ").contains(where: { $0.hasPrefix(clean) })
            }) {
                appendUnique(entry.base)
                if results.count >= limit { return results }
            }
        }

        if clean.count >= 3 {
            for entry in allEntries where entry.keywords.contains(where: { $0.contains(clean) }) {
                appendUnique(entry.base)
                if results.count >= limit { break }
            }
        }
        return results
    }

    static func gunzip(_ data: Data) -> String? {
        guard !data.isEmpty else { return nil }
        var stream = z_stream()
        let status = inflateInit2_(&stream, 16 + MAX_WBITS, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard status == Z_OK else { return nil }
        defer { inflateEnd(&stream) }

        var output = Data(capacity: data.count * 4)
        let chunkSize = 32_768
        var buffer = [UInt8](repeating: 0, count: chunkSize)

        let ok: Bool = data.withUnsafeBytes { rawBuf in
            guard let basePtr = rawBuf.bindMemory(to: Bytef.self).baseAddress else { return false }
            stream.next_in = UnsafeMutablePointer(mutating: basePtr)
            stream.avail_in = uInt(data.count)

            while true {
                let ret: Int32 = buffer.withUnsafeMutableBufferPointer { outBuf in
                    stream.next_out = outBuf.baseAddress
                    stream.avail_out = uInt(chunkSize)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                let produced = chunkSize - Int(stream.avail_out)
                if produced > 0 {
                    output.append(buffer, count: produced)
                }
                if ret == Z_STREAM_END {
                    return true
                }
                if ret != Z_OK {
                    return false
                }
                if stream.avail_in == 0 && produced == 0 {
                    return false
                }
            }
        }
        guard ok else { return nil }
        return String(data: output, encoding: .utf8)
    }

    private static func stripVS16(_ s: String) -> String {
        s.replacingOccurrences(of: "\u{FE0F}", with: "")
    }

    private static func stripSkinTones(_ s: String) -> String {
        var scalars = String.UnicodeScalarView()
        for sc in s.unicodeScalars where !(0x1F3FB...0x1F3FF).contains(sc.value) {
            scalars.append(sc)
        }
        return String(scalars)
    }
}

// MARK: - Expressive DACH Stickers & App-Group Custom Stickers

struct StickerSpec: Sendable, Equatable {
    let id: String
    let emoji: String
    let badgeText: String
    let rgbHex: UInt32
    let keywords: [String]
}

enum StickerCatalogSpec {
    static let maxCustomStickers = 60
    static let defaultMixSeeds = ["🥳", "🍻", "☕️", "🔥", "❤️", "😎"]

    static let builtins: [StickerSpec] = [
        StickerSpec(
            id: "passt", emoji: "👍", badgeText: "PASST!", rgbHex: 0x2D6A0C,
            keywords: ["passt", "ok", "okay", "gut", "daumen", "super"]),
        StickerSpec(
            id: "geil", emoji: "🔥", badgeText: "MEGA!", rgbHex: 0xD9480F,
            keywords: ["geil", "mega", "feuer", "krass", "heiß", "stark"]),
        StickerSpec(
            id: "danke", emoji: "🙏", badgeText: "DANKE DIR!", rgbHex: 0x1971C2,
            keywords: ["danke", "dankeschön", "merci", "bitte"]),
        StickerSpec(
            id: "feierabend", emoji: "🍻", badgeText: "FEIERABEND!", rgbHex: 0xE67700,
            keywords: ["feierabend", "prost", "bier", "frei", "geschafft"]),
        StickerSpec(
            id: "kaffee", emoji: "☕️", badgeText: "KAFFEE!", rgbHex: 0x6741D9,
            keywords: ["kaffee", "morgen", "moin", "müde", "pause"]),
        StickerSpec(
            id: "unterwegs", emoji: "🏃", badgeText: "UNTERWEGS!", rgbHex: 0x0CA678,
            keywords: ["unterwegs", "komme", "abfahrt", "los", "gleich"]),
        StickerSpec(
            id: "gleich_da", emoji: "⏰", badgeText: "GLEICH DA!", rgbHex: 0x1C7ED6,
            keywords: ["gleich", "da", "uhr", "pünktlich", "spät"]),
        StickerSpec(
            id: "totlachen", emoji: "😂", badgeText: "HAHAHA!", rgbHex: 0xF08C00,
            keywords: ["haha", "lol", "lachen", "witzig", "rofl"]),
        StickerSpec(
            id: "liebe", emoji: "❤️", badgeText: "BUSSI!", rgbHex: 0xE03131,
            keywords: ["liebe", "herz", "bussi", "kuss", "grüße"]),
        StickerSpec(
            id: "daumen_druecken", emoji: "🤞", badgeText: "VIEL GLÜCK!", rgbHex: 0x2F9E44,
            keywords: ["glück", "daumen", "drücken", "hoffentlich"]),
        StickerSpec(
            id: "party", emoji: "🥳", badgeText: "PARTY!", rgbHex: 0x9C36B5,
            keywords: ["party", "feiern", "geburtstag", "juhu"]),
        StickerSpec(
            id: "keine_ahnung", emoji: "🤷", badgeText: "KEIN PLAN", rgbHex: 0x495057,
            keywords: ["keine", "ahnung", "egal", "plan", "schulterzucken"]),
        StickerSpec(
            id: "echt_jetzt", emoji: "🤦", badgeText: "ECHT JETZT?", rgbHex: 0xC92A2A,
            keywords: ["echt", "jetzt", "peinlich", "facepalm", "nerv"]),
        StickerSpec(
            id: "stark", emoji: "💪", badgeText: "STARK!", rgbHex: 0x2B8A3E,
            keywords: ["stark", "stabil", "maschine", "top"]),
        StickerSpec(
            id: "wird_gemacht", emoji: "🫡", badgeText: "GEHT KLAR!", rgbHex: 0x1864AB,
            keywords: ["klar", "erledigt", "gemacht", "chef", "check"]),
        StickerSpec(
            id: "hundert", emoji: "💯", badgeText: "100 %!", rgbHex: 0xD9480F,
            keywords: ["100", "auf jeden fall", "sicher", "safe", "genau"]),
        StickerSpec(
            id: "oha", emoji: "👀", badgeText: "OHA!", rgbHex: 0x5F3DC4,
            keywords: ["oha", "augen", "spannend", "echt", "guck"]),
        StickerSpec(
            id: "gute_nacht", emoji: "😴", badgeText: "GUTE NACHT", rgbHex: 0x364FC7,
            keywords: ["nacht", "schlafen", "müde", "bett"]),
        StickerSpec(
            id: "prost", emoji: "🥂", badgeText: "PROST!", rgbHex: 0xD97706,
            keywords: ["prost", "sekt", "anstoßen", "cheers"]),
        StickerSpec(
            id: "wochenende", emoji: "😎", badgeText: "WOCHENENDE!", rgbHex: 0x087F5B,
            keywords: ["wochenende", "urlaub", "frei", "chillen", "cool"])
    ]

    static func filterBuiltins(query: String) -> [StickerSpec] {
        let clean = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !clean.isEmpty else { return builtins }
        return builtins.filter { spec in
            spec.badgeText.lowercased().contains(clean)
                || spec.keywords.contains(where: { $0.contains(clean) || clean.contains($0) })
        }
    }
}

extension KeyboardBridge {
    private static let onlineGifKey = "keyboard.onlineGifSearchEnabled"

    /// Strictly opt-in (default `false`): routes GIF search exclusively through `gifs.opendictate.app`.
    var onlineGifSearchEnabled: Bool {
        get { defaults?.bool(forKey: Self.onlineGifKey) ?? false }
        nonmutating set { defaults?.set(newValue, forKey: Self.onlineGifKey) }
    }

    var customStickersDirectory: URL? {
        guard var dir = directory?.appendingPathComponent("stickers", isDirectory: true) else { return nil }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
        return dir
    }

    func listCustomStickerFiles() -> [URL] {
        guard let dir = customStickersDirectory,
            let urls = try? FileManager.default.contentsOfDirectory(
                at: dir,
                includingPropertiesForKeys: [.contentModificationDateKey],
                options: [.skipsHiddenFiles]
            )
        else { return [] }
        return
            urls
            .filter { ["png", "gif"].contains($0.pathExtension.lowercased()) }
            .sorted {
                let d1 =
                    (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate)
                    ?? .distantPast
                let d2 =
                    (try? $1.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate)
                    ?? .distantPast
                return d1 > d2
            }
            .prefix(StickerCatalogSpec.maxCustomStickers)
            .map { $0 }
    }

    @discardableResult
    func saveCustomStickerData(_ data: Data, isGif: Bool) -> URL? {
        guard !data.isEmpty, data.count <= 4 * 1024 * 1024, let dir = customStickersDirectory else { return nil }
        let ext = isGif ? "gif" : "png"
        let name = "custom_\(Int(Date().timeIntervalSince1970 * 1000)).\(ext)"
        let url = dir.appendingPathComponent(name)
        do {
            try data.write(to: url, options: .atomic)
            let all = listCustomStickerFiles()
            if all.count > StickerCatalogSpec.maxCustomStickers {
                for extra in all.dropFirst(StickerCatalogSpec.maxCustomStickers) {
                    try? FileManager.default.removeItem(at: extra)
                }
            }
            return url
        } catch {
            return nil
        }
    }

    @discardableResult
    func deleteAllCustomStickers() -> Int {
        let files = listCustomStickerFiles()
        var deleted = 0
        for f in files where (try? FileManager.default.removeItem(at: f)) != nil {
            deleted += 1
        }
        return deleted
    }
}

// MARK: - Zero-Log GIF Privacy Proxy Client (`gifs.opendictate.app`)

struct ZeroLogGifProxyClient: Sendable {
    struct GifItem: Sendable, Equatable {
        let id: String
        let title: String
        let previewURL: URL
        let gifURL: URL
    }

    enum Response: Sendable, Equatable {
        case success([GifItem], attribution: String)
        case proxyNotConfiguredYet
        case networkError(String)
    }

    static let defaultBaseURL = URL(string: "https://gifs.opendictate.app")!
    let baseURL: URL

    init(baseURL: URL = ZeroLogGifProxyClient.defaultBaseURL) {
        self.baseURL = baseURL
    }

    func isSameOrigin(_ candidate: URL) -> Bool {
        candidate.scheme?.lowercased() == baseURL.scheme?.lowercased()
            && candidate.host?.lowercased() == baseURL.host?.lowercased() && candidate.port == baseURL.port
    }

    func parseSearchJSON(_ data: Data) -> Response {
        struct WireItem: Decodable {
            let id: String
            let title: String?
            let previewURL: String
            let gifURL: String

            enum CodingKeys: String, CodingKey {
                case id
                case title
                case previewURL = "preview_url"
                case gifURL = "gif_url"
            }
        }
        struct WireRoot: Decodable {
            let attribution: String?
            let items: [WireItem]?
        }
        guard let decoded = try? JSONDecoder().decode(WireRoot.self, from: data) else {
            return .networkError("Ungültige Antwort vom GIF-Proxy.")
        }
        var safe: [GifItem] = []
        for raw in decoded.items ?? [] {
            guard !raw.id.isEmpty,
                let prev = URL(string: raw.previewURL),
                let full = URL(string: raw.gifURL),
                isSameOrigin(prev),
                isSameOrigin(full)
            else { continue }
            safe.append(GifItem(id: raw.id, title: raw.title ?? "GIF", previewURL: prev, gifURL: full))
        }
        return .success(safe, attribution: decoded.attribution ?? "Powered by KLIPY")
    }

    func query(_ rawQuery: String, limit: Int = 18) async -> Response {
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        var comps = URLComponents(
            url: baseURL.appendingPathComponent(trimmed.isEmpty ? "v1/trending" : "v1/search"),
            resolvingAgainstBaseURL: false)
        var items = [
            URLQueryItem(name: "limit", value: String(limit)),
            URLQueryItem(name: "locale", value: "de_DE")
        ]
        if !trimmed.isEmpty {
            items.append(URLQueryItem(name: "q", value: String(trimmed.prefix(64))))
        }
        comps?.queryItems = items
        guard let endpoint = comps?.url, isSameOrigin(endpoint) else {
            return .networkError("Ungültige Proxy-Adresse.")
        }

        var req = URLRequest(url: endpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 9)
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            if code == 503 { return .proxyNotConfiguredYet }
            guard (200...299).contains(code) else {
                return .networkError("GIF-Proxy meldet Status \(code).")
            }
            return parseSearchJSON(data)
        } catch {
            return .proxyNotConfiguredYet
        }
    }

    func fetchProxiedBytes(_ url: URL) async -> Data? {
        guard isSameOrigin(url) else { return nil }
        var req = URLRequest(url: url, cachePolicy: .returnCacheDataElseLoad, timeoutInterval: 12)
        req.setValue("image/gif,image/webp,image/*", forHTTPHeaderField: "Accept")
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
            let code = (resp as? HTTPURLResponse)?.statusCode,
            (200...299).contains(code),
            data.count >= 64,
            data.count <= 8 * 1024 * 1024
        else { return nil }
        return data
    }
}
