-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile
-keep class com.example.momento.**.dto.** { *; }
-keep class com.example.momento.core.network.ApiResponse { *; }
-keep class com.example.momento.core.network.ApiError { *; }
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }

# Strip verbose/debug/info Logcat calls from release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
