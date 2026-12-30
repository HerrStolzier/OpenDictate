# DACH reference corpus (Step 0)

`corpus.json` holds the fixed 18-sentence DACH evaluation set (German everyday sentences
with numbers ≥ 13, times, compounds, DACH IT anglicisms, Austrian and Swiss Standard
German terms, `du`/`Sie` register pairs, and `EN → DE` reverse checks) together with the
verified greedy outputs of Mozilla Firefox Translations INT8 ONNX.

## Step 0 verification summary (2 December 2026, 2-vCPU Linux x86_64)

- **License check:**
  - `nvidia/parakeet-tdt-0.6b-v3` (`istupakov/parakeet-tdt-0.6b-v3-onnx`): **CC-BY-4.0** (permitted).
  - `mozilla/firefox-translations-models` (`marcosremar2/firefox-translations-ucast-onnx`): **MPL-2.0** (permitted).
  - `primeline/parakeet-primeline`: **CC-BY-4.0** (optional German fine-tune, permitted).
  - `Flurin17/parakeet-tdt-0.6b-v3-swiss-german`: **CC-BY-NC-4.0** (**blocked** for commercial distribution).
- **Parakeet TDT 0.6B v3 INT8 (`~640 MiB`):**
  - Warm 2-thread CPU latency on real reference clips: `2.75 s` German audio in `689 ms`
    (`RTF 0.25`), `3.85 s` English in `752 ms` (`RTF 0.20`), `4.97 s` French in `834 ms`
    (`RTF 0.17`), `5.33 s` Spanish in `938 ms` (`RTF 0.18`), with casing and punctuation.
  - Reference clips and synthetic TTS (`espeak-ng`) prove pipeline execution only, not
    general human microphone quality; DACH anglicisms and proper nouns benefit from the
    local post-transcription vocabulary replacement pass.
- **Firefox Translations INT8 (`34–56 MiB` per pair):**
  - Warm 2-thread CPU latency across the 18 sentences: `109–248 ms` single hop (`DE ↔ EN`),
    `226–416 ms` two-hop pivot (`DE → EN → FR/IT`).
  - Handles compounds (*Einkommensteuererklärung*, *Datenschutzgrundverordnung*), DACH IT
    terms (*Pull Request*, *Daily Standup*, *Kubernetes-Cluster*, *Slack-Channel*) and
    Swiss/Austrian standard terms (*Jänner*, *Velo*, *Billett*, *allfällig*, *Marillen*)
    without hallucination.
  - Measured limits: rare Austrian dialect nouns (*Paradeiser*) stay untranslated, and
    two-hop `DE → EN → FR/IT` collapses `du` vs. `Sie` through English `"you"`.
