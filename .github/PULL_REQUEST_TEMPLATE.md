## Summary
<!-- Describe what this PR changes and why. Link related GitHub Issue(s): Fixes #... -->

## Type of Change
- [ ] Bug fix
- [ ] Usability / UI improvement
- [ ] Performance / APK size optimization
- [ ] Audio / TinyASR / Blood Core improvement
- [ ] Tests / Documentation

## Verification Checklist
- [ ] Read [CONTRIBUTION.md](CONTRIBUTION.md)
- [ ] Strictly **Telegram TinyASR only** (no Whisper/Parakeet/other ASR models added)
- [ ] **Blood Core** (`blood_core/`) intact (`blood check`, `blood test`, `blood lint` pass if `.blood` changed)
- [ ] `./gradlew testDebugUnitTest` passes with 0 failures
- [ ] No private signing keystores, credentials, or secrets committed
- [ ] Play Protect (`check-imports.cmake`), 16 KB alignment, and R8 JNI preservation (`TinyAsrNative` / `BloodCoreNative`) intact

## Evidence (Screenshots, Benchmarks, or `logcat`)
<!-- Attach before/after screenshots for UI changes, benchmark output for speed/size changes, or device/emulator logs -->
