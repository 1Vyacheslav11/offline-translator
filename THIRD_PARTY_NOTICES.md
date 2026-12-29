# Third-party notices and licenses

This is a modified fork of **Offline Translator** by David Ventura
(https://github.com/DavidVentura/offline-translator), licensed under the
**GNU General Public License v3.0**. The full text is in `LICENSE`.

**Modifications (December 2026, by 1Vyacheslav11):**
* offline speech input for Russian (T-one via sherpa-onnx) and English
  (Whisper base.en + Silero VAD via sherpa-onnx), with sound and vibration cues;
* a new name ("Reoro Translator"), application id and launcher icon;
* language packs are downloaded from a mirror in this repository's releases
  (see section D) instead of the upstream server;
* build workflow changes needed for the above.

All other code is unchanged from upstream. Per GPL-3.0, the corresponding source
of every distributed build must be available under the same license, and the
original copyright headers in the source files must be kept.

The mascot artwork used for the launcher icon is provided by the project owner.
Its rights are to be confirmed before any commercial use.

> **Status column.** "Verified" means the license was checked against a primary
> source (a repository, a license file or a model card) during a review.
> "Not verified" means it is stated from general knowledge and must be checked
> before any public or commercial release. Last review: 2026-12-26.

## A. Speech recognition added in this fork

| Component | Used for | License | Status |
|---|---|---|---|
| sherpa-onnx 2.0.3 (k2-fsa) | Speech recognition runtime, VAD | Apache-2.0 | Verified (package metadata) |
| T-one streaming Russian model (T-Software DC, exported by sherpa-onnx) | Russian speech recognition | Apache-2.0 | Verified (LICENSE file in the model archive) |
| Whisper base.en, int8 export (OpenAI, via sherpa-onnx) | English speech recognition | MIT | Not verified (no license file in the archive; OpenAI publishes Whisper under MIT) |
| Silero VAD | Detecting phrase boundaries | MIT | Not verified |
| ONNX Runtime (bundled in the sherpa-onnx AAR) | Model inference | MIT | Not verified |

## B. Components that come with upstream Offline Translator

| Component | Used for | License | Status |
|---|---|---|---|
| Offline Translator (David Ventura) | The app itself | GPL-3.0 | Verified (LICENSE file in the repository) |
| Firefox Translations models (Mozilla, Bergamot project) | Text translation | MPL-2.0 | Verified indirectly (the `mozilla/translations` repository is MPL-2.0 and several model mirrors state MPL-2.0); confirm on the Mozilla page |
| slimt, MNN | Translation and OCR/TTS inference engines | Not checked | Not verified |
| PaddleOCR models | Image text recognition | Apache-2.0 | Not verified |
| cld2 | Language detection | Apache-2.0 | Not verified |
| Wiktionary data (via Kaikki) | Dictionary | CC BY-SA 4.0 (attribution and share-alike required) | Not verified |
| espeak-ng data (language dictionaries for pronunciation) | Text-to-speech support files | GPL-3.0 | Not verified |
| Readability.js, mupdf, lopdf | Web page / PDF handling | Apache-2.0 / AGPL-3.0 / MIT | Not verified (mupdf is believed to be AGPL; check) |
| AndroidX, uCrop, JNA | Android libraries | Mostly Apache-2.0 | Not verified |

## C. Text-to-speech voices

The app downloads voices at run time. Only the voices marked "mirrored" are
copied to this repository's mirror; all other voices are still downloaded from
the upstream server and are outside the scope of this mirror.

### English and Russian voices (the ones we rely on)

| Voice | License situation | Mirrored | Status |
|---|---|---|---|
| Kokoro (English voices `af_heart`, `bf_emma`) | Apache-2.0 weights, trained on permissively licensed data. Pronunciation uses espeak-ng (GPL-3.0). | yes | Verified (model card); espeak-ng use not checked |
| Piper `ru_RU-denis-medium` | Dataset NabuCasa voice-datasets, **CC0**. Fine-tuned from the Piper `lessac` English voice, whose original corpus is described by Piper as research-only; whether a fine-tuned voice is a derivative work is unresolved. | yes | Verified (model card); derivative question needs legal review |
| Piper `ru_RU-ruslan-medium` | Dataset **CC BY-NC-SA 4.0** (non-commercial). Fine-tuned from `lessac`. | no | Verified (model card) |
| Piper `ru_RU-irina-medium` | Dataset RHVoice, license listed as **"Unknown"**. Fine-tuned from `lessac`. | no | Verified (model card) |
| Piper `ru_RU-dmitri-medium` | Not checked | no | Not verified |

### Other voices

| Voice family | License situation | Status |
|---|---|---|
| Other Piper voices (about 100) | License differs **per voice** (see each MODEL_CARD). Many are fine-tuned from `lessac`. Piper takes no position on whether the weights are derivative works. | Verified (Piper licensing documentation and discussions) |
| Meta MMS-TTS voices | **CC BY-NC 4.0, non-commercial only.** | Verified (model card) |
| Coqui VITS, Cotovia, GlowTTS, Mimic3, sherpa VITS voices | Depends on each voice | Not verified |

## D. Hosting and the mirror

* The app reads its catalog from
  `https://github.com/1Vyacheslav11/offline-translator/releases/download/language-packs-1/index_v7.json`
  (`AppSettings.DEFAULT_CATALOG_INDEX_URL`). The upstream default was
  `https://offline-translator.davidv.dev/index_v7.json`.
* The release `language-packs-1` holds unmodified copies of the translation,
  dictionary, OCR and support packs, plus the three voices marked "mirrored"
  above. The catalog in that release points to these copies for them and to the
  upstream server for everything else. The files are copied by
  `mirror_to_release.py` (workflow "Mirror language packs").
* The upstream author was asked beforehand and replied (issue #408 in
  DavidVentura/offline-translator) that mirroring the packs and changing the
  index to point at the mirror is his preferred approach.
* Keep a backup copy of the mirror elsewhere; release files disappear if the
  repository is deleted or made private.

## E. What this means for a paid version

* The upstream app code is GPL-3.0. A closed-source paid product cannot reuse
  it; the app layer would have to be rewritten.
* The speech models used here (T-one, Whisper, Silero VAD, sherpa-onnx) and the
  Mozilla translation models carry licenses that appear to allow commercial use,
  subject to the Status columns above and legal review.
* Do not ship MMS-TTS voices commercially. Do not ship `ruslan` or `irina`.
  Check every other Piper voice chain, and the `lessac` question for `denis`,
  before shipping any of them commercially.
* Russian has no clearly safe ready-made voice at the moment: options are the
  phone's built-in voice, a commissioned or self-trained voice, or a cloud voice.

This document is not legal advice.
