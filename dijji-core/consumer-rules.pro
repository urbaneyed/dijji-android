# Dijji SDK — consumer ProGuard rules. Applied automatically when the host
# app enables minification, so Kaabil devs don't have to copy anything.

# Keep public API (devs call these by name)
-keep class com.dijji.sdk.Dijji { *; }
-keep class com.dijji.sdk.DijjiConfig { *; }
-keep class com.dijji.sdk.DijjiInstaller { *; }

# Moshi + Kotlin reflection for JSON serialization
-keep class kotlin.Metadata { *; }
-keepclassmembers class ** {
    @com.squareup.moshi.FromJson <methods>;
    @com.squareup.moshi.ToJson <methods>;
}
-keepclasseswithmembers class * {
    @com.squareup.moshi.JsonClass <init>(...);
}

# OkHttp — its reflection is benign but R8 warns without this
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ── Reflection bridge to dijji-messages ──────────────────────────────────
#
# dijji-core loads the in-app renderer by name so apps that don't need it
# don't pay for Material Components:
#
#     Class.forName("com.dijji.messages.MessageHost")
#
# dijji-messages ships its own consumer rules to keep that class, but an app
# may vendor the AARs locally (implementation files('libs/*.aar')) instead of
# resolving them from a repository. Keep a rule here too so core's own
# reflection is safe regardless of how messages was added -- it is a no-op
# when dijji-messages isn't on the classpath.
-keep class com.dijji.messages.MessageHost { *; }
-keep class com.dijji.messages.SurveyView { *; }
-dontnote com.dijji.messages.**
