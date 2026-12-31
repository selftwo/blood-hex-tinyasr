# Adversarial Pressure-Test & Optimization Audit Prompt (For Cloud Coding Agents)

Copy and paste the prompt below into another cloud coding agent:

---

```markdown
# Adversarial Pressure-Test & Optimization Audit: Blood Hex (Telegram TinyASR + Blood Core)

You are performing a ruthless, adversarial pressure test and engineering review of **Blood Hex** (`ly.anoma.hex.blood`), an offline Android keyboard + unlimited voice dictation + Wispr Flow-style recordings app built for **Samsung Galaxy S23 Ultra (`arm64-v8a`)**.

## Setup (Clone & Fetch APK)
```bash
git clone https://github.com/selftwo/blood-hex-tinyasr.git
cd blood-hex-tinyasr
./scripts/fetch-apk.sh
```
- **GitHub Repo**: https://github.com/selftwo/blood-hex-tinyasr
- **Release Tag**: https://github.com/selftwo/blood-hex-tinyasr/releases/tag/v1.0.0
- **One-Line APK Fetch**: `curl -fsSL https://raw.githubusercontent.com/selftwo/blood-hex-tinyasr/main/scripts/fetch-apk.sh | bash`
- **Google Drive 1-Click APK**: https://drive.google.com/file/d/19lSgFkLndKStyGvMhgeIfS816r5h0H4Q/view?usp=drivesdk
- **Expected SHA-256**: `90b1ef1275145be9e71cebdb0ddc8dd2dd6115026bb41ea62f74dc6dff4def77`

## Hard Constraints (Reject any suggestion that violates these)
1. **Telegram TinyASR ONLY** — strictly NO Whisper, Parakeet, Sherpa, Vosk, or larger models.
2. **Keep the Blood (`0.0.28`) native core** (`blood_core/` -> `libhexblood.so`).
3. **English + Hindi + Malayalam ONLY** pre-bundled offline (`en-es-it-pt.tzf`, `hi-mr-ur.tzf`, `ta-te-kn-ml.tzf`, `silero_vad.onnx`, `tinypar.tpar`, `tinylid.bin`).
4. **Play Protect & Android 15/16 Compliance**: `check-imports.cmake` clean, 16 KB ELF LOAD alignment + `zipalign -c -P 16 4`, `applicationId = "ly.anoma.hex.blood"`.

## Pressure-Test Checklist (Try to BREAK Everything!)

### 1. R8 Minification & Runtime Reflection Audit
- Inspect `app/proguard-rules.pro` and audit R8 `mapping.txt` + `dexdump` against ALL Compose, Emoji2, `FileProvider`, `Notification`, `SharedPreferences`, and `org.json` paths.
- Hunt for any `NoSuchMethodError`, `ClassNotFoundException`, or stripped `BuildConfig` / `Parcelable` / lambda class across every entry point (`MainActivity`, `HexKeyboard`, `RecordingsHubScreen`, `LanguagesScreen`, `HexSettings`, `SpeechRequestActivity`, `HexRecognitionService`, `QuickDictationTile`).
- Stress-test `TypingModel.readCompressedOrMapped()` and `DictationSounds` compressed-asset extraction under multi-threaded first-launch races, low storage, and APK version upgrades.

### 2. Concurrency, Lifecycle & Native JNI/FFI Torture Test
- Audit `app/src/main/cpp/hextinyasr_jni.c`:
  - Check `JNI_OnLoad`/`JNI_OnUnload` thread safety and `g_string_cls`/`g_utf8_name` failure paths.
  - Check 24 KB stack usage (`jshort sstack[4096]` + `float fstack[4096]`) in `nativeSessionPushPcm16` / `nativeFilePushPcm16` / `nativeLidDetectPcm16` + Blood `4 KiB` stack buffer for stack-overflow risk on worker threads.
  - Check ARM64 NEON `pcm16_to_f32_into` for unaligned pointers, odd lengths (1, 7, 8, 9, 4095, 4096, 4097), `-32768` / `32767` extremes, and `length == 0`.
  - Check `tls_pinned_cores` behavior on big.LITTLE Snapdragon 8 Gen 2 (1× X3 + 4× A715/A710 + 3× A510) under thermal throttling.
- Audit `MicCapture.kt` + `TinyAsrEngine.kt`:
  - **Race condition hunt**: What happens when `streamThread` runs live TinyLID, closes `session`, opens a new `session`, and replays 2.5s of buffered chunks while the user taps Stop (`finishSentinel`), Cancel, or Pause? Can `liveResult` drop trailing words or deadlock `join(10_000)`?
  - **15–60 min continuous dictation**: Can `streamQueue` (256 × 200ms = 51.2s) overflow during cold model loading (42 MB `.tzf`)? Verify `liveDropped` cleanly falls back to `transcribeDurableFile` with zero lost audio.
  - **Pause/Resume timing**: Check whether pausing for 2+ minutes skews `LiveSession` EOU/silence timeouts, `elapsedMs`, or `DictationForegroundService` chronometer.
  - **Cancellation mid-decode**: Trigger `cancel()` and `onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL)` mid-stream and mid-file-decode; prove zero UAF / SIGSEGV via `activeSessions` ref-counting.
  - **English / Hindi / Hinglish / Malayalam / Manglish**: Test real speech samples—measure WER/CER, TinyLID confusion matrix (`en,hi,ml`), and verify Devanagari danda `।` and Malayalam punctuation/spacing don't break `SpokenText.format()`.

### 3. Crash Durability, File Corruption & Samsung One UI Survival
- Kill process (`SIGKILL` / `am force-stop`) at 100ms, 2s, 5 min, mid-`fsync` checkpoint, mid-transcription, and mid-pack-download.
- Verify `DurableWavWriter` + `RecordingStore` + Blood `wav_wal.blood` prune `<250ms` stubs, repair odd-byte WAV tails, never corrupt an active recording during concurrent `refresh()`, and recover 100% of audio on relaunch.
- Verify Android 14/15/16 `FOREGROUND_SERVICE_MICROPHONE`, `onTimeout()`, `PARTIAL_WAKE_LOCK` release on all error/cancel paths, and `FileProvider` URI grants on WhatsApp/Gmail/Telegram.

### 4. First-Launch Speed, Memory & APK Size Optimization Opportunities
- Measure cold unpack time of 125 MB raw TinyASR assets + 4.1 MB typing model from Deflate-compressed APK into `noBackupFilesDir` (and peak storage footprint).
- Evaluate whether pre-warming `en-es-it-pt` in `warmupAsync` creates unnecessary ~120 MB RAM pressure on IME open when the user only wants to type (not dictate).
- Check `assets/sounds/` (1.03 MB WAVs) for OGG/Opus compression savings.
- Check whether `tinypar.tpar` (`format_all` at `session.finish()`) scales cleanly on 60-minute transcripts (`fin_json` size & Blood JNI copy limits).

## Required Output Format
1. **Reproduction Commands & Concrete Evidence** (logs, `dumpsys meminfo`, frame timing, crash traces if any).
2. **Ranked Findings (`P0 Critical / Crash / Data Loss`, `P1 Bug / Race / Wrong Output`, `P2 Perf / Size / UX Polish`)** with exact `file:line`, minimal repro, root cause, and concrete patch.
3. **Patches + Full Re-verification**: Fix every proven P0/P1 issue, add regression tests, and pass `blood test`, `blood lint`, `./gradlew testDebugUnitTest assembleRelease`, `apksigner`, `zipalign -c -P 16 4`, `check-imports.cmake`, and R8 `dexdump` (32/32 JNI methods).
```
