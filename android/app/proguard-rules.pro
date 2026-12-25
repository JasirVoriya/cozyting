# JNI：Rust 侧按 Java_com_cozyting_app_NativeBridge_<方法名> 导出，类名和 native 方法名都不能被混淆/删除
-keep class com.cozyting.app.NativeBridge { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
# app_process 调试入口（adb shell app_process ... com.cozyting.app.DevMain）
-keep class com.cozyting.app.DevMain { public static void main(java.lang.String[]); }
# 内置无线调试 / Root app_process 音频采集 Helper 入口（uid=2000 / uid=0）
-keep class com.cozyting.app.capture.shell.ShellAudioHelperMain { public static void main(java.lang.String[]); }
-keep class com.cozyting.app.capture.shell.ShizukuShellHelperService { *; }
-keep interface com.cozyting.app.capture.shell.IShellHelperService { *; }
-keep class com.cozyting.app.capture.shell.IShellHelperService$** { *; }
# Shizuku API v13 Provider / Binder / AIDL 通道（防止 R8 在 release 包中裁剪或混淆）
-keep class rikka.shizuku.ShizukuProvider { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class com.cozyting.app.capture.shell.AudioPolicyReflector { *; }
-keep class com.cozyting.app.capture.shell.ShellAudioFocusPolicyBridge { *; }
-dontwarn android.media.AudioFocusInfo
-dontwarn android.media.audiopolicy.AudioPolicy
-dontwarn android.media.audiopolicy.AudioPolicy$AudioPolicyFocusListener
