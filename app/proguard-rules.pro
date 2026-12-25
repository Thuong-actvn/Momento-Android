-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

# MASVS-RESILIENCE-3 / size: the app no longer keeps whole packages by name. kotlinx.serialization
# and Retrofit ship their own consumer rules, so @Serializable DTOs and API interfaces can be
# renamed and shrunk like any other class (nothing in the app looks classes up by name).
-repackageclasses ''
-allowaccessmodification

-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }

# MASVS-STORAGE-2: strip every Logcat call from release builds, including warnings and errors,
# whose messages and stack traces described internal flows (camera, FCM token, uploads).
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static java.lang.String getStackTraceString(java.lang.Throwable);
}
