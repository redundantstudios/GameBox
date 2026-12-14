# =====================================================================
#  REDUNDANT ARCADE - release shrinker rules
# =====================================================================
#  R8 (minifyEnabled) strips unused classes/methods. Three things in this
#  app are invisible to the shrinker and would break if it touched them:
#
#   1. NativeBridge - every @JavascriptInterface method is called from
#      JavaScript by name. R8 cannot see those callers, so it happily
#      renames or deletes them and the games silently stop working.
#   2. ChunkyCardView - instantiated by name from activity_main.xml and
#      item_game_tile.xml, never from Kotlin source.
#   3. Activities - referenced from the manifest / intent filters only.
#
#  Every one of those fails at RUNTIME only, on a release build, with no
#  build-time error. If the shell looks fine but a game goes quiet after
#  enabling minification, this file is the first place to look.
# =====================================================================

# ---- 1. the WebView -> Kotlin bridge -----------------------------------
# The class must keep its name (JS calls window.NativeBridge) and every
# @JavascriptInterface method must keep ITS name and signature.
-keepclassmembers class com.redundantstudios.arcade.bridge.NativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.redundantstudios.arcade.bridge.NativeBridge { *; }
# The handler singleton is read from several activities.
-keep class com.redundantstudios.arcade.bridge.NativeBridgeContext { *; }

# ---- 2. views inflated from XML ---------------------------------------
# Narrowed from the former broad `-keep public class * extends android.view.View`
# to what inflation actually needs: a constructor reachable from XML. Views that
# Material inflates from its own layouts are already covered by the AAPT rules
# generated from those layouts, so they do not need an app keep rule.
-keep public class androidx.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep public class com.redundantstudios.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep public class com.redundantstudios.arcade.ui.** { *; }

# ---- 3. manifest-referenced components --------------------------------
# AGP 9 enables android.r8.strictFullModeForKeepRules by default, so
# `-keep class A` no longer implies keeping A's default constructor. Spell the
# no-arg constructor out for the manifest-instantiated base classes as well as
# the AAPT-generated rules above.
-keep public class * extends android.app.Activity {
    public <init>();
}
-keep public class * extends android.app.Application {
    public <init>();
}
-keep public class * extends android.app.Service {
    public <init>();
}
-keep public class * extends android.content.BroadcastReceiver {
    public <init>();
}

# ---- Room / WorkManager generated databases ---------------------------
# Room locates its generated implementation by reflection and instantiates it
# with Class.newInstance(). Room 2.5.0 (pulled in by WorkManager 2.9.0) ships
# a BARE `-keep class * extends androidx.room.RoomDatabase` consumer rule.
# Under AGP 9 strict full mode that no longer implies keeping the generated
# *_Impl no-arg constructor, so WorkManager crashes at process start:
#   "Failed to create an instance of class androidx.work.impl.WorkDatabase_Impl"
# (InstantiationException). Keep the generated database classes whole.
-keep class * extends androidx.room.RoomDatabase { *; }

# ---- WorkManager input mergers ---------------------------------------
# WorkManager stores the merger's class name in its database and rebuilds it
# reflectively:
#   Class.forName(name).getDeclaredConstructor().newInstance()
# The default merger is androidx.work.OverwritingInputMerger, which nothing in
# our source references directly, so strict full mode stripped its constructor
# (and all of its methods). On a release device every upload then died with:
#   E/WM-InputMerger: Trouble instantiating androidx.work.OverwritingInputMerger
#   java.lang.NoSuchMethodException: ...OverwritingInputMerger.<init> []
#   E/WM-WorkerWrapper: Could not create Input Merger ...
# and the outbox was never drained, even once App Check was working.
-keepnames class * extends androidx.work.InputMerger
-keep class * extends androidx.work.InputMerger {
    public <init>();
}

# Workers are rebuilt the same way, from the name stored in the database.
-keepnames class * extends androidx.work.ListenableWorker
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# ---- WebView glue ----------------------------------------------------
# Games run in a WebView and are the app's real content; do not let the
# shrinker rewrite the bridge object or strip settings plumbing.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# ---- Parcelable (used by WorkManager + ads) ----
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# ---- Google Play Services / AdMob / UMP --------------------------------
# These are already covered by their own consumer rules, but keeping the
# annotations avoids a strip of the ad callback interfaces the shell
# implements by name.
#
# Only the `class` selector is needed: in R8 `class` matches interfaces as
# well, so the former duplicate `-keep interface com.google.android.gms.ads.**`
# rule was redundant (verified: it retained 0 additional types in the 1.5.7
# mapping).
-keep class com.google.android.gms.ads.** { *; }
-dontwarn com.google.android.gms.**

# ---- Firebase components (Auth + App Check) ----------------------------
# Firebase discovers every ComponentRegistrar by name from the merged
# manifest's component metadata and instantiates it reflectively:
#   Class.forName(name).getDeclaredConstructor().newInstance()
# AGP 9 enables android.r8.strictFullModeForKeepRules, so `-keep class X`
# does NOT keep X's no-arg constructor. In the 1.5.2 release R8 deleted the
# constructors of all four App Check registrars, Firebase logged
#   "Could not instantiate ...FirebaseAppCheckPlayIntegrityRegistrar"
#   "Caused by: NoSuchMethodException: <init> []"
# and AnalyticsBackend.initAppCheck() failed with "App Check not installed".
# No token could ever be minted, so every ingest returned 401 locally and no
# release installation could reach the backend. The classes are also looked
# up by name, so keep the names too.
-keepnames class * implements com.google.firebase.components.ComponentRegistrar
-keepclassmembers class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
-keep class com.google.firebase.components.** { *; }
-keep class com.google.firebase.appcheck.** { *; }

# ---- diagnostics ------------------------------------------------------
# Keep line numbers so a Play Console crash report maps back to source,
# but hide the original file name (standard release recipe).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile