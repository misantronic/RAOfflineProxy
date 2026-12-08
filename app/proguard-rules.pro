# RAOfflineProxy

-keepattributes *Annotation*
-keep class com.raofflineproxy.data.** { *; }

# Started by name through app_process (AdbFileCommand.StartHelper).
-keep class com.raofflineproxy.adb.AdbHelperMain {
    public static void main(java.lang.String[]);
}

# RomDataSource methods are looked up by name from JNI (rchash_jni.cpp).
# Without these rules R8 renames them, causing GetMethodID to fail.
-keep interface com.raofflineproxy.proxy.hash.RomDataSource {
    public abstract long getLength();
    public abstract int read(long, byte[], int);
}
-keepclassmembers class * implements com.raofflineproxy.proxy.hash.RomDataSource {
    public long getLength();
    public int read(long, byte[], int);
}

-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn org.bouncycastle.**
