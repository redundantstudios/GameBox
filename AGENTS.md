# GameBox — Agent Notes

## Release AAB for Google Play (read before touching build files)

- The **canonical Play upload key is the OLD key created 2026-09-26**.
  - Keystore: `release-key.jks` at the repo root (gitignored).
  - Alias: `redstudios`
  - Certificate SHA-256: `0A:24:BA:F6:27:0E:DA:20:5B:F1:03:7A:03:FA:24:E5:27:2A:70:3B:ED:FB:7B:91:76:2B:D1:29:71:8A:6B:4D`
  - Certificate SHA-1: `0C:4C:21:F3:08:F9:48:DA:54:1C:DE:1D:C7:51:32:D9:96:39:41:EA`
  - Credentials: `keystore.properties` (gitignored; never print or commit).
- **DO NOT use the 2026-12-04 key** (cert SHA-256 `AB:6E:0D:1A:…:C1:82`) for Play
  uploads. It will fail with a certificate mismatch unless the upload key was
  reset in Play Console.
- Build with JDK 17 and the project wrapper:
  `gradlew.bat clean :app:bundleRelease`
- Output: `app/build/outputs/bundle/release/app-release.aab`
- Always verify the AAB signer is `0A:24:BA:F6:…:6B:4D` before upload.
- Full procedure, verification commands and troubleshooting:
  **`RELEASE_BUILD_GUIDE.md`**.

## Never
- Never commit `release-key.jks`, `keystore.properties`, or any keystore/password.
- Never paste keystore contents, base64, or passwords into chat.
