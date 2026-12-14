-dontwarn io.github.libxposed.annotation.**
-dontwarn androidx.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep class dev.zyphernc.module.ModuleEntry {
    <init>();
    public void onNativeLog(int, java.lang.String);
    native <methods>;
}
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
