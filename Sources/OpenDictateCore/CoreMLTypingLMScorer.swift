import Foundation

#if canImport(CoreML)
    @preconcurrency import CoreML

    /// Runs `OpenDictate-DE-38M` (4-bit palettized Core ML, ~18.3 MB) strictly
    /// on CPU (`MLComputeUnits.cpuOnly`) for ~2.6 ms post-dictation scoring.
    ///
    /// Why `.cpuOnly` is mandatory:
    /// - Measured `+3.5 MB` load / `+32.7 MB` peak RAM vs `+124-166 MB` on ANE/ALL.
    /// - Never dispatches to GPU, so iOS background dictation stays permitted.
    /// - Never contends with Parakeet's Neural Engine inference.
    /// - Lives in the main app (macOS & iOS), never in the iOS Keyboard Extension.
    public final class CoreMLTypingLMScorer: SequenceLogProbScorer, @unchecked Sendable {
        public let maxContextTokens: Int
        private let model: MLModel
        private let tokenizer: ByteLevelBPETokenizer
        private let inputName: String
        private let outputName: String
        private let vocabSize: Int

        /// Standard on-device model directory shared by macOS and the iOS main app.
        public static func defaultModelDirectory(fileManager: FileManager = FileManager()) -> URL {
            let appSupport = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
            return
                appSupport
                .appendingPathComponent("OpenDictate", isDirectory: true)
                .appendingPathComponent("Models", isDirectory: true)
                .appendingPathComponent("de-38m-v2", isDirectory: true)
        }

        public static func isInstalled(
            in directory: URL = defaultModelDirectory(),
            fileManager: FileManager = FileManager()
        ) -> Bool {
            resolvedModelURL(in: directory, fileManager: fileManager) != nil
                && resolvedTokenizerURL(in: directory, fileManager: fileManager) != nil
        }

        public init(directory: URL = defaultModelDirectory(), fileManager: FileManager = FileManager()) throws {
            guard let modelURL = Self.resolvedModelURL(in: directory, fileManager: fileManager),
                let tokenizerURL = Self.resolvedTokenizerURL(in: directory, fileManager: fileManager)
            else {
                throw LoaderError.modelNotFound
            }
            let config = MLModelConfiguration()
            config.computeUnits = .cpuOnly
            let compiledURL: URL
            if modelURL.pathExtension == "mlmodelc" {
                compiledURL = modelURL
            } else {
                compiledURL = try MLModel.compileModel(at: modelURL)
            }
            let loaded = try MLModel(contentsOf: compiledURL, configuration: config)
            let tok = try ByteLevelBPETokenizer(contentsOf: tokenizerURL)

            guard let inputDesc = loaded.modelDescription.inputDescriptionsByName.first,
                let outputDesc = loaded.modelDescription.outputDescriptionsByName.first
            else {
                throw LoaderError.invalidModelSchema
            }
            let seqLen = inputDesc.value.multiArrayConstraint?.shape.last?.intValue ?? 32
            let outVocab = outputDesc.value.multiArrayConstraint?.shape.last?.intValue ?? tok.vocabularySize

            self.model = loaded
            self.tokenizer = tok
            self.inputName = inputDesc.key
            self.outputName = outputDesc.key
            self.maxContextTokens = max(2, seqLen)
            self.vocabSize = max(1, outVocab)
        }

        public func encode(_ text: String) -> [Int32] {
            tokenizer.encode(text)
        }

        public func score(tokens: [Int32]) -> Double? {
            guard tokens.count >= 2 else { return nil }
            let count = min(tokens.count, maxContextTokens)
            guard
                let inputArray = try? MLMultiArray(
                    shape: [1, NSNumber(value: maxContextTokens)],
                    dataType: .int32
                )
            else {
                return nil
            }
            let ptr = inputArray.dataPointer.bindMemory(to: Int32.self, capacity: maxContextTokens)
            for i in 0..<count {
                ptr[i] = tokens[i]
            }
            for i in count..<maxContextTokens {
                ptr[i] = tokenizer.padTokenID
            }

            guard
                let provider = try? MLDictionaryFeatureProvider(
                    dictionary: [inputName: MLFeatureValue(multiArray: inputArray)]
                ),
                let output = try? model.prediction(from: provider),
                let logits = output.featureValue(for: outputName)?.multiArrayValue
            else {
                return nil
            }

            let strides = logits.strides.map(\.intValue)
            guard strides.count >= 3 else { return nil }
            let posStride = strides[1]
            let vocabStride = strides[2]

            var totalLogProb = 0.0
            switch logits.dataType {
            case .float16:
                let base = logits.dataPointer.bindMemory(to: Float16.self, capacity: logits.count)
                for pos in 0..<(count - 1) {
                    let target = Int(tokens[pos + 1])
                    guard target >= 0 && target < vocabSize else { return nil }
                    let rowOffset = pos * posStride
                    totalLogProb += logProbFloat16(
                        base: base, rowOffset: rowOffset, vocabStride: vocabStride, target: target)
                }
            case .float32:
                let base = logits.dataPointer.bindMemory(to: Float.self, capacity: logits.count)
                for pos in 0..<(count - 1) {
                    let target = Int(tokens[pos + 1])
                    guard target >= 0 && target < vocabSize else { return nil }
                    let rowOffset = pos * posStride
                    totalLogProb += logProbFloat32(
                        base: base, rowOffset: rowOffset, vocabStride: vocabStride, target: target)
                }
            default:
                return nil
            }
            return totalLogProb
        }

        private func logProbFloat16(
            base: UnsafePointer<Float16>,
            rowOffset: Int,
            vocabStride: Int,
            target: Int
        ) -> Double {
            var maxVal = -Float.greatestFiniteMagnitude
            if vocabStride == 1 {
                let row = base.advanced(by: rowOffset)
                for i in 0..<vocabSize {
                    let v = Float(row[i])
                    if v > maxVal { maxVal = v }
                }
                var sumExp = 0.0
                for i in 0..<vocabSize {
                    sumExp += exp(Double(Float(row[i]) - maxVal))
                }
                let targetVal = Double(Float(row[target]) - maxVal)
                return targetVal - log(sumExp)
            } else {
                for i in 0..<vocabSize {
                    let v = Float(base[rowOffset + i * vocabStride])
                    if v > maxVal { maxVal = v }
                }
                var sumExp = 0.0
                for i in 0..<vocabSize {
                    sumExp += exp(Double(Float(base[rowOffset + i * vocabStride]) - maxVal))
                }
                let targetVal = Double(Float(base[rowOffset + target * vocabStride]) - maxVal)
                return targetVal - log(sumExp)
            }
        }

        private func logProbFloat32(
            base: UnsafePointer<Float>,
            rowOffset: Int,
            vocabStride: Int,
            target: Int
        ) -> Double {
            var maxVal = -Float.greatestFiniteMagnitude
            if vocabStride == 1 {
                let row = base.advanced(by: rowOffset)
                for i in 0..<vocabSize {
                    let v = row[i]
                    if v > maxVal { maxVal = v }
                }
                var sumExp = 0.0
                for i in 0..<vocabSize {
                    sumExp += exp(Double(row[i] - maxVal))
                }
                return Double(row[target] - maxVal) - log(sumExp)
            } else {
                for i in 0..<vocabSize {
                    let v = base[rowOffset + i * vocabStride]
                    if v > maxVal { maxVal = v }
                }
                var sumExp = 0.0
                for i in 0..<vocabSize {
                    sumExp += exp(Double(base[rowOffset + i * vocabStride] - maxVal))
                }
                return Double(base[rowOffset + target * vocabStride] - maxVal) - log(sumExp)
            }
        }

        private static func resolvedModelURL(in directory: URL, fileManager: FileManager) -> URL? {
            let candidates = [
                "OpenDictateDE38M.mlmodelc",
                "lm_4bit_palettize.mlmodelc",
                "OpenDictateDE38M.mlpackage",
                "lm_4bit_palettize.mlpackage"
            ]
            for name in candidates {
                let url = directory.appendingPathComponent(name)
                if fileManager.fileExists(atPath: url.path) {
                    return url
                }
            }
            return nil
        }

        private static func resolvedTokenizerURL(in directory: URL, fileManager: FileManager) -> URL? {
            let url = directory.appendingPathComponent("tokenizer.json")
            return fileManager.fileExists(atPath: url.path) ? url : nil
        }

        public enum LoaderError: Error, Sendable {
            case modelNotFound
            case invalidModelSchema
        }
    }

    /// Lazily loads the optional 18 MB Core ML `OpenDictate-DE-38M` model in the
    /// main app (macOS & iOS). When the model is not installed, personal
    /// vocabulary casing alignment still runs and LM checks are a zero-cost no-op.
    public actor DictationPostCheckEngine {
        public static let shared = DictationPostCheckEngine()

        private var loadedDirectory: URL?
        private var scorer: CoreMLTypingLMScorer?
        private var loadAttempted = false

        public init() {}

        public func check(
            _ text: String,
            vocabularyPrompt: String? = nil,
            modelDirectory: URL = CoreMLTypingLMScorer.defaultModelDirectory()
        ) -> String {
            let vocabulary = PersonalVocabulary.parse(prompt: vocabularyPrompt)
            let activeScorer = loadScorerIfAvailable(in: modelDirectory)
            let checker = DictationPostCheck(scorer: activeScorer)
            return checker.verify(text, vocabulary: vocabulary)
        }

        public func reset() {
            loadedDirectory = nil
            scorer = nil
            loadAttempted = false
        }

        private func loadScorerIfAvailable(in directory: URL) -> CoreMLTypingLMScorer? {
            if loadAttempted, loadedDirectory == directory {
                return scorer
            }
            loadedDirectory = directory
            loadAttempted = true
            guard CoreMLTypingLMScorer.isInstalled(in: directory) else {
                scorer = nil
                return nil
            }
            scorer = try? CoreMLTypingLMScorer(directory: directory)
            return scorer
        }
    }
#endif
