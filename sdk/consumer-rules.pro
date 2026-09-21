# kotlinx.serialization keeps its generated serializers reachable via reflection-free codegen,
# but the R8 rules below are still recommended by the library for consumers that enable minification.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class com.miamore.sdk.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class com.miamore.sdk.** {
    *** Companion;
}
-keep,includedescriptorclasses class com.miamore.sdk.**$$serializer { *; }
