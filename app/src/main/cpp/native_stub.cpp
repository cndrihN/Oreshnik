#include <jni.h>

extern "C" JNIEXPORT jstring JNICALL
Java_com_cndrih_oreshnik_tools_PhpRunner_runPhpFile(
    JNIEnv *env, jobject, jstring, jstring, jstring, jstring, jobjectArray
) {
    return env->NewStringUTF("EXIT:1\nEmbedded PHP runtime was not staged into this local build. Use the Android CI build to package the verified PHP runtime.");
}
