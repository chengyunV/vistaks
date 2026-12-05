# Keep the JS bridge methods reachable from the page (window.VistaksTvHost.*), the diagnostic log's
# diagnosticEnvironment() / diagnosticsSince(seq) included (ADR-0105).
-keepclassmembers class com.vistaks.tv.MainActivity$TvHostBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
# The diagnostic log's stack frames (ADR-0105 §D): keep the .kt file names and the line tables, so an exported
# frame reads `NativePlayerHost.kt:1234 N.a` (class and method names stay obfuscated; retrace them with the
# release's mapping.txt) instead of a frame with no file that the sanitizer would drop.
-keepattributes SourceFile,LineNumberTable
# The self-update's bridge (window.VistaksTvUpdate; sideload flavor only, inert in play).
-keepclassmembers class com.vistaks.tv.update.SelfUpdateHost$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}

# --- sideload flavor: native player (ADR-0100) -------------------------------------------------
# Rules for NewPipeExtractor (its README) and Rhino / Rhino Engine, the JS engine that runs
# YouTube's signature code (as in NewPipe's own app/proguard-rules.pro). The play flavor has none
# of these classes; the rules are inert there.
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-keep class org.mozilla.javascript.* { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.javascript.engine.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.JavaToJSONConverters
-dontwarn org.mozilla.javascript.tools.**
-keep class javax.script.** { *; }
-dontwarn javax.script.**
-keep class jdk.dynalink.** { *; }
-dontwarn jdk.dynalink.**
# protobuf-javalite (the extractor's YouTube requests) reads its fields reflectively.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
