#include <jni.h>
#include "OboeThreeChannelEngine.h"

namespace {
OboeThreeChannelEngine gEngine;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_NativeOboeBridge_nativeStart(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate,
    jint framesPerBurst,
    jint mediaBufferMs
) {
    return gEngine.start(sampleRate, framesPerBurst, mediaBufferMs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_example_NativeOboeBridge_nativeStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    gEngine.stop();
}

JNIEXPORT void JNICALL
Java_com_example_NativeOboeBridge_nativeSetChannel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint channel,
    jboolean enabled
) {
    gEngine.setChannel(channel, enabled == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_example_NativeOboeBridge_nativeGetUnderruns(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getUnderruns();
}

JNIEXPORT jint JNICALL
Java_com_example_NativeOboeBridge_nativeGetDriftPpm(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getDriftPpm();
}

JNIEXPORT jfloat JNICALL
Java_com_example_NativeOboeBridge_nativeGetDuckFactor(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getDuckFactor();
}

JNIEXPORT jint JNICALL
Java_com_example_NativeOboeBridge_nativeGetBufferFrames(JNIEnv* /*env*/, jobject /*thiz*/) {
    return gEngine.getBufferFrames();
}

JNIEXPORT jstring JNICALL
Java_com_example_NativeOboeBridge_nativeGetApiName(JNIEnv* env, jobject /*thiz*/) {
    return env->NewStringUTF(gEngine.getAudioApiName());
}

} // extern "C"
