AGP 9 Migration Record - GameBox 1.5.1
=====================================

STATUS: IMPLEMENTED AND VERIFIED (not uploaded / not published)

Final toolchain
---------------
- AGP:        9.5.3  (latest stable; AGP 9.5 supports max API 37)
- Gradle:     9.6.1  (pinned by the new wrapper; AGP 9.5 minimum is 9.6.0)
- JDK:        17 (Unity OpenJDK 17.0.18; AGP 9.5 minimum is 17)
- Kotlin:     built-in Kotlin, KGP 2.2.10 (AGP 9 default/minimum)
- compileSdk: 36, targetSdk 36, minSdk 24 (unchanged)
- Build Tools: 36.0.0 (unchanged)

Why AGP 9
---------
Play's "Improve your app's memory and performance with R8 optimisation"
recommendation is satisfied by AGP 9's new defaults:
- android.r8.optimizedResourceShrinking = true
- android.r8.strictFullModeForKeepRules = true
Both are set explicitly in gradle.properties so behaviour cannot drift.

Files changed
-------------
- build.gradle
    AGP 8.7.3 -> 9.5.3; removed the standalone kotlin-gradle-plugin classpath
    (AGP 9 ships built-in Kotlin).
- app/build.gradle
    Removed `org.jetbrains.kotlin.android` (conflicts with built-in Kotlin).
    Replaced `kotlinOptions { jvmTarget = '1.8' }` with
    `kotlin { compilerOptions { jvmTarget = JVM_1_8 } }`.
    Modernised Groovy property assignments (`namespace =`, `compileSdk =`,
    `minifyEnabled =`, `shrinkResources =`, `signingConfig =`, etc.) to clear
    Gradle 9's Groovy space-assignment deprecations (removed in Gradle 10).
    Signing config and all keystore handling are unchanged.
- gradle.properties
    Removed `android.enableJetifier` (all dependencies are AndroidX).
    Added explicit `android.r8.optimizedResourceShrinking=true` and
    `android.r8.strictFullModeForKeepRules=true`.
- app/proguard-rules.pro
    Added explicit `{ <init>(); }` bodies to the four manifest component
    base-class keeps.
    Added `-keep class * extends androidx.room.RoomDatabase { *; }`
    (see the runtime failure below).
- app/src/main/res/raw/keep.xml  (new)
    `tools:keep="@drawable/tile_*,@raw/notif_chime"` so the 37 game tiles
    (loaded by computed name in GameAdapter) and the notification chime
    (loaded by computed name in NotificationChannels) survive optimized
    resource shrinking.
- gradle/wrapper/*, gradlew, gradlew.bat  (new)
    Wrapper pinned to Gradle 9.6.1.
- BUILD.bat, BUNDLE.bat, build_install.bat
    Use the project wrapper instead of hard-coded Gradle 8.11.1 paths.
    JDK selection still prefers a valid caller-set JAVA_HOME.

Runtime failure found and fixed during verification
---------------------------------------------------
First AGP 9 release build crashed at process start on API 29 and API 35:

  java.lang.RuntimeException: Failed to create an instance of class
    androidx.work.impl.WorkDatabase_Impl
  ... androidx.work.WorkManagerInitializer

Cause: Room 2.5.0 (via WorkManager 2.9.0) ships a BARE consumer rule
`-keep class * extends androidx.room.RoomDatabase`. Under AGP 9 strict full
mode that no longer keeps the generated `*_Impl` no-arg constructor, which
Room invokes reflectively. R8's usage.txt confirmed `<init>()` was removed.
Fix: the explicit Room subclass keep rule above. After the fix, WorkManager
initialises and both emulators launch normally.

Verification performed
----------------------
Build:
- `:app:assembleDebug`                 PASS
- `:app:assembleRelease`               PASS
- `:app:bundleRelease`                 PASS
- No Gradle deprecation warnings remain (`--warning-mode all` clean).

Release AAB (21.08 MB):
- 37/37 `tile_*` drawables present.
- `res/raw/notif_chime.ogg` present.
- resources.txt confirms tiles/chime are "reachable from keep xml file".
- AAB is signed (META-INF REDSTUDI .RSA/.SF).
- versionCode 8 / versionName 1.5.1 / minSdk 24 / targetSdk 36 intact.
- WorkDatabase components no longer listed as removed in usage.txt.

Runtime (release APK, R8 + optimized resource shrinking):
- API 35 (Android 15): Home, 3-player list with tile art, SheepDog Trials
  WebView game + settings bridge button -- PASS, no fatal exception.
- API 29 (Android 10): Home, 1-player list with tile art, Shape Fit WebView
  game -- PASS, no fatal exception, WorkManager initialises.
- API 29 layout comparison: the same Shape Fit page renders narrow on the
  API 29/WebView 74 emulator with the PRE-AGP-9 release build too. This is a
  pre-existing emulator/old-WebView artifact, not an AGP 9 regression.

Not verified / still needed
---------------------------
- On-device ad (AdMob) and UMP consent smoke test.
- Notification sound at runtime (resource presence is verified).
- In-app update flow.
- Real-device testing on Android 9/10/13+ and a phone with a display cutout.
- Play Console re-scan can only confirm the R8 recommendation after the new
  AAB is uploaded to a test track.
- Release size/memory comparison against the 1.5.1 AGP 8 build on real
  hardware (emulator numbers are not representative).

Security
--------
No signing keys or passwords were printed, moved into the repo, or changed.
`keystore.properties` and `release-key.jks` remain gitignored.
