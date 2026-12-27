# Keep all native method declarations — names must match the JNI symbols
# in libsime_jni.so. JNI also calls back into Java to construct DecodeResult
# objects, so that constructor must be retained with its exact JVM signature.
-keep class com.shiyu.sime.ime.engine.DecodeResult {
    public <init>(java.lang.String, java.lang.String, int, int[], float, int, float);
}
-keepclasseswithmembers class * {
    native <methods>;
}

# Honor explicit @Keep annotations if any are added later.
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Manifest-declared components (Service / Activity) are auto-kept by AGP,
# no manual rules needed.
