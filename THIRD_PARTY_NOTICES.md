# Third-party notices and licenses

This is a modified fork of **Offline Translator** by David Ventura
(https://github.com/DavidVentura/offline-translator), licensed under the
**GNU General Public License v3.0**. The full text is in `LICENSE`.

**Modifications (December 2026, by 1Vyacheslav11):**
offline speech input for Russian (T-one via sherpa-onnx) and English
(Whisper base.en + Silero VAD via sherpa-onnx), and the build workflow
changes needed for it. All other code is unchanged from upstream.

Per GPL-3.0, the corresponding source of every distributed build must be
available under the same license, and the original copyright headers in
the source files must be kept.

> **Status column.** "Verified" means the license was checked against a
> primary source (a repository, a license file or a model card) during a
> review on 2026-12-22. "Not verified" means it is stated from general
> knowledge and must be checked before any public release.

## A. Speech recognition added in this fork

| Component | Used for | License | Status |
|---|---|---|---|
| sherpa-onnx 2.0.3 (k2-fsa) | Speech recognition runtime, VAD | Apache-2.0 | Verified (package metadata) |
| T-one streaming Russian model (T-Software DC, exported by sherpa-onnx) | Russian speech recognition | Apache-2.0 | Verified (LICENSE file in the model archive) |
| Whisper base.en, int8 export (OpenAI, via sherpa-onnx) | English speech recognition | MIT | Not verified (no license file in the archive; OpenAI publishes Whisper under MIT) |
| Silero VAD | Detecting the end of a phrase | MIT | Not verified |
| ONNX Runtime (bundled in sherpa-onnx AAR) | Model inference | MIT | Not verified |

Unused leftovers still downloaded by `build.yml` (planned for removal):
streaming zipformer en-20M (Apache-2.0 per its model card, not
re-verified) and the English punctuation model.

## B. Components that come with upstream Offline Translator

| Component | Used for | License | Status |
|---|---|---|---|
| Offline Translator (David Ventura) | The app itself | GPL-3.0 | Verified (LICENSE file in the repository) |
| Firefox Translations models (Mozilla, Bergamot project) | Text translation | MPL-2.0 | Verified indirectly (the `mozilla/translations` repository is MPL-2.0 and several model mirrors state MPL-2.0); confirm on the Mozilla page |
| slimt, MNN | Translation and OCR/TTS inference engines | Not checked | Not verified |
| PaddleOCR models | Image text recognition | Apache-2.0 | Not verified |
| cld2 | Language detection | Apache-2.0 | Not verified |
| Wiktionary data (via Kaikki) | Dictionary | CC BY-SA 4.0 (attribution and share-alike required) | Not verified |
| Readability.js, mupdf, lopdf | Web page / PDF handling | Apache-2.0 / AGPL-3.0 / MIT | Not verified (mupdf is believed to be AGPL; check) |
| AndroidX, uCrop, JNA | Android libraries | Mostly Apache-2.0 | Not verified |

## C. Text-to-speech voices (downloaded by the app at run time)

| Voice family | License situation | Status |
|---|---|---|
| Piper voices | License differs **per voice** (see each MODEL_CARD). Many voices are fine-tuned from the Lessac voice, whose Blizzard 2013 dataset allows research use only. Piper takes no position on whether the weights are derivative works. | Verified (Piper licensing documentation and discussions) |
| Meta MMS-TTS voices | **CC BY-NC 4.0, non-commercial only.** | Verified (model card) |
| Kokoro | Apache-2.0 | Not verified |
| Coqui VITS, Mimic3, sherpa VITS voices | Depends on each voice | Not verified |

## D. Hosting

By default the app reads its catalog from
`https://offline-translator.davidv.dev/index_v7.json`
(`AppSettings.DEFAULT_CATALOG_INDEX_URL`). Most translation models, voices
and dictionaries are downloaded from that server, which belongs to the
upstream author. A public release should not depend on someone else's
server without permission; use your own mirror or ask the author.

## E. What this means for a paid version

* The upstream app code is GPL-3.0. A closed-source paid product cannot
  reuse it; the app layer would have to be rewritten.
* The speech models used here (T-one, Whisper, Silero VAD, sherpa-onnx)
  and the Mozilla translation models carry licenses that appear to allow
  commercial use, subject to the Status column above and legal review.
* Do not ship MMS-TTS voices commercially. Check every Piper voice chain
  before shipping it commercially.

This document is not legal advice.
