# Keep JNI native methods resolved by libhextinyasr.so and libhexblood.so.
-keep class ly.anoma.hex.speech.TinyAsrNative {
    native <methods>;
}
-keep class ly.anoma.hex.speech.BloodCoreNative {
    native <methods>;
}

# Keep Android manifest components.
-keep class ly.anoma.hex.MainActivity { *; }
-keep class ly.anoma.hex.keyboard.HexKeyboard { *; }
-keep class ly.anoma.hex.speech.DictationForegroundService { *; }
-keep class ly.anoma.hex.QuickDictationTile { *; }
-keep class ly.anoma.hex.QuickDictationActivity { *; }
-keep class ly.anoma.hex.SpeechRequestActivity { *; }
-keep class ly.anoma.hex.HexRecognitionService { *; }
-keep class ly.anoma.hex.words.WordsActivity { *; }

# Preserve Kotlin metadata & annotations needed by Compose/Emoji2 reflection if any.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Drop diagnostic calls from managed release code, including dependencies.
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int) return false;
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static int println(...);
}
