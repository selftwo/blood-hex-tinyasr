# Blood Hex (`ly.anoma.hex.blood`)

Offline Android keyboard, unlimited crash-proof voice dictation, and Wispr Flow-style recordings hub built for **Samsung Galaxy S23 Ultra (`arm64-v8a`)**, powered exclusively by **Telegram's TinyASR** (`dkaraush/tinyasr`, Apache 2.0) and a native **Blood (`0.0.28`)** core (`libhexblood.so`), built on **Hex Keyboard** (`anomalyco/hex`, MIT).

> **Strict TinyASR-Only Policy**: Zero Whisper, zero Parakeet, zero Sherpa, zero Vosk, zero external cloud APIs.

---

## Download Signed Release APK (`arm64-v8a`)

| Source | Link / Command |
|---|---|
| **1-Click Phone Download (Google Drive)** | [View / Download](https://drive.google.com/file/d/19lSgFkLndKStyGvMhgeIfS816r5h0H4Q/view?usp=drivesdk) · [Direct Download](https://drive.google.com/uc?export=download&id=19lSgFkLndKStyGvMhgeIfS816r5h0H4Q) |
| **Inside Cloned Repo (Instant Offline)** | `./scripts/fetch-apk.sh` (reassembles `releases/v1.0.0/*.part-*` & verifies SHA-256) |
| **One-Line Cloud Agent Fetch** | `curl -fsSL https://raw.githubusercontent.com/selftwo/blood-hex-tinyasr/main/scripts/fetch-apk.sh \| bash` |
| **GitHub Release Notes** | [v1.0.0](https://github.com/selftwo/blood-hex-tinyasr/releases/tag/v1.0.0) |
| **APK Size** | **`111.1 MiB`** (`116,533,270` bytes — R8 minified, compressed DEX & assets; only `7.20 MB` non-model app footprint) |
| **SHA-256** | `90b1ef1275145be9e71cebdb0ddc8dd2dd6115026bb41ea62f74dc6dff4def77` |
| **Package ID** | `ly.anoma.hex.blood` (installs cleanly **side-by-side** with Play Store `Hex keyboard (Beta)`) |

---

## Key Features

- **English, Hindi & Malayalam Pre-Bundled Offline**:
  - `en-es-it-pt.tzf` (English), `hi-mr-ur.tzf` (Hindi + Hinglish), `ta-te-kn-ml.tzf` (Malayalam + Manglish), `silero_vad.onnx`, `tinypar.tpar`, and `tinylid.bin` ship directly inside the APK (zero Wi-Fi wait on first launch).
  - Focused `en,hi,ml` TinyLID spoken language detection automatically switches live sessions mid-speech without false matches to unrelated languages.
  - 1-tap SHA-256 verified downloader for all remaining 35 Telegram TinyASR packs (75 languages total).
- **Unlimited Long Dictation & Crash-Proof Durability**:
  - Streams 16 kHz mono PCM16 continuously to disk WAV (`DurableWavWriter`) with periodic header patching & `fsync` checkpoints (no 1-minute cap; supports multi-hour dictations up to 37h / 4 GiB RIFF cap).
  - `DictationForegroundService` (`microphone` FGS + live chronometer) + `PARTIAL_WAKE_LOCK` survive Samsung One UI background throttling.
  - Process death (`SIGKILL`) mid-recording automatically triggers Blood Core WAV inspection/repair on relaunch with 1-tap **Recover**.
- **Streaming-First Instant Finish**:
  - `MicCapture` runs `LiveSession` (`beam=2`) live while speaking + background TinyLID, committing final TinyPar-formatted text in **`~60 ms`** on Stop (skipping redundant full-WAV re-decode; seamless fallback to sliding-window `tinyasr_file_*` if any chunk drops).
  - Hardened C JNI bridge (`hextinyasr_jni.c`): `JNI_OnLoad` cached global refs, ARM64 NEON vectorized PCM16→float32 with 4096-sample stack fast-path (zero `malloc`/`free` per 200ms chunk), thread-local Snapdragon 8 Gen 2 big/prime core pinning, and `activeSessions` ref-counting (zero UAF).
- **Wispr Flow-Style Recordings Hub**:
  - Chronological feed with timestamps, duration, language, target app, WPM/time-saved stats, instant Blood native search, `All / English / Hindi / Malayalam / Starred / Interrupted` filters.
  - Built-in audio player (`1× / 1.5× / 2×`, smooth scrub, pauses on background), tappable **Word Timestamps**, inline transcript edit, **Re-transcribe** in Auto (TinyLID) or any installed language, file inspector, 1-tap Copy / Share Text / Share `.wav` / Export `.SRT`, standalone **Record Note**, and `ACTION_SEND` / `ACTION_VIEW` `audio/*` import.
- **Default Android Keyboard + System Voice Input**:
  - Full Hex keyboard features (English/Hinglish/Manglish QWERTY swipe typing, autocorrect, predictive strip, spacebar cursor swipe, backspace word delete, clipboard history, inline autofill, emoji picker & search, number row, split mode, custom height, haptics, dictation sounds).
  - `HexRecognitionService` & `SpeechRequestActivity` enabled by default so Gboard/other apps can also route voice dictation to offline TinyASR.

---

## Architecture

```
blood_core/                    # Blood 0.0.28 native engine -> libhexblood.so (406 KB, 16KB aligned)
├── catalog.blood              # 38-pack / 75-language registry & TinyLID candidate planner
├── wav_wal.blood              # RIFF/WAV header builder, 4 GiB clamp, crash inspector & odd-byte repair
├── transcript.blood           # Live event merger, SRT & [MM:SS] formatter
├── history.blood              # Sub-ms full-text search & WPM/time-saved analytics
├── c_api.blood                # Exported C ABI -> app/src/main/cpp/hexblood.h
└── *_tests.blood              # 14/14 native Blood unit & durability stress tests (0 lints)

app/src/main/cpp/
├── hextinyasr_jni.c           # Hardened JNI bridge (NEON PCM16->f32, JNI_OnLoad cache, big-core pin)
├── tinyasr/lib/arm64-v8a/     # Prebuilt Rust libtinyasr.a (LTO=fat, runtime ARMv8.6 i8mm/dotprod/neon)
├── CMakeLists.txt             # Links libtinyasr.a + libhexblood.so -> libhextinyasr.so (16KB aligned)
└── check-imports.cmake        # Build-time Play Protect forbidden-symbol gate

app/src/main/assets/tinyasr/   # Pre-bundled EN + HI + ML + Silero VAD + TinyPar + TinyLID + SHA256SUMS.txt
native_tests/                  # Native C E2E 15-minute TinyASR + Blood benchmark/durability harness
```

---

## Verification & Benchmarks

| Check | Result |
|---|---|
| **Blood Core (`blood check && blood test && blood lint`)** | **14 / 14 passed**, **0 lint findings** |
| **Android JVM & 7-Persona Suite (`./gradlew testDebugUnitTest`)** | **643 / 643 passed** (0 failures, 0 skipped) |
| **Native 15.4-min Offline File Decode (`beam=4` -> `beam=2`)** | `125.96 s` -> **`73.47 s`** (`12.6× RT`, **`1.71×` faster**, flat `80.2 MB` RSS) |
| **Native Streaming-First `finish()` Latency (2.2m stream, TinyPar)** | **`60.0 ms`** (**`2,105×` faster** stop-to-text vs old `15.4m` re-decode + LID) |
| **Malayalam Pack (`ta-te-kn-ml`) Native Verification** | Loaded (`ta te kn ml`), `"ml"` session & file decoder verified |
| **APK Binary & R8 Audit** | `apksigner` v2 PASS · `zipalign -c -P 16 4` PASS · `0x4000` ELF LOAD alignment PASS · `check-imports.cmake` Play Protect PASS · **32 / 32 JNI native methods preserved by R8** |

---

## Building from Source

```bash
# 1. Run all 643 unit & persona tests
ANDROID_HOME=/opt/android-sdk ./gradlew testDebugUnitTest

# 2. Build unsigned/debug or signed release APK
# (Provide your own signing keystore via HEX_ANDROID_KEYSTORE_PROPERTIES=/path/to/keystore.properties)
ANDROID_HOME=/opt/android-sdk ./gradlew assembleRelease

# 3. (Optional) Test & rebuild Blood native core (requires Blood 0.0.28)
cd blood_core && blood check && blood test --show-output && blood lint
blood build --release --opt 3 --lto full --target android-arm64 --emit cdylib \
  --emit-header ../app/src/main/cpp/hexblood.h \
  -o ../app/src/main/jniLibs/arm64-v8a/libhexblood.so
```

---

## Contributing
Anyone can collaborate via **GitHub Issues** and **Pull Requests** (from a fork). Direct pushes to `main` are blocked; every PR is reviewed and approved by the maintainers (`@selftwo`).
- Read **[CONTRIBUTION.md](CONTRIBUTION.md)** before submitting a PR.
- Live emulator/device test matrix: **[HANDOFF.md](HANDOFF.md)**
- Adversarial cloud-agent audit prompt: **[PRESSURE_TEST_PROMPT.md](PRESSURE_TEST_PROMPT.md)**

---

## Setup on Samsung Galaxy S23 Ultra
1. Download and install `BloodHex-TinyASR-S23Ultra-arm64.apk`.
2. Open **Blood Hex** and grant **Microphone** + **Notifications**.
3. Enable & select **Blood Hex** under **Settings → General management → Keyboard list and default → Default keyboard**.
4. *(Optional — route Gboard voice dictation to offline TinyASR)* Go to **Settings → Apps → Choose default apps → Digital assistant app → Voice input** → **Blood Hex**.
5. *(Recommended for 30–60+ min dictations on One UI)* Long-press **Blood Hex** → **App info → Battery → Unrestricted**.
