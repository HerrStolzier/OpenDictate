using System.IO.Compression;
using System.Text;
using OpenDictate.Core;

internal static class TinyAsrChecks
{
    internal static int Run()
    {
        var cases = new (string Name, Action Body)[]
        {
            ("TinyASR live event reducer formats partial, commit, and replace paragraph tokens", () =>
            {
                var state = new TinyAsrLiveState();
                state.ApplyEventsJson("""[{"type":"partial","open":[{"text":"Ich","start":0.1,"end":0.3}],"tail":[{"text":"spreche...","start":0.3,"end":0.7}]}]""");
                Require(state.CommittedText == string.Empty && state.PreviewText == "Ich spreche...");

                state.ApplyEventsJson("""[{"type":"commit","words":[{"text":"Ich","start":0.1,"end":0.3},{"text":"spreche.","start":0.3,"end":0.7}]},{"type":"eou","at":0.9,"p":0.92}]""");
                Require(state.CommittedText == "Ich spreche." && state.PartialText == string.Empty);
                Require(state.LastEouProbability is > 0.9f);

                string finalText = state.Finish("""[{"type":"replace","words":[{"text":"Ich","start":0.1,"end":0.3},{"text":"\n\n","start":0.3,"end":0.3,"join":true},{"text":"spreche","start":0.3,"end":0.7},{"text":"!","start":0.7,"end":0.7,"join":true}]}]""");
                Require(finalText == "Ich\n\nspreche!");
            }),
            ("TinyASR audio conditioner removes DC bias and gently boosts quiet speech without cutting outer silence", () =>
            {
                float[] raw = new float[32_000];
                Array.Fill(raw, 0.04f);
                for (int i = 0; i < 16_000; i++)
                {
                    float phase = 2f * MathF.PI * 200f * i / 16_000f;
                    raw[8_000 + i] = 0.04f + 0.015f * MathF.Sin(phase);
                }
                float[] prepared = TinyAsrNativeEngine.PrepareBatchPcm16k(raw);
                Require(prepared.Length == raw.Length);
                double mean = 0.0;
                float peak = 0f;
                for (int i = 0; i < prepared.Length; i++)
                {
                    mean += prepared[i];
                    if (i >= 8_000 && i < 24_000)
                        peak = MathF.Max(peak, MathF.Abs(prepared[i]));
                }
                mean /= prepared.Length;
                Require(Math.Abs(mean) < 1e-4 && peak > 0.06f && peak <= 0.98f);
            }),
            ("TinyASR vocabulary context hint deduplicates target words and gzip loader unpacks bundles", () =>
            {
                string hint = TinyAsrNativeEngine.BuildContextHint(["open diktat -> OpenDictate", "Zürich", "OpenDictate", "x", "sigi -> Siggi"]);
                Require(hint == "OpenDictate, Zürich, Siggi");

                string dir = Path.Combine(Path.GetTempPath(), "opendictate-tinyasr-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(dir);
                try
                {
                    string v1Path = Path.Combine(dir, "opendictate-dach-v1-qat.tzf.gz");
                    string gzPath = Path.Combine(dir, "opendictate-tinyasr-dach-v2.tzf.gz");
                    byte[] payload = Encoding.UTF8.GetBytes("TZF5-v2-synthetic-header");
                    File.WriteAllBytes(v1Path, [9, 9, 9]);
                    using (var fs = File.Create(gzPath))
                    using (var gz = new GZipStream(fs, CompressionLevel.Fastest))
                    {
                        gz.Write(payload, 0, payload.Length);
                    }
                    File.WriteAllBytes(Path.Combine(dir, "silero_vad.onnx"), [1, 2, 3, 4]);

                    var resolved = TinyAsrNativeEngine.ResolveModelFiles(dir);
                    if (resolved is not { } files) throw new InvalidOperationException("TinyASR check failed.");
                    Require(Path.GetFileName(files.AsrPath) == "opendictate-tinyasr-dach-v2.tzf.gz");
                    byte[] unpacked = TinyAsrNativeEngine.ReadPlainOrGzip(files.AsrPath, 1024);
                    Require(unpacked.AsSpan().SequenceEqual(payload));

                    string replaced = TinyAsrNativeEngine.ApplyVocabularyReplacements(
                        "Wir nutzen open diktat in zürich.",
                        ["open diktat -> OpenDictate", "Zürich"]);
                    Require(replaced == "Wir nutzen OpenDictate in Zürich.");
                }
                finally
                {
                    Directory.Delete(dir, true);
                }
            })
        };

        int failures = 0;
        foreach (var (name, body) in cases)
        {
            try
            {
                body();
                Console.WriteLine($"PASS {name}");
            }
            catch (Exception ex)
            {
                failures++;
                Console.WriteLine($"FAIL {name}: {ex.GetType().Name}: {ex.Message}");
            }
        }

        string? verifyWav = Environment.GetEnvironmentVariable("OPENDICTATE_VERIFY_TINYASR_WAV");
        if (!string.IsNullOrWhiteSpace(verifyWav))
        {
            try
            {
                Require(TinyAsrNativeEngine.IsNativeRuntimeAvailable);
                Require(TinyAsrNativeEngine.IsModelInstalled);
                var engine = TinyAsrNativeEngine.GetShared();
                Require(engine.SupportedLanguages.Count > 0);
                byte[] wavBytes = File.ReadAllBytes(verifyWav);
                var swBatch = System.Diagnostics.Stopwatch.StartNew();
                string batchTranscript = engine.TranscribeWavBytes(wavBytes, "de");
                swBatch.Stop();

                float[] pcm = TinyAsrNativeEngine.Decode16kMonoPcm16Wave(wavBytes);
                var swStream = System.Diagnostics.Stopwatch.StartNew();
                string streamTranscript;
                using (var session = engine.StartLiveSession("de"))
                {
                    for (int offset = 0; offset < pcm.Length; offset += 1600)
                    {
                        int count = Math.Min(1600, pcm.Length - offset);
                        _ = session.PushPcm16k(pcm.AsSpan(offset, count));
                    }
                    streamTranscript = session.Finish();
                }
                swStream.Stop();

                Require(!string.IsNullOrWhiteSpace(batchTranscript));
                Require(!string.IsNullOrWhiteSpace(streamTranscript));
                string? expectedToken = Environment.GetEnvironmentVariable("OPENDICTATE_VERIFY_TINYASR_EXPECT");
                if (!string.IsNullOrWhiteSpace(expectedToken))
                {
                    Require(batchTranscript.Contains(expectedToken, StringComparison.OrdinalIgnoreCase));
                    Require(streamTranscript.Contains(expectedToken, StringComparison.OrdinalIgnoreCase));
                }
                Console.WriteLine($"PASS TinyASR native x64 batch ({swBatch.ElapsedMilliseconds} ms): {batchTranscript}");
                Console.WriteLine($"PASS TinyASR native x64 live-stream ({swStream.ElapsedMilliseconds} ms): {streamTranscript}");
            }
            catch (Exception ex)
            {
                failures++;
                Console.WriteLine($"FAIL TinyASR native x64 verification: {ex.GetType().Name}: {ex.Message}");
            }
        }

        return failures;
    }

    private static void Require(bool condition)
    {
        if (!condition) throw new InvalidOperationException("TinyASR check failed.");
    }
}
