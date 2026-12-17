# ShoFast Android R8 / ProGuard Rules

# Keep annotations, generic signatures, and inner classes needed by Kotlinx Serialization, Room, and Hilt
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# Kotlinx Serialization (API DTOs, Local Caches such as PairedDeviceSummary, and any future @Serializable models)
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.shofast.app.**$$serializer { *; }
-keepclassmembers class com.shofast.app.data.remote.dto.** {
    *** Companion;
}
-keepclasseswithmembers class com.shofast.app.data.remote.dto.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class com.shofast.app.data.local.** {
    *** Companion;
}
-keepclasseswithmembers class com.shofast.app.data.local.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.shofast.app.data.local.PairedDeviceSummary { *; }
-keep @kotlinx.serialization.Serializable class com.shofast.app.** { *; }

# Room Database (Entities, DAOs, TypeConverters, generated _Impl classes)
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class com.shofast.app.data.local.** { *; }
-keep @androidx.room.Dao interface com.shofast.app.data.local.** { *; }
-keep class com.shofast.app.data.local.RoomConverters { *; }
-dontwarn androidx.room.paging.**

# WorkManager & HiltWorker
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters, ...);
}
-keep class com.shofast.app.data.worker.VideoPreDownloadWorker { *; }

# Android Components (AccessibilityService, ForegroundService, Receivers, WakeActivity)
-keep class com.shofast.app.service.** { *; }
-keep class com.shofast.app.ui.wake.WakeActivity { *; }

# Ktor / OkHttp / Coroutines
-dontwarn io.ktor.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlin.jvm.internal.**

# Media3 ExoPlayer & Coil
-dontwarn androidx.media3.**
-dontwarn coil.**

# Google Tink (Android Keystore AEAD encryption)
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
