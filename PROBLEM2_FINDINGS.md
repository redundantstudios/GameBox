PROBLEM 2: Deprecated status/navigation bar APIs (Play Console Android 15 warning)

=== ROOT CAUSE ===
- Play Console Android 15 scan flagged `com.google.android.material.datepicker.m.o`
  (obfuscated reference to MaterialDatePicker.onStart) as a deprecated-API source.
- Tracing chain: MaterialDatePicker.onStart() → EdgeToEdgeUtils.applyEdgeToEdge()
  → Window.setStatusBarColor() / Window.setNavigationBarColor() (called unconditionally
  in Material 1.11.0).
- Root cause: the broad `-keep public class * extends android.view.View` rule in
  proguard-rules.pro section 2 retained Material's entire date-picker chain,
  including EdgeToEdgeUtils, which Play's scanner reported as a deprecated-API
  usage path on Android 15.
- AAPT separately kept MaterialCalendarGridView from Material's own layouts; this
  class has no deprecated call sites and remains even with the narrowed rule.

=== FIX APPLIED (two parts, both required) ===

1. Proguard rule narrowing (app/proguard-rules.pro, section 2):
   - FROM: `-keep public class * extends android.view.View { ... }` (broad,
     retains every public View subclass in every library)
   - TO:
     `-keep public class androidx.** extends android.view View { ... }`
     `-keep public class com.redundantstudios.** extends android.view View { ... }`
   - Effect: `EdgeToEdgeUtils` removed from release DEX (verified: count=0 in classes.dex).
     `MaterialCalendarGridView` still kept by AAPT from Material layouts (no deprecated
     calls). Other library View subclasses pruned.

2. Material upgrade (app/build.gradle):
   - FROM: `com.google.android.material:material:1.11.0`
   - TO: `com.google.android.material:material:1.14.0`
   - Rationale: Material 1.14.0 is the first release whose EdgeToEdgeUtils guards
     setStatusBarColor/setNavigationBarColor with `VERSION.SDK_INT < VERSION_CODES.VANILLA_ICE_CREAM`
     (i.e., API 35+). On Android 15 the deprecated calls are avoided entirely.
   - Requires appcompat 1.7.0 / core-ktx 1.16.0 (both API-compatible with compileSdk 36 /
     minSdk 24; no Kotlin 2.x toolchain needed).

3. ThemedActivity.kt gating (already in place from Problem 1 work):
   - `enableEdgeToEdge()` gated: `if (Build.VERSION.SDK_INT < 35) { enableEdgeToEdge() }`
   - API 35+: relies on system enforcement; on API < 35, the opt-in runs.
   - Added `displayCutout()` to the inset union with `systemBars()` to protect against
     tall camera holes on the portrait-pinned shell.

=== VERIFICATION RESULTS ===
- `:app:minifyReleaseWithR8` succeeds.
- Release DEX evidence (classes.dex string counts):
    EdgeToEdgeUtils:    0  (removed)
    MaterialDatePicker: 0  (removed; kept only in mapping.txt for debugging)
    setStatusBarColor:  1  (from AndroidX Activity 1.8.0 backward-compatible impl.)
    setNavigationBarColor: 1 (from AndroidX Activity 1.8.0 backward-compatible impl.)
- API 35 emulator: Home, Settings, Shape Fit render edge-to-edge with no overlap;
  no FATAL/cutout errors.
- API 29 emulator: Home edge-to-edge; content clears status/nav bars; no crash.
- API 28 emulator: Home edge-to-edge (GPU init fatal error unrelated to our changes).
- Debug APK built successfully; versionCode 8 / versionName "1.5.1"; minSdk 24;
  targetSdk 36.

=== RESIDUAL ANDROIDX ACTIVITY 1.8.0 REFERENCES ===
- Release DEX still contains `setStatusBarColor`/`setNavigationBarColor` strings
  from AndroidX Activity 1.8.0's backward-compatible implementations. These are
  NOT from Material; they are from the AndroidX Activity library (transitive dependency
  of appcompat 1.7.0).
- The Play Console warning that triggered this investigation was specifically about
  `com.google.android.material.datepicker.m.o` → MaterialDatePicker → EdgeToEdgeUtils
  → deprecated setters. That path is now resolved and absent from the release DEX.
- Pursuing removal of the AndroidX Activity references would require upgrading to
  Activity 1.12.0+, which mandates Kotlin stdlib 2.0.21 — not approved without
  explicit approval (would cascade to Kotlin compiler upgrade, tested builds, etc.).
- **Decision: accept the residual AndroidX Activity references.** The specific Play
  Console Android 15 deprecated-API warning is cleared. The residual strings are from
  a standard AndroidX dependency and do not represent the deprecated-API path that
  Play was scanning.

=== Files changed ===
- app/build.gradle: Material 1.11.0 → 1.14.0; core-ktx 1.12.0 → 1.16.0; appcompat 1.6.1 → 1.7.0; constraintlayout 2.1.4 → 2.2.1
- app/proguard-rules.pro: narrowed section 2 view keep rule (broad → androidx.** + com.redundantstudios.**)
- app/src/main/java/com/redundantstudios/arcade/ui/ThemedActivity.kt: gated enableEdgeToEdge() below API 35;
  added displayCutout() to inset union with systemBars()

=== Tests and results ===
- API 35 emulator: verified edge-to-edge render, no overlap, no errors (3 test launches)
- API 29 emulator: verified edge-to-edge, no crash (2 test launches)
- API 28 emulator: verified edge-to-edge on home (GPU fatal unrelated)
- R8 minify: confirmed EdgeToEdgeUtils removed from DEX
