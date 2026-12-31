# Handoff: Live Android Emulator / Device Testing & Usability Iteration for Blood Hex (Telegram TinyASR + Blood Core)

You are taking over **Blood Hex** (`ly.anoma.hex.blood`), an offline Android keyboard + unlimited voice dictation + Wispr Flow-style recordings app built for **Samsung Galaxy S23 Ultra (`arm64-v8a`)**.

## 1. Non-Negotiable Constraints (DO NOT VIOLATE)
1. **Telegram TinyASR ONLY**: Strictly NO Whisper, NO Parakeet, NO Sherpa, NO Vosk, NO other ASR models anywhere in the codebase or APK. Only `dkaraush/tinyasr` (`TelegramMessenger/TinyASR`) + `silero_vad.onnx` + `tinypar.tpar` + `tinylid.bin`.
2. **Keep the Blood (`0.0.28`) Native Core**: Core WAV WAL/repair, 38-pack/75-language catalog, TinyLID candidate planner, transcript/SRT/timestamp formatting, and search/stats live in `blood_core/` and compile to `libhexblood.so`. Recompile `libhexblood.so` if you edit `.blood` files (`blood check`, `blood test`, `blood lint` must stay 100% green).
3. **English + Hindi + Malayalam Pre-Bundled Offline**: `en-es-it-pt.tzf`, `hi-mr-ur.tzf`, `ta-te-kn-ml.tzf`, `silero_vad.onnx`, `tinypar.tpar`, and `tinylid.bin` MUST remain bundled in `app/src/main/assets/tinyasr/` (stored raw in repo and Deflate-compressed in APK; `TinyAsrPackManager` extracts them atomically on first launch).
4. **Play Protect & Android 15/16 Safety**:
   - Every shipped `.so` must pass `app/src/main/cpp/check-imports.cmake` (no `fork`/`vfork`/`ptrace`/`execl*`/`execv*`/`posix_spawn*`/`popen`/`dlopen`/`system`).
   - Every `.so` LOAD segment and APK zipalign must stay **16 KB page-aligned** (`zipalign -c -P 16 4` and `0x4000` ELF alignment).
   - Keep `isMinifyEnabled = true`, `isShrinkResources = true`, and verify all 32 JNI native methods stay intact via `dexdump`.
   - Never add `REQUEST_INSTALL_PACKAGES`.
5. **Side-by-side Install**: Keep `applicationId = "ly.anoma.hex.blood"` (`namespace = "ly.anoma.hex"`) so it installs next to Play Store Hex Beta.

---

## 2. Quick Fetch (Repo + Prebuilt Signed Release APK)
```bash
git clone https://github.com/selftwo/blood-hex-tinyasr.git
cd blood-hex-tinyasr
./scripts/fetch-apk.sh
# Reassembles BloodHex-TinyASR-S23Ultra-arm64.apk (111.1 MiB) from releases/v1.0.0/ and verifies SHA-256:
# 90b1ef1275145be9e71cebdb0ddc8dd2dd6115026bb41ea62f74dc6dff4def77
```
- **Google Drive 1-Click Download**: https://drive.google.com/file/d/19lSgFkLndKStyGvMhgeIfS816r5h0H4Q/view?usp=drivesdk

---

## 3. Baseline Verification Already Completed
- **Blood Core (`blood_core/`)**: 14/14 passed, 0 lints (`--opt 3 --lto full`).
- **Native TinyASR + Blood E2E**:
  - `ta-te-kn-ml` Malayalam pack load + `"ml"` session/file decoder verified.
  - Focused TinyLID (`en,hi,ml`): `lang=en`, `conf=0.880`, `273.1 ms`.
  - 15.4-min offline file decode (`beam=2`): `73.47 s` (`12.6× RT`, `1.71×` faster than `beam=4`), flat `80.2 MB` peak RSS.
  - Streaming-first `finish()` latency (after 2.2m stream with TinyPar `replace=1`): **`60.0 ms`** (`2,105×` faster stop-to-text vs old full re-decode).
- **Android JVM & 7-Persona Suite (`./gradlew testDebugUnitTest`)**: **643 / 643 passed** (0 failures, 0 skipped).
- **Signed Release APK**: `111.1 MiB`, v2 signed, 16 KB aligned, Play Protect clean, **32 / 32 JNI methods preserved by R8**.
- **What Has NOT Been Tested Yet (YOUR MISSION)**:
  - Previous build VM lacked `/dev/kvm`, so the app has **never been booted, visually inspected, interacted with, or live-audio-tested on a real Android emulator or physical device**.

---

## 4. Emulator / Device Setup Instructions
- **Preferred**: Boot an **ARM64 Android 14/15/16 emulator** (`arm64-v8a`) or attach a real ARM64 Android phone via `adb`, then run `adb install -r BloodHex-TinyASR-S23Ultra-arm64.apk`.
- **If your VM only has an `x86_64` KVM emulator**:
  1. Clone `https://github.com/dkaraush/tinyasr` and build `x86_64-linux-android` `libtinyasr.a` into `app/src/main/cpp/tinyasr/lib/x86_64/libtinyasr.a`.
  2. Build `libhexblood.so` for `android-x86_64` into `app/src/main/jniLibs/x86_64/libhexblood.so`.
  3. Temporarily add `"x86_64"` to `abiFilters` in `app/build.gradle.kts` for emulator testing—then **revert to `arm64-v8a`-only** before building the final S23 Ultra release APK.
- **Audio Injection**: Inject real speech WAV clips (English, Hindi, Hinglish, Malayalam, Manglish, and a 5–15 minute clip) via emulator virtual mic / PulseAudio loopback AND via `ACTION_SEND` audio-file sharing (`adb shell am start -a android.intent.action.SEND -t audio/wav ...`).

---

## 5. End-to-End Live Test Matrix (6 Personas)

### Scenario A — First-Launch & Airplane-Mode Onboarding (Traveler Persona)
1. Enable **Airplane Mode** before first launch.
2. Open Blood Hex -> verify onboarding (`SetupScreen`), Mic permission, Notification permission (Android 13+), Enable Keyboard -> Select Default Keyboard.
3. Measure cold-start unpack time of the 6 bundled TinyASR assets (`en-es-it-pt.tzf`, `hi-mr-ur.tzf`, `ta-te-kn-ml.tzf`, `silero_vad.onnx`, `tinypar.tpar`, `tinylid.bin`) + compressed `en.hextm` typing model into `noBackupFilesDir`. Confirm **zero crashes**, **zero R8 reflection errors**, and **zero network calls** in `logcat`.
4. Open Blood Hex keyboard in Chrome, Notes, and Messages.

### Scenario B — Gboard-Grade Keyboard Ergonomics & Visual Polish (Daily Typist Persona)
1. Inspect height, key spacing, dark & light mode contrast (One UI light/dark), Inter font, number row, spacebar cursor slide, backspace swipe-delete, swipe typing, autocorrect strip, emoji picker/search, clipboard history, and `VoiceBarView` transitions.
2. Test portrait, landscape, split-screen, and `fontScale = 1.3` accessibility scaling.
3. Check for clipped labels, cramped badges, double padding, or `< 48dp` touch targets.

### Scenario C — Live Streaming, Instant Finish & EN/HI/ML Switching (Multilingual Persona)
1. Dictate **English** -> verify live streaming captions in `StripView`/`VoiceBarView`, instant `< 150ms` insertion on Stop (fast-path `LiveSession.finishToResult()` without WAV re-decode), and clean punctuation.
2. Dictate **Hindi & Hinglish** with Auto-detect (TinyLID) ON -> verify automatic background switch to `hi-mr-ur` within ~2.5s, Devanagari danda `।` formatting (no stray `.`), and English QWERTY swipe/autocorrect preserved.
3. Dictate **Malayalam & Manglish** with Auto-detect (TinyLID) ON -> verify automatic background switch to `ta-te-kn-ml` (`ml`, NOT Tamil/Kannada/Telugu!), accurate Malayalam script output, and QWERTY swipe/autocorrect preserved.
4. Test `SpeechMenu` quick switch and `HexRecognitionService` / `SpeechRequestActivity` voice routing from another app.

### Scenario D — Unlimited Long Dictation & Crash Durability (Journalist / Traveler Persona)
1. Run a 5–15+ minute dictation from BOTH the keyboard and Recordings Hub (`Record Note`).
2. Verify `DictationForegroundService` live chronometer, Pause/Resume behavior, and flat memory (`adb shell dumpsys meminfo ly.anoma.hex.blood`).
3. **Crash Test**: Mid-recording (~45s in), run `adb shell am force-stop ly.anoma.hex.blood`.
4. Relaunch Blood Hex -> verify **Interrupted recording** banner shows repaired WAV duration, and **Recover** accurately transcribes all preserved audio.
5. Verify a `< 250ms` crash stub is pruned automatically.

### Scenario E — Wispr Flow Recordings Hub & Audio Import (Power Archivist Persona)
1. Populate 20+ recordings (English, Hindi, Malayalam, starred, multi-minute) including `ACTION_SEND` `.wav`/`.m4a`/`.ogg` imports.
2. Test instant Blood search, `All / English / Hindi / Malayalam / Starred / Interrupted` filter chips, and WPM/Saved/Audio stats.
3. In `RecordingDetailScreen`: play audio, scrub slider smoothly, toggle `1× / 1.5× / 2×`, background app (confirm pause on `ON_PAUSE`), replay after completion, tap **Word Timestamps** to seek, edit transcript, **Re-transcribe** (Auto TinyLID + explicit EN/HI/ML), Copy/Share Text, Share Audio (`.wav`), Export `.SRT`, and Delete (confirmation dialog).

### Scenario F — Languages Manager & Settings Polish
1. Verify English, Hindi, and Malayalam all show **"Bundled"** offline.
2. With network ON, test 1-tap download + SHA-256 verification + removal of an optional pack (e.g. `fr-de`).
3. Audit **Keyboard & Settings** tab (`HexSettings.kt`): zero dead toggles, clean back-navigation, no double safe-area insets.

---

## 6. Final Verification Gate Before Pushing Changes
1. `cd blood_core && blood check && blood test && blood lint`
2. `ANDROID_HOME=/opt/android-sdk ./gradlew testDebugUnitTest assembleRelease --no-daemon`
3. Verify signed `arm64-v8a` APK: `apksigner verify --verbose`, `zipalign -c -P 16 4`, `llvm-readelf -l` (`0x4000`), `check-imports.cmake`, zero Whisper/Parakeet files, and `dexdump` confirming all 32 JNI native methods preserved by R8.
