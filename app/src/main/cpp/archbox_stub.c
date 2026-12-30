// M0 stub: proves the NDK/CMake pipeline works in the new separate app.
// Replaced by modules/native-loader (loader.c/trap.c/path shim) on integration.
#include <jni.h>
#include <android/log.h>

JNIEXPORT jstring JNICALL
Java_com_archbox_app_NativeInfo_stringFromNative(JNIEnv *env, jclass clazz) {
    (void)clazz;
    __android_log_print(ANDROID_LOG_INFO, "ArchBox", "archbox stub lib loaded");
    return (*env)->NewStringUTF(env, "archbox-native-ok");
}
