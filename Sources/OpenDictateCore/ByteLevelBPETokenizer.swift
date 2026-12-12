import Foundation

/// Minimal zero-dependency ByteLevel BPE tokenizer compatible with Hugging Face
/// `tokenizer.json` files produced for `OpenDictate-DE-38M` (32k DACH vocab).
///
/// Supports both string-pair (`["e", "r"]`) and legacy space-separated
/// (`"e r"`) merge representations. Pure value type; safe across actors.
public struct ByteLevelBPETokenizer: Sendable {
    private struct Pair: Hashable, Sendable {
        let left: String
        let right: String
    }

    public let vocabularySize: Int
    public let padTokenID: Int32
    public let eosTokenID: Int32

    private let vocab: [String: Int32]
    private let mergeRanks: [Pair: Int]

    /// Standard GPT-2 ByteLevel pre-tokenization pattern used by Hugging Face `ByteLevel(use_regex=true)`.
    private static let splitPattern =
        #"'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+"#

    private static let byteToUnicode: [String] = {
        var bytes: [Int] = []
        bytes.append(contentsOf: 33...126)
        bytes.append(contentsOf: 161...172)
        bytes.append(contentsOf: 174...255)
        var codePoints = bytes
        var extra = 0
        for b in 0..<256 where !bytes.contains(b) {
            bytes.append(b)
            codePoints.append(256 + extra)
            extra += 1
        }
        var table = Array(repeating: "", count: 256)
        for (b, cp) in zip(bytes, codePoints) {
            if let scalar = UnicodeScalar(cp) {
                table[b] = String(scalar)
            }
        }
        return table
    }()

    public init(vocab: [String: Int32], merges: [(String, String)], padTokenID: Int32 = 1, eosTokenID: Int32 = 0) {
        self.vocab = vocab
        self.vocabularySize = vocab.count
        self.padTokenID = padTokenID
        self.eosTokenID = eosTokenID
        var ranks: [Pair: Int] = [:]
        ranks.reserveCapacity(merges.count)
        for (idx, merge) in merges.enumerated() {
            ranks[Pair(left: merge.0, right: merge.1)] = idx
        }
        self.mergeRanks = ranks
    }

    /// Loads a Hugging Face `tokenizer.json` file from disk.
    public init(contentsOf url: URL) throws {
        let data = try Data(contentsOf: url)
        try self.init(jsonData: data)
    }

    /// Parses a Hugging Face `tokenizer.json` payload.
    public init(jsonData: Data) throws {
        guard let root = try JSONSerialization.jsonObject(with: jsonData) as? [String: Any],
            let model = root["model"] as? [String: Any],
            let rawVocab = model["vocab"] as? [String: Any],
            let rawMerges = model["merges"] as? [Any]
        else {
            throw TokenizerError.invalidFormat
        }

        var vocabMap: [String: Int32] = [:]
        vocabMap.reserveCapacity(rawVocab.count)
        for (token, value) in rawVocab {
            if let num = value as? NSNumber {
                vocabMap[token] = num.int32Value
            }
        }

        var merges: [(String, String)] = []
        merges.reserveCapacity(rawMerges.count)
        for item in rawMerges {
            if let pair = item as? [String], pair.count == 2 {
                merges.append((pair[0], pair[1]))
            } else if let line = item as? String {
                let parts = line.split(separator: " ", maxSplits: 1, omittingEmptySubsequences: false)
                if parts.count == 2 {
                    merges.append((String(parts[0]), String(parts[1])))
                }
            }
        }

        let eos = vocabMap["<|endoftext|>"] ?? 0
        let pad = vocabMap["<|pad|>"] ?? 1
        self.init(vocab: vocabMap, merges: merges, padTokenID: pad, eosTokenID: eos)
    }

    public func encode(_ text: String) -> [Int32] {
        guard !text.isEmpty else { return [] }
        guard let regex = try? NSRegularExpression(pattern: Self.splitPattern) else { return [] }
        let nsText = text as NSString
        let matches = regex.matches(in: text, range: NSRange(location: 0, length: nsText.length))
        var result: [Int32] = []
        result.reserveCapacity(matches.count * 2)

        for match in matches {
            let piece = nsText.substring(with: match.range)
            var symbols: [String] = []
            symbols.reserveCapacity(piece.utf8.count)
            for byte in piece.utf8 {
                symbols.append(Self.byteToUnicode[Int(byte)])
            }
            let merged = applyBPE(symbols)
            for token in merged {
                if let id = vocab[token] {
                    result.append(id)
                }
            }
        }
        return result
    }

    private func applyBPE(_ initial: [String]) -> [String] {
        guard initial.count > 1 else { return initial }
        var word = initial
        while word.count > 1 {
            var bestRank = Int.max
            var bestPair: Pair?
            for i in 0..<(word.count - 1) {
                let pair = Pair(left: word[i], right: word[i + 1])
                if let rank = mergeRanks[pair], rank < bestRank {
                    bestRank = rank
                    bestPair = pair
                }
            }
            guard let target = bestPair else { break }
            var next: [String] = []
            next.reserveCapacity(word.count)
            var i = 0
            while i < word.count {
                if i + 1 < word.count && word[i] == target.left && word[i + 1] == target.right {
                    next.append(target.left + target.right)
                    i += 2
                } else {
                    next.append(word[i])
                    i += 1
                }
            }
            word = next
        }
        return word
    }

    public enum TokenizerError: Error, Sendable {
        case invalidFormat
    }
}
