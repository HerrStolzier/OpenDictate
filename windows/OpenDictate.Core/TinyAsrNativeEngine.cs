using System.Buffers.Binary;
using System.IO.Compression;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;

namespace OpenDictate.Core;

public readonly record struct TinyAsrWord(string Text, float Start = 0f, float End = 0f, bool Join = false);

/// Pure streaming event reducer, WAV/PCM audio conditioner, and personal-vocabulary
/// context builder for `tinyasr` (`Apache-2.0`).
public sealed class TinyAsrLiveState
{
    private readonly List<TinyAsrWord> _committed = [];
    private readonly List<TinyAsrWord> _partial = [];

    public string CommittedText => FormatWords(_committed);
    public string PartialText => FormatWords(_partial);

    public string PreviewText
    {
        get
        {
            if (_partial.Count == 0) return CommittedText;
            if (_committed.Count == 0) return PartialText;
            var combined = new List<TinyAsrWord>(_committed.Count + _partial.Count);
            combined.AddRange(_committed);
            combined.AddRange(_partial);
            return FormatWords(combined);
        }
    }

    public float? LastEouProbability { get; private set; }

    public void ApplyEventsJson(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return;
        string trimmed = json.Trim();
        if (trimmed == "[]") return;

        using var doc = JsonDocument.Parse(trimmed);
        if (doc.RootElement.ValueKind != JsonValueKind.Array) return;

        foreach (var item in doc.RootElement.EnumerateArray())
        {
            if (!item.TryGetProperty("type", out var typeProp)) continue;
            string? kind = typeProp.GetString();
            switch (kind)
            {
                case "commit":
                    if (item.TryGetProperty("words", out var commitWords))
                        _committed.AddRange(ParseWords(commitWords));
                    _partial.Clear();
                    break;
                case "replace":
                    _committed.Clear();
                    if (item.TryGetProperty("words", out var replaceWords))
                        _committed.AddRange(ParseWords(replaceWords));
                    _partial.Clear();
                    break;
                case "partial":
                    _partial.Clear();
                    if (item.TryGetProperty("open", out var openWords))
                        _partial.AddRange(ParseWords(openWords));
                    if (item.TryGetProperty("tail", out var tailWords))
                        _partial.AddRange(ParseWords(tailWords));
                    break;
                case "eou":
                    if (item.TryGetProperty("p", out var probProp) && probProp.TryGetSingle(out float p))
                        LastEouProbability = p;
                    break;
            }
        }
    }

    public string Finish(string? eventsJson = null)
    {
        if (!string.IsNullOrWhiteSpace(eventsJson))
            ApplyEventsJson(eventsJson);
        _partial.Clear();
        return TranscriptText.Sanitize(CommittedText);
    }

    public static List<TinyAsrWord> ParseFileWordsJson(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return [];
        string trimmed = json.Trim();
        if (trimmed == "[]") return [];
        using var doc = JsonDocument.Parse(trimmed);
        return doc.RootElement.ValueKind == JsonValueKind.Array ? ParseWords(doc.RootElement) : [];
    }

    public static string FormatWords(IReadOnlyList<TinyAsrWord> words)
    {
        if (words.Count == 0) return string.Empty;
        var sb = new StringBuilder();
        foreach (var w in words)
        {
            if (string.IsNullOrEmpty(w.Text)) continue;
            if (sb.Length > 0 && !w.Join && sb[^1] != '\n' && !w.Text.StartsWith('\n'))
                sb.Append(' ');
            sb.Append(w.Text);
        }
        return sb.ToString().Trim();
    }

    private static List<TinyAsrWord> ParseWords(JsonElement array)
    {
        if (array.ValueKind != JsonValueKind.Array) return [];
        var list = new List<TinyAsrWord>();
        foreach (var el in array.EnumerateArray())
        {
            if (!el.TryGetProperty("text", out var textProp)) continue;
            string? text = textProp.GetString();
            if (text is null) continue;
            float start = el.TryGetProperty("start", out var sProp) && sProp.TryGetSingle(out float sv) ? sv : 0f;
            float end = el.TryGetProperty("end", out var eProp) && eProp.TryGetSingle(out float ev) ? ev : 0f;
            bool join = el.TryGetProperty("join", out var jProp) && jProp.ValueKind == JsonValueKind.True;
            list.Add(new TinyAsrWord(text, start, end, join));
        }
        return list;
    }
}

/// Dynamic C-ABI wrapper around `tinyasr` (`tinyasr.dll` / `opendictate_tinyasr_jni.dll` / `.so` / `.dylib`).
/// Uses 100% safe managed delegates and `NativeLibrary.TryLoad` so offline Windows builds and tests
/// succeed even when no native library is present on CI runners.
public sealed class TinyAsrNativeEngine : IDisposable
{
    private const int DefaultBeam = 4;
    private const int MaxDecompressedModelBytes = 128 * 1024 * 1024;
    private static readonly object SharedGate = new();
    private static (string Directory, TinyAsrNativeEngine Engine)? SharedCached;

    private readonly NativeApi _api;
    private IntPtr _models;
    private readonly object _gate = new();
    private bool _disposed;

    public IReadOnlyList<string> SupportedLanguages { get; }

    private TinyAsrNativeEngine(NativeApi api, IntPtr models, IReadOnlyList<string> languages)
    {
        _api = api;
        _models = models;
        SupportedLanguages = languages;
    }

    public static bool IsNativeRuntimeAvailable => NativeApi.Shared is not null;

    public static uint NativeRuntimeVersion => NativeApi.Shared?.Version() ?? 0u;

    public static string DefaultModelDirectory => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "OpenDictate",
        "Models",
        "tinyasr-dach-v2");

    public static IReadOnlyList<string> CandidateModelDirectories =>
    [
        Path.Combine(AppContext.BaseDirectory, "TinyASRModels"),
        DefaultModelDirectory,
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "OpenDictate",
            "models",
            "tinyasr")
    ];

    public static string? ResolveInstalledDirectory() =>
        CandidateModelDirectories.FirstOrDefault(dir => ResolveModelFiles(dir) is not null);

    public static bool IsModelInstalled =>
        IsNativeRuntimeAvailable && ResolveInstalledDirectory() is not null;

    public static TinyAsrNativeEngine GetShared()
    {
        string dir = ResolveInstalledDirectory()
            ?? throw new FileNotFoundException($"TinyASR model files missing in {DefaultModelDirectory}.");
        lock (SharedGate)
        {
            if (SharedCached is { } cached && string.Equals(cached.Directory, dir, StringComparison.Ordinal))
                return cached.Engine;
            var loaded = Load(dir);
            SharedCached = (dir, loaded);
            return loaded;
        }
    }

    public static void WarmInBackground()
    {
        if (!IsModelInstalled) return;
        _ = Task.Run(() =>
        {
            try { _ = GetShared(); }
            catch (Exception) { /* Surfaced on actual dictation attempt if damaged. */ }
        });
    }

    public static (string AsrPath, string VadPath, string? ParaPath)? ResolveModelFiles(string directory)
    {
        if (!Directory.Exists(directory)) return null;
        string[] asrNames =
        [
            "opendictate-tinyasr-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2-schweiz.tzf.gz",
            "opendictate-tinyasr-dach-en-v2.tzf.gz",
            "opendictate-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2.tzf",
            "opendictate-dach-v1-qat.tzf.gz",
            "opendictate-dach-v1.tzf.gz",
            "opendictate-dach-v1-qat.tzf",
            "opendictate-dach-v1.tzf",
            "model.tzf.gz",
            "model.tzf"
        ];
        string[] vadNames = ["silero_vad.onnx.gz", "silero_vad.onnx"];
        string[] paraNames = ["tinypar.tpar.gz", "tinypar.tpar"];

        string? asr = asrNames.Select(n => Path.Combine(directory, n)).FirstOrDefault(HasNonEmptyFile);
        string? vad = vadNames.Select(n => Path.Combine(directory, n)).FirstOrDefault(HasNonEmptyFile);
        if (asr is null || vad is null) return null;
        string? para = paraNames.Select(n => Path.Combine(directory, n)).FirstOrDefault(HasNonEmptyFile);
        return (asr, vad, para);
    }

    public static TinyAsrNativeEngine Load(string modelDirectory, int threads = 0)
    {
        var api = NativeApi.Shared
            ?? throw new InvalidOperationException("TinyASR native library is not available.");
        var resolved = ResolveModelFiles(modelDirectory)
            ?? throw new FileNotFoundException($"TinyASR model files missing in {modelDirectory}.");

        byte[] asrBytes = ReadPlainOrGzip(resolved.AsrPath, MaxDecompressedModelBytes);
        byte[] vadBytes = ReadPlainOrGzip(resolved.VadPath, 16 * 1024 * 1024);

        IntPtr errBuf = Marshal.AllocHGlobal(512);
        IntPtr asrPtr = Marshal.AllocHGlobal(Math.Max(asrBytes.Length, 1));
        IntPtr vadPtr = Marshal.AllocHGlobal(Math.Max(vadBytes.Length, 1));
        try
        {
            Marshal.WriteByte(errBuf, 0);
            Marshal.Copy(asrBytes, 0, asrPtr, asrBytes.Length);
            Marshal.Copy(vadBytes, 0, vadPtr, vadBytes.Length);

            IntPtr models = api.Load(asrPtr, (nuint)asrBytes.Length, vadPtr, (nuint)vadBytes.Length, errBuf, 512);
            if (models == IntPtr.Zero)
            {
                string reason = Marshal.PtrToStringUTF8(errBuf) ?? "corrupt or unsupported model";
                throw new InvalidDataException($"TinyASR load failed: {reason}");
            }

            if (resolved.ParaPath is not null)
            {
                byte[] paraBytes = ReadPlainOrGzip(resolved.ParaPath, 16 * 1024 * 1024);
                IntPtr paraPtr = Marshal.AllocHGlobal(Math.Max(paraBytes.Length, 1));
                try
                {
                    Marshal.Copy(paraBytes, 0, paraPtr, paraBytes.Length);
                    _ = api.SetPara(models, paraPtr, (nuint)paraBytes.Length, errBuf, 512);
                }
                finally
                {
                    Marshal.FreeHGlobal(paraPtr);
                }
            }

            uint workerCount = threads > 0
                ? (uint)Math.Clamp(threads, 1, 8)
                : (uint)Math.Clamp(Environment.ProcessorCount / 2, 1, 4);
            api.SetThreads(models, workerCount);

            uint langCount = api.LangCount(models);
            var langs = new List<string>((int)langCount);
            for (uint i = 0; i < langCount; i++)
            {
                IntPtr cStr = api.Lang(models, i);
                if (cStr != IntPtr.Zero)
                {
                    string? code = Marshal.PtrToStringUTF8(cStr);
                    if (!string.IsNullOrWhiteSpace(code)) langs.Add(code);
                }
            }
            return new TinyAsrNativeEngine(api, models, langs);
        }
        finally
        {
            Marshal.FreeHGlobal(vadPtr);
            Marshal.FreeHGlobal(asrPtr);
            Marshal.FreeHGlobal(errBuf);
        }
    }

    public string? MatchLanguage(string code)
    {
        if (string.IsNullOrWhiteSpace(code)) return null;
        string trimmed = code.Trim();
        foreach (string lang in SupportedLanguages)
        {
            if (string.Equals(lang, trimmed, StringComparison.OrdinalIgnoreCase))
                return lang;
        }
        string primary = trimmed.Split(['-', '_'])[0].ToLowerInvariant();
        foreach (string lang in SupportedLanguages)
        {
            string cand = lang.Split(['-', '_'])[0].ToLowerInvariant();
            if (cand == primary) return lang;
        }
        return null;
    }

    public string TranscribeWavBytes(
        ReadOnlySpan<byte> wavBytes,
        string language = "de",
        IEnumerable<string>? vocabulary = null,
        int beam = DefaultBeam)
    {
        float[] pcm = Decode16kMonoPcm16Wave(wavBytes);
        return TranscribePcm16k(pcm, language, vocabulary, beam);
    }

    public string TranscribePcm16k(
        ReadOnlySpan<float> pcm16k,
        string language = "de",
        IEnumerable<string>? vocabulary = null,
        int beam = DefaultBeam)
    {
        float[] prepared = PrepareBatchPcm16k(pcm16k);
        if (prepared.Length == 0) return string.Empty;

        string lang = MatchLanguage(language) ?? MatchLanguage("de") ?? SupportedLanguages.FirstOrDefault() ?? "de";
        string hint = BuildContextHint(vocabulary);

        lock (_gate)
        {
            ObjectDisposedException.ThrowIf(_disposed || _models == IntPtr.Zero, this);
            IntPtr errBuf = Marshal.AllocHGlobal(512);
            IntPtr langPtr = Marshal.StringToCoTaskMemUTF8(lang);
            IntPtr ctxPtr = Marshal.StringToCoTaskMemUTF8(hint);
            IntPtr emptyPtr = Marshal.StringToCoTaskMemUTF8(string.Empty);
            IntPtr fileHandle = IntPtr.Zero;
            try
            {
                Marshal.WriteByte(errBuf, 0);
                fileHandle = _api.FileNew(_models, langPtr, (uint)Math.Max(beam, 1), errBuf, 512);
                if (fileHandle == IntPtr.Zero)
                {
                    string reason = Marshal.PtrToStringUTF8(errBuf) ?? "tinyasr_file_new failed";
                    throw new InvalidOperationException(reason);
                }
                if (hint.Length > 0)
                    _api.FileSetContext(fileHandle, ctxPtr, emptyPtr, emptyPtr, 1.5f);

                var words = new List<TinyAsrWord>();
                const int chunkLen = 32_000;
                IntPtr chunkBuf = Marshal.AllocHGlobal(chunkLen * sizeof(float));
                try
                {
                    for (int offset = 0; offset < prepared.Length; offset += chunkLen)
                    {
                        int count = Math.Min(chunkLen, prepared.Length - offset);
                        Marshal.Copy(prepared, offset, chunkBuf, count);
                        _api.FilePush(fileHandle, chunkBuf, (nuint)count);
                        DrainFileWords(fileHandle, words);
                    }
                    _api.FileFinish(fileHandle);
                    DrainFileWords(fileHandle, words);
                }
                finally
                {
                    Marshal.FreeHGlobal(chunkBuf);
                }
                return TranscriptText.Sanitize(TinyAsrLiveState.FormatWords(words));
            }
            finally
            {
                if (fileHandle != IntPtr.Zero) _api.FileFree(fileHandle);
                Marshal.FreeCoTaskMem(emptyPtr);
                Marshal.FreeCoTaskMem(ctxPtr);
                Marshal.FreeCoTaskMem(langPtr);
                Marshal.FreeHGlobal(errBuf);
            }
        }
    }

    public TinyAsrLiveSession StartLiveSession(
        string language = "de",
        IEnumerable<string>? vocabulary = null,
        int beam = DefaultBeam)
    {
        string lang = MatchLanguage(language) ?? MatchLanguage("de") ?? SupportedLanguages.FirstOrDefault() ?? "de";
        string hint = BuildContextHint(vocabulary);

        lock (_gate)
        {
            ObjectDisposedException.ThrowIf(_disposed || _models == IntPtr.Zero, this);
            IntPtr errBuf = Marshal.AllocHGlobal(512);
            IntPtr langPtr = Marshal.StringToCoTaskMemUTF8(lang);
            IntPtr ctxPtr = Marshal.StringToCoTaskMemUTF8(hint);
            IntPtr emptyPtr = Marshal.StringToCoTaskMemUTF8(string.Empty);
            try
            {
                Marshal.WriteByte(errBuf, 0);
                IntPtr session = _api.SessionNew(_models, langPtr, IntPtr.Zero, (uint)Math.Max(beam, 1), 0, errBuf, 512);
                if (session == IntPtr.Zero)
                {
                    string reason = Marshal.PtrToStringUTF8(errBuf) ?? "tinyasr_session_new failed";
                    throw new InvalidOperationException(reason);
                }
                if (hint.Length > 0)
                    _api.SessionSetContext(session, ctxPtr, emptyPtr, emptyPtr, 1.5f);
                return new TinyAsrLiveSession(_api, session);
            }
            finally
            {
                Marshal.FreeCoTaskMem(emptyPtr);
                Marshal.FreeCoTaskMem(ctxPtr);
                Marshal.FreeCoTaskMem(langPtr);
                Marshal.FreeHGlobal(errBuf);
            }
        }
    }

    private void DrainFileWords(IntPtr fileHandle, List<TinyAsrWord> sink)
    {
        while (true)
        {
            IntPtr jsonPtr = _api.FileNext(fileHandle);
            if (jsonPtr == IntPtr.Zero) break;
            string? json = Marshal.PtrToStringUTF8(jsonPtr);
            sink.AddRange(TinyAsrLiveState.ParseFileWordsJson(json));
        }
    }

    public static float[] PrepareBatchPcm16k(ReadOnlySpan<float> samples)
    {
        if (samples.IsEmpty) return [];
        double sum = 0.0;
        int finiteCount = 0;
        foreach (float s in samples)
        {
            if (float.IsFinite(s))
            {
                sum += s;
                finiteCount++;
            }
        }
        if (finiteCount == 0) return [];
        float mean = (float)(sum / finiteCount);
        float[] output = new float[samples.Length];
        for (int i = 0; i < samples.Length; i++)
            output[i] = float.IsFinite(samples[i]) ? samples[i] - mean : 0f;

        const int frameSamples = 800;
        double activeEnergy = 0.0;
        int activeSamples = 0;
        float peak = 0f;
        for (int offset = 0; offset < output.Length; offset += frameSamples)
        {
            int end = Math.Min(offset + frameSamples, output.Length);
            double frameEnergy = 0.0;
            for (int k = offset; k < end; k++)
            {
                float v = output[k];
                frameEnergy += (double)v * v;
                float abs = MathF.Abs(v);
                if (abs > peak) peak = abs;
            }
            float rms = (float)Math.Sqrt(frameEnergy / (end - offset));
            if (rms >= 0.003f)
            {
                activeEnergy += frameEnergy;
                activeSamples += end - offset;
            }
        }
        if (activeSamples > 0 && peak > 1e-6f)
        {
            float speechRms = MathF.Max((float)Math.Sqrt(activeEnergy / activeSamples), 1e-6f);
            float dbfs = 20f * MathF.Log10(speechRms);
            if (dbfs < -26f)
            {
                float desiredDb = MathF.Min(-20f - dbfs, 18f);
                float gain = MathF.Min(MathF.Pow(10f, desiredDb / 20f), 8f);
                gain = MathF.Min(gain, MathF.Max(0.98f / peak, 1f));
                if (gain > 1.05f)
                {
                    for (int i = 0; i < output.Length; i++)
                        output[i] = Math.Clamp(output[i] * gain, -0.98f, 0.98f);
                }
            }
        }
        return output;
    }

    public static string BuildContextHint(IEnumerable<string>? vocabulary, int maxTerms = 160)
    {
        if (vocabulary is null || maxTerms <= 0) return string.Empty;
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var ordered = new List<string>();
        foreach (string raw in vocabulary)
        {
            int arrow = raw.IndexOf("->", StringComparison.Ordinal);
            string target = arrow >= 0 ? raw[(arrow + 2)..] : raw;
            string clean = target.Trim();
            if (clean.Length < 2) continue;
            if (seen.Add(clean))
            {
                ordered.Add(clean);
                if (ordered.Count >= maxTerms) break;
            }
        }
        return string.Join(", ", ordered);
    }

    public static string ApplyVocabularyReplacements(string text, IEnumerable<string>? vocabulary)
    {
        string current = TranscriptText.Sanitize(text);
        if (current.Length == 0 || vocabulary is null) return current;

        foreach (string entry in vocabulary)
        {
            int arrow = entry.IndexOf("->", StringComparison.Ordinal);
            string from = (arrow >= 0 ? entry[..arrow] : entry).Trim();
            string to = (arrow >= 0 ? entry[(arrow + 2)..] : entry).Trim();
            if (from.Length == 0 || to.Length == 0) continue;
            current = ReplaceWordBoundaryIgnoreCase(current, from, to);
        }
        return TranscriptText.Sanitize(current);
    }

    private static string ReplaceWordBoundaryIgnoreCase(string input, string needle, string replacement)
    {
        int start = 0;
        StringBuilder? sb = null;
        while (start <= input.Length - needle.Length)
        {
            int idx = input.IndexOf(needle, start, StringComparison.OrdinalIgnoreCase);
            if (idx < 0) break;
            bool leftBoundary = idx == 0 || !char.IsLetterOrDigit(input[idx - 1]);
            int end = idx + needle.Length;
            bool rightBoundary = end == input.Length || !char.IsLetterOrDigit(input[end]);
            if (leftBoundary && rightBoundary)
            {
                sb ??= new StringBuilder(input.Length + 16);
                sb.Append(input, start, idx - start);
                sb.Append(replacement);
                start = end;
            }
            else
            {
                sb?.Append(input, start, idx + 1 - start);
                start = idx + 1;
            }
        }
        if (sb is null) return input;
        if (start < input.Length) sb.Append(input, start, input.Length - start);
        return sb.ToString();
    }

    public static float[] Decode16kMonoPcm16Wave(ReadOnlySpan<byte> wavBytes)
    {
        if (wavBytes.Length < 44)
            throw new InvalidDataException("WAV header is shorter than 44 bytes.");
        if (!wavBytes[..4].SequenceEqual("RIFF"u8) || !wavBytes.Slice(8, 4).SequenceEqual("WAVE"u8))
            throw new InvalidDataException("Buffer is not a RIFF WAVE container.");

        ushort formatTag = 0;
        ushort channels = 0;
        uint sampleRate = 0;
        ushort bitsPerSample = 0;
        int offset = 12;
        while (offset + 8 <= wavBytes.Length)
        {
            var tag = wavBytes.Slice(offset, 4);
            int chunkLen = (int)BinaryPrimitives.ReadUInt32LittleEndian(wavBytes.Slice(offset + 4, 4));
            offset += 8;
            if (chunkLen < 0 || offset > wavBytes.Length) break;
            int available = Math.Min(chunkLen, wavBytes.Length - offset);
            if (tag.SequenceEqual("fmt "u8) && available >= 16)
            {
                formatTag = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(offset, 2));
                channels = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(offset + 2, 2));
                sampleRate = BinaryPrimitives.ReadUInt32LittleEndian(wavBytes.Slice(offset + 4, 4));
                bitsPerSample = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(offset + 14, 2));
            }
            else if (tag.SequenceEqual("data"u8))
            {
                if (formatTag != 1 || channels != 1 || sampleRate != 16_000 || bitsPerSample != 16)
                    throw new InvalidDataException("Expected 16 kHz mono 16-bit PCM WAV.");
                int sampleCount = available / 2;
                float[] pcm = new float[sampleCount];
                var data = wavBytes.Slice(offset, sampleCount * 2);
                for (int i = 0; i < sampleCount; i++)
                {
                    short s = BinaryPrimitives.ReadInt16LittleEndian(data.Slice(i * 2, 2));
                    pcm[i] = s / 32768f;
                }
                return pcm;
            }
            offset += chunkLen + (chunkLen & 1);
        }
        throw new InvalidDataException("WAV buffer contains no data chunk.");
    }

    public static byte[] ReadPlainOrGzip(string path, int maxBytes)
    {
        byte[] raw = File.ReadAllBytes(path);
        if (raw.Length >= 2 && raw[0] == 0x1F && raw[1] == 0x8B)
        {
            using var input = new MemoryStream(raw);
            using var gz = new GZipStream(input, CompressionMode.Decompress);
            using var output = new MemoryStream();
            byte[] buffer = new byte[65_536];
            int total = 0;
            while (true)
            {
                int read = gz.Read(buffer, 0, buffer.Length);
                if (read <= 0) break;
                total += read;
                if (total > maxBytes)
                    throw new InvalidDataException($"Decompressed model exceeds {maxBytes} bytes.");
                output.Write(buffer, 0, read);
            }
            return output.ToArray();
        }
        if (raw.Length > maxBytes)
            throw new InvalidDataException($"Model file exceeds {maxBytes} bytes.");
        return raw;
    }

    private static bool HasNonEmptyFile(string path) =>
        File.Exists(path) && new FileInfo(path).Length > 0;

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed) return;
            _disposed = true;
            IntPtr ptr = _models;
            _models = IntPtr.Zero;
            if (ptr != IntPtr.Zero)
                _api.Free(ptr);
        }
    }

    public sealed class TinyAsrLiveSession : IDisposable
    {
        private readonly NativeApi _api;
        private IntPtr _session;
        private readonly TinyAsrLiveState _state = new();
        private float _dcEma;
        private bool _dcInit;

        internal TinyAsrLiveSession(NativeApi api, IntPtr session)
        {
            _api = api;
            _session = session;
        }

        public TinyAsrLiveState PushPcm16k(ReadOnlySpan<float> samples)
        {
            if (_session == IntPtr.Zero || samples.IsEmpty) return _state;
            float[] clean = new float[samples.Length];
            for (int i = 0; i < samples.Length; i++)
            {
                float x = float.IsFinite(samples[i]) ? samples[i] : 0f;
                if (!_dcInit)
                {
                    _dcEma = x;
                    _dcInit = true;
                }
                else
                {
                    _dcEma += 0.001f * (x - _dcEma);
                }
                clean[i] = Math.Clamp(x - _dcEma, -1f, 1f);
            }
            IntPtr buf = Marshal.AllocHGlobal(clean.Length * sizeof(float));
            try
            {
                Marshal.Copy(clean, 0, buf, clean.Length);
                IntPtr jsonPtr = _api.SessionPush(_session, buf, (nuint)clean.Length);
                if (jsonPtr != IntPtr.Zero)
                    _state.ApplyEventsJson(Marshal.PtrToStringUTF8(jsonPtr));
                return _state;
            }
            finally
            {
                Marshal.FreeHGlobal(buf);
            }
        }

        public string Finish()
        {
            if (_session == IntPtr.Zero) return _state.CommittedText;
            IntPtr jsonPtr = _api.SessionFinish(_session);
            string? json = jsonPtr != IntPtr.Zero ? Marshal.PtrToStringUTF8(jsonPtr) : null;
            string result = _state.Finish(json);
            _api.SessionFree(_session);
            _session = IntPtr.Zero;
            return result;
        }

        public void Dispose()
        {
            if (_session != IntPtr.Zero)
            {
                _api.SessionFree(_session);
                _session = IntPtr.Zero;
            }
        }
    }

    internal sealed class NativeApi
    {
        internal static readonly NativeApi? Shared = TryOpen();

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate uint FnVersion();

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnLoad(IntPtr asr, nuint asrLen, IntPtr vad, nuint vadLen, IntPtr err, nuint errLen);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate int FnSetPara(IntPtr models, IntPtr para, nuint paraLen, IntPtr err, nuint errLen);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnFree(IntPtr models);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate uint FnLangCount(IntPtr models);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnLang(IntPtr models, uint index);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnSetThreads(IntPtr models, uint threads);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnSessionNew(IntPtr models, IntPtr lang, IntPtr clock, uint beam, int lowCpu, IntPtr err, nuint errLen);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnSessionSetContext(IntPtr session, IntPtr title, IntPtr desc, IntPtr caption, float score);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnSessionPush(IntPtr session, IntPtr pcm, nuint n);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnSessionFinish(IntPtr session);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnSessionFree(IntPtr session);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnFileNew(IntPtr models, IntPtr lang, uint beam, IntPtr err, nuint errLen);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnFileSetContext(IntPtr file, IntPtr title, IntPtr desc, IntPtr caption, float score);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnFilePush(IntPtr file, IntPtr pcm, nuint n);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnFileFinish(IntPtr file);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate IntPtr FnFileNext(IntPtr file);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void FnFileFree(IntPtr file);

        internal required FnVersion Version { get; init; }
        internal required FnLoad Load { get; init; }
        internal required FnSetPara SetPara { get; init; }
        internal required FnFree Free { get; init; }
        internal required FnLangCount LangCount { get; init; }
        internal required FnLang Lang { get; init; }
        internal required FnSetThreads SetThreads { get; init; }
        internal required FnSessionNew SessionNew { get; init; }
        internal required FnSessionSetContext SessionSetContext { get; init; }
        internal required FnSessionPush SessionPush { get; init; }
        internal required FnSessionFinish SessionFinish { get; init; }
        internal required FnSessionFree SessionFree { get; init; }
        internal required FnFileNew FileNew { get; init; }
        internal required FnFileSetContext FileSetContext { get; init; }
        internal required FnFilePush FilePush { get; init; }
        internal required FnFileFinish FileFinish { get; init; }
        internal required FnFileNext FileNext { get; init; }
        internal required FnFileFree FileFree { get; init; }

        private static NativeApi? TryOpen()
        {
            string baseDir = AppContext.BaseDirectory;
            string defaultDir = DefaultModelDirectory;
            string[] candidates =
            [
                Path.Combine(baseDir, "opendictate_tinyasr_jni.dll"),
                Path.Combine(baseDir, "tinyasr.dll"),
                Path.Combine(baseDir, "libopendictate_tinyasr_jni.so"),
                Path.Combine(baseDir, "libopendictate_tinyasr_jni.dylib"),
                Path.Combine(defaultDir, "opendictate_tinyasr_jni.dll"),
                Path.Combine(defaultDir, "tinyasr.dll"),
                "opendictate_tinyasr_jni",
                "tinyasr"
            ];
            foreach (string candidate in candidates)
            {
                if (NativeLibrary.TryLoad(candidate, out IntPtr handle))
                {
                    var loaded = Bind(handle);
                    if (loaded is not null) return loaded;
                }
            }
            return null;
        }

        private static NativeApi? Bind(IntPtr handle)
        {
            static T? Sym<T>(IntPtr h, string name) where T : Delegate =>
                NativeLibrary.TryGetExport(h, name, out IntPtr addr)
                    ? Marshal.GetDelegateForFunctionPointer<T>(addr)
                    : null;

            var version = Sym<FnVersion>(handle, "tinyasr_version");
            var load = Sym<FnLoad>(handle, "tinyasr_load");
            var setPara = Sym<FnSetPara>(handle, "tinyasr_set_para");
            var free = Sym<FnFree>(handle, "tinyasr_free");
            var langCount = Sym<FnLangCount>(handle, "tinyasr_lang_count");
            var lang = Sym<FnLang>(handle, "tinyasr_lang");
            var setThreads = Sym<FnSetThreads>(handle, "tinyasr_set_threads");
            var sessionNew = Sym<FnSessionNew>(handle, "tinyasr_session_new");
            var sessionSetContext = Sym<FnSessionSetContext>(handle, "tinyasr_session_set_context");
            var sessionPush = Sym<FnSessionPush>(handle, "tinyasr_session_push");
            var sessionFinish = Sym<FnSessionFinish>(handle, "tinyasr_session_finish");
            var sessionFree = Sym<FnSessionFree>(handle, "tinyasr_session_free");
            var fileNew = Sym<FnFileNew>(handle, "tinyasr_file_new");
            var fileSetContext = Sym<FnFileSetContext>(handle, "tinyasr_file_set_context");
            var filePush = Sym<FnFilePush>(handle, "tinyasr_file_push");
            var fileFinish = Sym<FnFileFinish>(handle, "tinyasr_file_finish");
            var fileNext = Sym<FnFileNext>(handle, "tinyasr_file_next");
            var fileFree = Sym<FnFileFree>(handle, "tinyasr_file_free");

            if (version is null || load is null || setPara is null || free is null ||
                langCount is null || lang is null || setThreads is null ||
                sessionNew is null || sessionSetContext is null || sessionPush is null ||
                sessionFinish is null || sessionFree is null || fileNew is null ||
                fileSetContext is null || filePush is null || fileFinish is null ||
                fileNext is null || fileFree is null)
            {
                return null;
            }

            return new NativeApi
            {
                Version = version,
                Load = load,
                SetPara = setPara,
                Free = free,
                LangCount = langCount,
                Lang = lang,
                SetThreads = setThreads,
                SessionNew = sessionNew,
                SessionSetContext = sessionSetContext,
                SessionPush = sessionPush,
                SessionFinish = sessionFinish,
                SessionFree = sessionFree,
                FileNew = fileNew,
                FileSetContext = fileSetContext,
                FilePush = filePush,
                FileFinish = fileFinish,
                FileNext = fileNext,
                FileFree = fileFree
            };
        }
    }
}
