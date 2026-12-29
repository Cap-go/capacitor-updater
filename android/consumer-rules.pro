# Consumer ProGuard / R8 rules: merged into apps that depend on this library (Capacitor 9 enables release minify by default).

# The Rust core (JNI) binds its native methods by name and calls the host
# callbacks by name and signature. R8 cannot see those references.
-keepclasseswithmembernames,includedescriptorclasses class ee.forgr.capacitor_updater.CapgoCoreNative {
    native <methods>;
}
-keep class ee.forgr.capacitor_updater.CapgoEngineHost { *; }
-keep class * extends ee.forgr.capacitor_updater.CapgoEngineHost { *; }
-keep class ee.forgr.capacitor_updater.CapgoHttpTransport { *; }
-keep class ee.forgr.capacitor_updater.CapgoHttpTransport$* { *; }

# Capacitor reflects plugin classes and @PluginMethod entries; keep this plugin and its methods.
-keep @com.getcapacitor.annotation.CapacitorPlugin class ee.forgr.capacitor_updater.CapacitorUpdaterPlugin { *; }
-keepclassmembers class ee.forgr.capacitor_updater.CapacitorUpdaterPlugin {
    @com.getcapacitor.PluginMethod <methods>;
}

# WorkManager stores worker class names by string and constructs them via reflection.
-keep class ee.forgr.capacitor_updater.CapgoDownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class ee.forgr.capacitor_updater.HeadlessUpdateWorker {
    <init>(android.content.Context, androidx.work.WorkerParameters);
}

# WorkManager (via Room) builds WorkDatabase_Impl reflectively; Room's own rule keeps the class but not its no-arg constructor under R8 full mode.
-keep class * extends androidx.room.RoomDatabase { <init>(); }

# Used by Capacitor and androidx APIs that read annotations and generic types at runtime.
-keepattributes *Annotation*, Signature
