# ArchBox: keep JNI entry points reachable after future minification.
-keepclasseswithmembernames class * {
    native <methods>;
}
