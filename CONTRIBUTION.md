# Contributing to Blood Hex (`selftwo/blood-hex-tinyasr`)

Anyone is welcome to collaborate, test, report issues, and submit Pull Requests!

To keep **Blood Hex** fast, crash-proof, and Play-Protect-safe on Android devices (especially Samsung Galaxy S23 Ultra), **nothing is pushed directly to `main`**. All changes go through **GitHub Issues** and **Pull Requests** reviewed and approved by the maintainers (`@selftwo`).

---

## How Access & Collaboration Work

- **Public collaboration**: Anyone on GitHub can fork this repository, open Issues, discuss improvements, and submit Pull Requests from their fork.
- **No direct pushes to `main`**: The `main` branch is strictly protected—no direct commits, no force pushes, and no branch deletions.
- **Maintainer review required**: Every PR requires maintainer (`@selftwo`) review and approval via `.github/CODEOWNERS`. New commits pushed after an approval automatically dismiss stale approvals until re-reviewed, and all review conversations must be resolved before merge.

---

## Non-Negotiable Project Rules

Before writing code or opening a PR, make sure your change respects all core invariants:

1. **Telegram TinyASR ONLY**: Do **not** add Whisper, Parakeet, Sherpa, Vosk, or any other/larger ASR engine. Only `dkaraush/tinyasr` (`TelegramMessenger/TinyASR`) + `silero_vad.onnx` + `tinypar.tpar` + `tinylid.bin`.
2. **Keep the Blood (`0.0.28`) Native Core**: Core WAV WAL/repair, catalog, TinyLID candidate planning, transcript/SRT/timestamp formatting, and history search/stats live in `blood_core/` (`libhexblood.so`). If you modify any `.blood` file, rebuild `libhexblood.so` and `app/src/main/cpp/hexblood.h` and verify `blood check`, `blood test`, and `blood lint` (0 warnings).
3. **English, Hindi & Malayalam Pre-Bundled Offline**: Keep `en-es-it-pt.tzf`, `hi-mr-ur.tzf`, `ta-te-kn-ml.tzf`, `silero_vad.onnx`, `tinypar.tpar`, and `tinylid.bin` bundled offline in `app/src/main/assets/tinyasr/`.
4. **Play Protect & Android 15/16 Compliance**:
   - Every shipped `.so` must pass `app/src/main/cpp/check-imports.cmake` (zero `fork`, `vfork`, `ptrace`, `execl*`, `execv*`, `posix_spawn*`, `popen`, `dlopen`, `system`).
   - All `.so` LOAD segments and APK zipalign must stay **16 KB page-aligned** (`0x4000` ELF alignment, `zipalign -c -P 16 4`).
   - Never add `REQUEST_INSTALL_PACKAGES` or `UPDATE_PACKAGES_WITHOUT_USER_ACTION`.
   - Keep R8 minification (`isMinifyEnabled = true`, `isShrinkResources = true`) working with all 32 JNI native methods preserved.
5. **Side-by-Side Package ID**: Keep `applicationId = "ly.anoma.hex.blood"` (`namespace = "ly.anoma.hex"`).
6. **Never Commit Secrets or Keystores**: Never commit `signing/`, `*.jks`, `keystore.properties`, API keys, or tokens.

---

## Raising a GitHub Issue

Open an issue at [github.com/selftwo/blood-hex-tinyasr/issues](https://github.com/selftwo/blood-hex-tinyasr/issues) for:
- **Bug reports** (crashes, ANRs, audio glitches, R8 errors, One UI background kills, Malayalam/Hindi/English transcription issues)
- **Usability & keyboard ergonomics feedback** (layouts, swipe accuracy, live captions, Wispr Flow Recordings Hub)
- **Feature proposals or performance ideas** (open an issue first before starting large refactors!)

---

## Submitting a Pull Request

1. **Fork** `selftwo/blood-hex-tinyasr` to your GitHub account.
2. **Clone** your fork and create a descriptive feature branch:
   ```bash
   git clone https://github.com/<your-username>/blood-hex-tinyasr.git
   cd blood-hex-tinyasr
   git checkout -b fix/short-descriptive-name
   ```
3. **Make focused, minimal changes** and add regression tests (in `app/src/test/java/ly/anoma/hex/speech/PersonaAndDurabilityTest.kt` or `blood_core/`).
4. **Run the verification suite locally before opening your PR**:
   ```bash
   # Android JVM + 7-Persona test suite (must be 100% pass)
   ANDROID_HOME=/opt/android-sdk ./gradlew testDebugUnitTest

   # If you edited blood_core/*.blood:
   cd blood_core && blood check && blood test --show-output && blood lint && cd ..

   # Optional: verify release APK build, Play Protect symbols, and R8 JNI preservation
   ANDROID_HOME=/opt/android-sdk ./gradlew assembleRelease
   ```
5. **Push to your fork** and **open a Pull Request** targeting `selftwo/blood-hex-tinyasr:main`.
6. Fill out the PR checklist completely—include before/after screenshots, `logcat`, or benchmark numbers for UI/audio/perf changes.
7. Address review comments; once approved by `@selftwo`, maintainers will merge your PR.

---

## Testing & Pressure-Testing Guides
- Live Android emulator / device testing matrix: **[HANDOFF.md](HANDOFF.md)**
- Adversarial code/JNI/concurrency/durability audit prompt: **[PRESSURE_TEST_PROMPT.md](PRESSURE_TEST_PROMPT.md)**
