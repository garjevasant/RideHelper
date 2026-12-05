# Repackage and aggressively obfuscate app classes
-repackageclasses 'o'
-allowaccessmodification
-optimizationpasses 3
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod

# Keep android.util.Log enabled permanently for live ADB diagnostics
# -assumenosideeffects class android.util.Log {
#     public static boolean isLoggable(java.lang.String, int);
#     public static int v(...);
#     public static int d(...);
#     public static int i(...);
#     public static int w(...);
# }

# Keep Manifest-registered components & custom views
-keep public class com.core.helper.** { *; }
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Application
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.service.notification.NotificationListenerService
-keep class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Keep Wireless ADB & TapDaemon helper stack intact under R8 (package com.vasant.cab)
-keep class com.vasant.cab.TapDaemon { *; }
-keep class com.vasant.cab.TapDaemon$* { *; }
-keep class com.vasant.cab.AdbConnection { *; }
-keep class com.vasant.cab.AdbConnection$* { *; }
-keep class com.vasant.cab.AdbPairing { *; }
-keep class com.vasant.cab.AdbKeys { *; }
-keep class com.vasant.cab.Spake2 { *; }
-keep class com.vasant.cab.Ed25519 { *; }
-keep class com.vasant.cab.Helper { *; }
-keep class com.vasant.cab.HelperTap { *; }
-keep class com.vasant.cab.HelperProto { *; }
-keep class com.vasant.cab.SysSettings { *; }
-keep class com.vasant.cab.HelperService { *; }
-keep class com.vasant.cab.HelperReceiver { *; }

# Keep ViewBinding classes
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static * inflate(...);
    public static * bind(...);
}

# Keep Firebase & Google Sign-In
-keep class com.google.firebase.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
