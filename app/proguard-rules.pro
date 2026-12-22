# Called by name from native code.
-keep class org.futo.inputmethod.latin.xlm.correction.** { *; }
-keep class org.pytorch.executorch.** { *; }
-keep class com.facebook.jni.** { *; }
-keep class com.facebook.soloader.** { *; }
-dontwarn com.facebook.**
-dontwarn org.pytorch.**
-keepclasseswithmembernames class * { native <methods>; }
-keepattributes SourceFile,LineNumberTable
