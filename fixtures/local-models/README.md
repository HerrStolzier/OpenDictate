# Shared local-model manifest

`manifest.json` pins the local speech-recognition and translation models shared across
Linux, Android and Windows:

- **Speech (`speech`):** [NVIDIA Parakeet TDT 0.6B v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3)
  in INT8 ONNX form ([`istupakov/parakeet-tdt-0.6b-v3-onnx`](https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx),
  commit `8f23f0c03c8761650bdb5b40aaf3e40d2c15f1ce`, ~640 MiB, **CC BY 4.0**), covering
  25 European languages including German and English with built-in casing and punctuation.
- **Translation (`translation`):** [Mozilla Firefox Translations](https://github.com/mozilla/firefox-translations-models)
  (Bergamot student models, **MPL 2.0**) in INT8 ONNX form
  ([`marcosremar2/firefox-translations-ucast-onnx`](https://huggingface.co/marcosremar2/firefox-translations-ucast-onnx),
  commit `b09aac4d42436afb3fa71c537ca97cb3e3235a28`, 34–56 MiB per pair), covering all
  13 OpenDictate target languages (`en, de, fr, es, it, pt, nl, pl, tr, uk, ja, zh, ko`)
  directly to/from English and via a two-step English pivot between non-English pairs.
- **Runtime (`runtime`):** Microsoft ONNX Runtime 1.32.0 (**MIT**), used on Linux only
  when no system `libonnxruntime.so` (such as Arch's `onnxruntime-cpu`) is installed.

## Rules

- Every file is verified by exact byte count and SHA-256 before activation.
- Nothing is downloaded silently during dictation; downloads happen only on explicit user
  confirmation with size disclosure.
- Hosting note: Hugging Face / PyPI URLs are pinned by immutable commit/hash for beta
  prototyping; public distribution hosting is decided before general release.
