#include "CaptionCrashCapture.h"
#include "CaptionJni.h"

extern "C" JNIEXPORT jboolean JNICALL
Java_mnstudio_apps_mnstreamx_data_caption_CaptionNativeCapture_arm(
    JNIEnv* env, jobject, jstring path, jint stage) {
    MnxUtf8 local(env, path);
    return local.get() && mnx::crash::arm(local.get(), stage) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL
Java_mnstudio_apps_mnstreamx_data_caption_CaptionNativeCapture_mark(
    JNIEnv*, jobject, jint stage) {
    mnx::crash::mark(stage);
}