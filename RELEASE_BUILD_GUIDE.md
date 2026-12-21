# GameBox Release Bundle Guide

How to build, sign and verify the Google Play upload bundle for GameBox
(`com.redundantstudios.arcade`). Follow this exactly; the signing key is the
difference between an upload Play accepts and one it rejects.

---

## 1. Signing key (canonical)

| Item | Value |
|---|---|
| Upload key | **OLD key, created 2026-09-26** |
| Keystore | `release-key.jks` in the repo root (gitignored) |
| Alias | `redstudios` |
| Keystore file SHA-256 | `AEE53E92C1C753FCD42CB9CC2222CF19DFC16A6B7B0AFEF4A7D43D77E559C4E6` |
| Certificate SHA-256 | `0A:24:BA:F6:27:0E:DA:20:5B:F1:03:7A:03:FA:24:E5:27:2A:70:3B:ED:FB:7B:91:76:2B:D1:29:71:8A:6B:4D` |
| Certificate SHA-1 | `0C:4C:21:F3:08:F9:48:DA:54:1C:DE:1D:C7:51:32:D9:96:39:41:EA` |
| Credentials | `keystore.properties` in the repo root (gitignored) |

**Do not use the 2026-12-04 key.** That key (file SHA-256
`6393B38C…8F44`, cert SHA-256 `AB:6E:0D:1A:…:C1:82`) is not registered as the
Play upload key. Uploading a build signed with it produces a certificate
mismatch.

Offline backups on the build machine:

```
C:\Users\sivaram\Desktop\GameBox-keys-backup\release-key-OLD-2026-09-26.jks
C:\Users\sivaram\Desktop\GameBox-keys-backup\release-key-NEW-2026-12-04.jks
```

Keep the OLD keystore and `keystore.properties` private. They are gitignored:
never commit them, never paste their contents or passwords into chat.

---

## 2. Prerequisites

- JDK 17 (this machine: Unity OpenJDK 17 at
  `C:\Program Files\Unity\Hub\Editor\6000.3.17f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK`).
- Gradle wrapper pinned to 9.6.1 (included in the repo).
- `release-key.jks` (OLD key) at the repo root.
- `keystore.properties` at the repo root containing `storePassword`,
  `keyAlias=redstudios`, `keyPassword`.
- AGP 9.5.3 / built-in Kotlin — already configured in `app/build.gradle`.

---

## 3. Build

From the repo root:

```bat
set JAVA_HOME=C:\Program Files\Unity\Hub\Editor\6000.3.17f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK
gradlew.bat clean :app:bundleRelease
```

Output:

```
app\build\outputs\bundle\release\app-release.aab
```

`clean` is recommended when the signing key or `keystore.properties` changed, so
the bundle is definitely re-signed.

---

## 4. Verify before upload

### 4.1 Signer certificate must be the OLD key

```powershell
$aab = 'app\build\outputs\bundle\release\app-release.aab'
$tmp = "$env:TEMP\aab_cert"; New-Item -ItemType Directory -Force $tmp | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $aab))
$e = $z.Entries | Where-Object { $_.FullName -match '^META-INF/.*\.RSA$' } | Select-Object -First 1
[System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, "$tmp\upload.RSA", $true)
$z.Dispose()
keytool -printcert -file "$tmp\upload.RSA"
```

Expected certificate SHA-256:
`0A:24:BA:F6:27:0E:DA:20:5B:F1:03:7A:03:FA:24:E5:27:2A:70:3B:ED:FB:7B:91:76:2B:D1:29:71:8A:6B:4D`

If it shows `AB:6E:0D:…`, the wrong keystore was used — stop.

### 4.2 Version and contents

```powershell
# versionCode / versionName / minSdk / targetSdk
Select-String -Path app\build\intermediates\merged_manifests\release\**\AndroidManifest.xml `
  -Pattern 'versionCode=|versionName=|minSdkVersion|targetSdkVersion'
```

Confirm:
- 37 `tile_*` drawables are inside the AAB.
- `res/raw/notif_chime.ogg` is inside the AAB.
- `jarsigner -verify app\build\outputs\bundle\release\app-release.aab` prints
  `jar verified`. (The self-signed warning is expected for an Android upload key.)

### 4.3 R8 sanity

`app\build\outputs\mapping\release\usage.txt` must **not** list
`androidx.work.impl.WorkDatabase_Impl` (its constructor is kept by
`proguard-rules.pro`). `resources.txt` should show `tile_*` and `notif_chime` as
`reachable from keep xml file` (`res/raw/keep.xml`).

---

## 5. Upload to Play

1. Play Console → your app → Testing → Closed testing (or Production).
2. Create a new release and upload `app-release.aab`.
3. **versionCode must be strictly higher than every code already uploaded.**
   - Current build is `versionCode 17` / `versionName 1.5.10`.
   - If that code was already uploaded, bump `versionCode` (and `versionName`)
     in `app/build.gradle`, rebuild, and re-verify. Play rejects reused codes.
4. **Set "In-app update priority" to 5 (compulsory update gate).**
   Required for the v17 / 1.5.10 Production release.
   This value is NOT set in the app. `AppUpdateInfo.updatePriority()` only
   reads what Play was told when the release was rolled out:

   - Play Console: create/edit the release → **In-app update priority = 5**.
   - Play Developer API: `"inAppUpdatePriority": 5` inside
     `Edits.tracks.releases` for that versionCode.

   `UpdateGate.MANDATORY_PRIORITY = 4`, so any release at 4 or 5 closes the
   gate: the app shows the "Update Required" screen with no dismiss/skip and
   only lets the player into the in-app update flow (or the Play listing).
   Play aggregates priority across **every version code between the installed
   one and the latest**, so a priority-5 code 15 blocks v9 (1.5.2) and every
   older build — release notes for 15 are irrelevant to that decision.

   Two hard constraints:
   - It can only be set when rolling out the release; it **cannot be edited
     afterwards**. If a release was already rolled out without it, ship a new
     `versionCode` with priority 5 instead of trying to fix the old one.
   - Set it on the **production** (or whichever) track the players are on —
     priority from a track the player is not eligible for is not served to them.
5. Add the release notes (max 500 characters per language).
6. Roll out to the test track, then confirm Play's edge-to-edge / R8 warnings
   clear after the re-scan.

---

## 6. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `keystore password was incorrect` | `keystore.properties` does not match the keystore. Use the OLD key's credentials. Do not guess. |
| Play rejects with certificate mismatch | Build was signed with the 2026-12-04 key. Replace `release-key.jks` with the OLD key and rebuild. |
| App crashes at startup with `Failed to create an instance of class androidx.work.impl.WorkDatabase_Impl` | `-keep class * extends androidx.room.RoomDatabase { *; }` is missing from `proguard-rules.pro`. |
| Tiles blank / notification silent in release | `app/src/main/res/raw/keep.xml` is missing or not keeping `@drawable/tile_*` / `@raw/notif_chime`. |
| `versionCode already used` | Increment `versionCode` in `app/build.gradle`, rebuild. |
| Mandatory "Update Required" screen did not appear on a Play-installed phone | Read `adb logcat -s UpdateGate:D AppUpdate:D`. `decision: CLEAR (installer is not com.android.vending ...)` means the test install was sideloaded/debug — in-app updates only exist for Play installs. `priority=0..3` means the release went out without **In-app update priority = 5** (it cannot be edited after rollout; upload the next versionCode with 5). `Play query failed` / `status=Failed` means Play Store was unreachable or the account is not on the track. |
| "The update is finished" dialog appeared instead of the mandatory gate | That is `UpdateCoordinator`'s post-upgrade notice (shown once after any versionCode change), not the gate. The gate is `activity_update_gate` ("Update Required", no dismiss). |

---

## 7. History

| Date | Version | Note | AAB SHA-256 |
|---|---|---|---|
| 2026-12-06 | 8 / 1.5.1 | AGP 9.5.3 / Gradle 9.6.1 / built-in Kotlin, optimized resource shrinking, signed with OLD key | `A213EA5886E09636CE9278CEDD322F1131F3083FF4140D5DA87558E3D767A5DD` |
