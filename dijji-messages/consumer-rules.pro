# Dijji in-app messages — consumer ProGuard rules.
#
# WHY THIS FILE HAS TO EXIST
#
# dijji-core deliberately has no compile-time dependency on dijji-messages, so
# that apps which don't show in-app messages don't pull Material Components in.
# The link between them is made at runtime, by name:
#
#     Class.forName("com.dijji.messages.MessageHost")
#         .getField("INSTANCE")
#         .methods.firstOrNull { it.name == "show" && it.parameterCount == 4 }
#
# R8 cannot see a reference that only exists inside a string literal. With
# minifyEnabled true and no keep rule, MessageHost is unreachable code: it gets
# renamed or removed outright. At runtime Class.forName then throws
# ClassNotFoundException, InAppHandler catches it and logs
# "dijji-messages not installed — in-app message skipped", and in-app messages
# silently stop working.
#
# Silently is the dangerous part. The app does not crash, nothing is logged at
# error level, events still flow, and the dashboard still reports the message
# as delivered — because the server marks delivery when the inbox is READ, not
# when the message is shown. Debug builds are unaffected (no minification), so
# this only ever appears in release.
#
# Keep the entry points, their reflected members, and the renderers they
# dispatch to.

-keep class com.dijji.messages.MessageHost {
    public static final com.dijji.messages.MessageHost INSTANCE;
    public *;
}
-keep class com.dijji.messages.SurveyView {
    public static final com.dijji.messages.SurveyView INSTANCE;
    public *;
}

# The callback type dijji-core hands in via the generated setOnSurveyPost
# setter. Keep the functional interface so the signature still matches.
-keep class com.dijji.messages.SurveyPostCallback { *; }
