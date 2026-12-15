# Contributing & Building Muse Bridge

## Build Rules
1. **Universal APK:** Never add `ndk { abiFilters ... }` to `app/build.gradle.kts`. Both **Release** and **Beta** builds must produce Universal APKs (all ABIs).
2. **Version Bump:** Every change to `app/` must increment `versionCode` and `versionName` in `app/build.gradle.kts` (for example `1404` / `"0.14.04"`).
3. **File Size Limit:** Keep every `.kt` file at **2,000 lines or fewer**. Split large screens or helpers into separate files when needed.
4. **Release vs Beta Channels:**
   - **Stable Release:** Normal pushes to `main` publish a public GitHub Release (`prerelease: false`), shown to all users via in-app auto-update.
   - **Beta Release:** Include `beta` in the commit message (or trigger `workflow_dispatch` with `prerelease=true`) to publish a pre-release (`prerelease: true`), shown only to users who enable **Receive beta updates** in Settings.

## Local Build (Contributors)
```bash
cd app
./gradlew assembleDebug
```
Without signing environment variables, Gradle uses the local debug keystore automatically.

## GitHub Actions CI
- **Pull Requests:** Builds Universal `assembleDebug` automatically without requiring repository signing secrets.
- **Main Branch:** Signs both debug and release Universal APKs with the project keystore, runs 16 KB page-size alignment checks (`tools/check_16kb.py`), and publishes `MuseBridge-release.apk` to GitHub Releases.
