# Keep all protocol & serialization data models, enums, and generated $$serializer classes
-keepattributes *Annotation*, InnerClasses, Signature
-keep class com.fastdrop.transfer.protocol.** { *; }
-keepclassmembers class com.fastdrop.transfer.protocol.** { *; }

# kotlinx.serialization standard keep rules
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fastdrop.transfer.**$$serializer { *; }
-keepclassmembers class com.fastdrop.transfer.** {
    *** Companion;
}
-keepclasseswithmembers class com.fastdrop.transfer.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep Android Service / Application / Activity entry points
-keep class com.fastdrop.transfer.FastDropApp { *; }
-keep class com.fastdrop.transfer.MainActivity { *; }
-keep class com.fastdrop.transfer.platform.TransferForegroundService { *; }

# ML Kit discovers registrars by manifest name and calls getDeclaredConstructor().
# Keeping only the class name lets R8 full mode discard the no-arg constructor.
-keep class com.google.mlkit.** implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
