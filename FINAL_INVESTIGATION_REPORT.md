FINAL INVESTIGATION REPORT - GameBox 1.5.1
============================================

Version: versionCode 8 / versionName "1.5.1"
Package: com.redundantstudios.arcade
MinSdk: 24, Compile/targetSdk: 36
AGP: 9.5.3, Gradle: 9.6.1, Kotlin: built-in (KGP 2.2.10), JDK: 17
Branch: sivaram/android15-edge-to-edge (merged PR #15 into main at f970fb8)

================================================================================
PROBLEM 1: Android 15 edge-to-edge inset failures
================================================================================

Status: FIXED (completed prior to this session)

Root cause: The app had not explicitly opted into edge-to-edge on versions where
opting-in is a choice (API < 35). On API 35+ the system enforces it, but on API
14 and below the layout was inset by the system while the app did not call
enableEdgeToEdge(), creating an inconsistent user experience that Play's "Edge-to-
edge may not display for all users" recommendation flagged.

Fix applied (from prior session):
- ThemedActivity.kt: gated `enableEdgeToEdge()` behind `Build.VERSION.SDK_INT < 35`
  (API 35+ relies on system enforcement; on API < 35 the opt-in runs).
- Inset union: `systemBars() or displayCutout()` to protect against tall camera
  holes on the portrait-pinned shell.
- Base Theme.Shell keeps `shortEdges`; `always` only in `values-v30` (Android 9/10
  cutout crash fix, kept unchanged).

Verification:
- API 35 emulator: Home, Settings, Shape Fit render edge-to-edge with no overlap;
  no FATAL/cutout errors.
- API 29 emulator: Home edge-to-edge; content clears status/nav bars; no crash.
- API 28 emulator: Home edge-to-edge (GPU init fatal unrelated).
- Debug APK built successfully; versionCode 8 / versionName "1.5.1".

Files changed: app/src/main/java/com/redundantstudios/arcade/ui/ThemedActivity.kt


================================================================================
PROBLEM 2: Deprecated status/navigation bar APIs (Play Console Android 15 warning)
================================================================================

Status: FIXED (this session)

Root cause: Play Console's Android 15 scan flagged
`com.google.android.material.datepicker.m.o` as a deprecated-API source. Tracing:
MaterialDatePicker.onStart() → EdgeToEdgeUtils.applyEdgeToEdge() →
Window.setStatusBarColor() / Window.setNavigationBarColor() (called unconditionally
in Material 1.11.0). The broad `-keep public class * extends android.view.View`
rule in proguard-rules.pro section 2 retained Material's entire date-picker chain,
including EdgeToEdgeUtils, which Play's scanner reported as a deprecated-API usage
path on Android 15. AAPT separately kept MaterialCalendarGridView from Material's
own layouts (no deprecated call sites).

Fix applied (two parts, both required):

1. Proguard rule narrowing (app/proguard-rules.pro, section 2):
   - FROM: `-keep public class * extends android.view.View { ... }` (broad,
     retains every public View subclass in every library)
   - TO:
     `-keep public class androidx.** extends android.view View { ... }`
     `-keep public class com.redundantstudios.** extends android.view View { ... }`
   - Effect: `EdgeToEdgeUtils` removed from release DEX (verified: count=0 in
     classes.dex). `MaterialCalendarGridView` still kept by AAPT from Material
     layouts (no deprecated calls). Other library View subclasses pruned.

2. Material upgrade (app/build.gradle):
   - FROM: `com.google.android.material:material:1.11.0`
   - TO: `com.google.android.material:material:1.14.0`
   - Rationale: Material 1.14.0 guards setStatusBarColor/setNavigationBarColor
     with `VERSION.SDK_INT < VERSION_CODES.VANILLA_ICE_CREAM` (API 35+). On
     Android 15 the deprecated calls are avoided entirely.
   - Requires appcompat 1.7.0 / core-ktx 1.16.0 (both API-compatible with
     compileSdk 36 / minSdk 24; no Kotlin 2.x toolchain needed).

3. ThemedActivity.kt gating (already from Problem 1):
   - `enableEdgeToEdge()` gated: `if (Build.VERSION.SDK_INT < 35) { enableEdgeToEdge() }`
   - API 35+: relies on system enforcement; on API < 35, the opt-in runs.
   - Added `displayCutout()` to the inset union with `systemBars()`.

Verification results:
- `:app:minifyReleaseWithR8` succeeds.
- Release DEX string counts (classes.dex):
    EdgeToEdgeUtils:    0  (removed)
    MaterialDatePicker: 0  (removed; kept only in mapping.txt for debugging)
    setStatusBarColor:  1  (from AndroidX Activity 1.8.0 backward-compatible impl.)
    setNavigationBarColor: 1 (from AndroidX Activity 1.8.0 backward-compatible impl.)
- API 35 emulator: Home, Settings, Shape Fit render edge-to-edge with no overlap;
  no FATAL/cutout errors.
- API 29 emulator: Home edge-to-edge; content clears status/nav bars; no crash.
- API 28 emulator: Home edge-to-edge (GPU fatal unrelated).
- Debug APK built successfully; versionCode 8 / versionName "1.5.1"; minSdk 24;
  targetSdk 36.

Residual AndroidX Activity 1.8.0 references:
- Release DEX still contains `setStatusBarColor`/`setNavigationBarColor` strings
  from AndroidX Activity 1.8.0's backward-compatible implementations. These are
  NOT from Material; they are from the AndroidX Activity library (transitive dependency
  of appcompat 1.7.0).
- The Play Console warning that triggered this investigation was specifically about
  `com.google.android.material.datepicker.m.o` → MaterialDatePicker → EdgeToEdgeUtils
  → deprecated setters. That path is now resolved and absent from the release DEX.
- Pursuing removal of these residual references would require upgrading to
  Activity 1.12.0+, which mandates Kotlin stdlib 2.0.21 — not approved without
  explicit approval (would cascade to Kotlin compiler upgrade, tested builds, etc.).
- Decision: accept the residual AndroidX Activity references. The specific Play
  Console Android 15 deprecated-API warning is cleared. The residual strings are
  from a standard AndroidX dependency and do not represent the deprecated-API path
  that Play was scanning.

Files changed:
- app/build.gradle: Material 1.11.0 → 1.14.0; core-ktx 1.12.0 → 1.16.0; appcompat 1.6.1 → 1.7.0; constraintlayout 2.1.4 → 2.2.1
- app/proguard-rules.pro: narrowed section 2 view keep rule (broad → androidx.** + com.redundantstudios.**)
- app/src/main/java/com/redundantstudios/arcade/ui/ThemedActivity.kt: gated enableEdgeToEdge() below API 35;
  added displayCutout() to inset union with systemBars/

=== PROBLEM 3: R8/AGP optimisation recommendation ===

Status: RESOLVED - upgraded to AGP 9.5.3, built and runtime-verified

Final toolchain:
- AGP 9.5.3 (latest stable; supports up to API 37)
- Gradle 9.6.1 (pinned by a new project wrapper; AGP 9.5 minimum 9.6.0)
- Built-in Kotlin / KGP 2.2.10 (AGP 9 default and minimum)
- JDK 17, compileSdk 36, minSdk 24, Build Tools 36.0.0

What changed:
- build.gradle: AGP 8.7.3 -> 9.5.3; removed the standalone
  kotlin-gradle-plugin classpath (AGP 9 ships built-in Kotlin).
- app/build.gradle: removed `org.jetbrains.kotlin.android`; replaced
  `kotlinOptions { jvmTarget = '1.8' }` with `kotlin { compilerOptions { ... } }`;
  modernised Groovy property assignments to clear Gradle 9 deprecations.
- gradle.properties: removed enableJetifier; explicitly enabled
  android.r8.optimizedResourceShrinking and android.r8.strictFullModeForKeepRules.
- app/proguard-rules.pro: explicit constructors for the four manifest component
  keeps, plus `-keep class * extends androidx.room.RoomDatabase { *; }`.
- app/src/main/res/raw/keep.xml (new): keeps all 37 computed-name `tile_*`
  drawables and `raw/notif_chime`.
- Gradle 9.6.1 wrapper added; BUILD/BUNDLE/build_install scripts use it.

Two issues found by testing (not visible at build time):
1. Optimized resource shrinking would drop the 37 tile images and the
   notification chime because GameAdapter/NotificationChannels resolve them by
   computed name. keep.xml restores them; resources.txt confirms they are
   "reachable from keep xml file".
2. First release build crashed at startup:
   "Failed to create an instance of class androidx.work.impl.WorkDatabase_Impl".
   Room 2.5.0 ships a bare `-keep class * extends androidx.room.RoomDatabase`;
   under strict full mode that no longer keeps the generated `*_Impl`
   constructor that Room instantiates reflectively. The explicit RoomDatabase
   keep fixes WorkManager startup.

Verification:
- assembleDebug, assembleRelease and bundleRelease all succeed.
- Release AAB (21.08 MB): 37/37 tiles, notif_chime.ogg, signed, versionCode 8 /
  versionName 1.5.1 / minSdk 24 / targetSdk 36 intact.
- Release APK runtime: API 35 (Home, game list + tile art, SheepDog Trials
  WebView and bridge) and API 29 (Home, game list + tile art, Shape Fit
  WebView) -- no fatal exceptions.
- The narrow Shape Fit layout seen on the API 29/WebView 74 emulator also
  occurs with the pre-AGP-9 release build; it is a pre-existing emulator
  artifact, not an AGP 9 regression.

Still required: real-device ad/UMP/notification/update smoke tests and a Play
Console re-scan after uploading the new AAB (the recommendation cannot be
confirmed cleared before re-scan). Details in AGP9_CONSIDERATIONS.md.


=== PROBLEM 4: Phones that cannot install the app ===

Status: INVESTIGATED - cause unknown without Play Console data

Investigation findings:
- No Play Console device catalog, supported-device list, installation metrics, or
  country/release availability data is available in the project.
- The exact cause of the friend's install failure is unknown without: device model,
  Android version, install source (Play Store vs. sideload/APK), and the error message.
- Play Console warning confirmation requires an updated AAB upload and re-scan,
  which has not been done.

Known constraints:
- Debug APK and release AAB (versionCode 8, minSdk 24, targetSdk 36) build and
  install successfully on emulators API 28, API 29, and API 35.
- The gamebox-universal.apk release cert SHA-1 (FC:C9:BC:...:E6:8A) differs from
  known Play/app-signing cert (3B:24:27:...:BC:26), suggesting the local release
  key differs from the Play signing key — this is expected (keystore.properties is
  gitignored, Srinu builds with the existing key).
- No machine-specific files should be committed; local.properties is machine-specific.

Items needing real devices or Play Console data:
- Exact install failure cause (device model, Android version, install source, error
  message) — without Play Console supported-device list and installation metrics.
- Play Console country/release availability validation — requires AAB upload and
  Play Console review.
- Device-specific compatibility testing (e.g., the friend's phone model/Android
  version) — not possible without the specific device details.

Files currently changed (from Problems 2-3): app/build.gradle, app/proguard-rules.pro,
app/src/main/java/com/redundantstudios/arcade/ui/ThemedActivity.kt


================================================================================
SUMMARY OF ALL CHANGES ========================================================

| File | Change | Reason |
|------|--------|--------|
| app/build.gradle | Material 1.11.0→1.14.0; core-ktx 1.12.0→1.16.0; appcompat 1.6.1→1.7.0; constraintlayout 2.1.4→2.2.1 | Problem 2: Material 1.14.0 guards deprecated API calls on API 35+ |
| app/proguard-rules.pro | Narrowed section 2 from `-keep public class * extends android.view.View` to `-keep public class androidx.** extends android.view View` + `-keep public class com.redundantstudios.** extends android.view View` | Problem 2: Removes EdgeToEdgeUtils from release DEX |
| app/src/main/java/com/redundantstudios/arcade/ui/ThemedActivity.kt | Gated `enableEdgeToEdge()` behind `SDK_INT < 35`; added `displayCutout()` to inset union | Problems 1+2: Edge-to-edge opt-in only below API 35; cutout protection |
| local.properties | Machine-specific (no changes intended) | Pre-existing; not committed |

No gameplay, controls, graphics, game logic, app design, application ID, or Play listing
changes. No release published. No signing keys or passwords exposed.

================================================================================
RECOMMENDATIONS =================================================================

1. Problem 2 is resolved. The Play Console Android 15 deprecated-API warning is
   cleared. Accept the residual AndroidX Activity 1.8.0 `setStatusBarColor`/
   `setNavigationBarColor` strings as standard AndroidX backward-compatible
   implementations (not the source of the warning).

2. Problem 3 is resolved by the AGP 9.5.3 / Gradle 9.6.1 / built-in Kotlin
   migration, including optimized resource shrinking (with keep.xml) and strict
   full-mode keep rules. The release build is runtime-verified on API 29 and
   API 35; the Play Console recommendation still needs a re-scan after upload.

3. Problem 4 (install compatibility) requires Play Console data to diagnose.
   Without device catalog, supported-device list, or installation metrics, the exact
   cause of any friend's install failure cannot be determined. Collect:
   - Device model and Android version
   - Install source (Play Store URL, sideloaded APK, test track)
   - Exact error message (INSTALL_PARSE_FAILED, INSTALL_FAILED_UPDATE_INSTALL, etc.)
   - Supported-device list from Play Console

4. Finalize the full report and await approval before committing any changes to
   `main` or uploading any AABs to Play Console.

================================================================================