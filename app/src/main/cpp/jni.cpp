#include <jni.h>
#include <cstdint>
#include <cstdlib>
#include <mutex>
#include <string>
#include <vector>
#include "convert.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_fantstudios_normalcamera_Raw_convertArgs(JNIEnv* env, jclass, jstring in, jstring out, jobjectArray args) {
    static std::mutex one;
    std::lock_guard<std::mutex> lock(one);
    std::vector<std::string> list;
    for (jsize i = 0, n = env->GetArrayLength(args); i < n; i++) {
        jstring s = (jstring)env->GetObjectArrayElement(args, i);
        const char* c = env->GetStringUTFChars(s, nullptr);
        list.push_back(c);
        env->ReleaseStringUTFChars(s, c);
        env->DeleteLocalRef(s);
    }
    const char* a = env->GetStringUTFChars(in, nullptr);
    const char* b = env->GetStringUTFChars(out, nullptr);
    std::string err;
    try {
        const char* r = rawcam_convert_args(a, b, 1.0, list);
        if (r) err = r;
    } catch (const std::exception& e) {
        err = e.what();
    } catch (...) {
        err = "native error";
    }
    env->ReleaseStringUTFChars(in, a);
    env->ReleaseStringUTFChars(out, b);
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

// The memory buffer: DNGs wait here, outside the Java heap (which is far smaller), until they are developed.
extern "C" JNIEXPORT jlong JNICALL
Java_com_fantstudios_normalcamera_Raw_hold(JNIEnv* env, jclass, jbyteArray dng) {
    jsize n = env->GetArrayLength(dng);
    void* p = malloc((size_t)n);
    if (p) env->GetByteArrayRegion(dng, 0, n, static_cast<jbyte*>(p));
    return static_cast<jlong>(reinterpret_cast<intptr_t>(p));
}

extern "C" JNIEXPORT void JNICALL
Java_com_fantstudios_normalcamera_Raw_release(JNIEnv*, jclass, jlong held) {
    free(reinterpret_cast<void*>(static_cast<intptr_t>(held)));
}

// Develops a DNG straight from the memory buffer: no temporary file is written or read back.
extern "C" JNIEXPORT jstring JNICALL
Java_com_fantstudios_normalcamera_Raw_convertHeld(JNIEnv* env, jclass, jlong held, jint length, jstring out, jdouble zoom, jfloatArray weights, jint userBlack, jint userSat) {
    static std::mutex one;
    std::lock_guard<std::mutex> lock(one);
    float w[3];
    bool mono = weights != nullptr;
    if (mono) env->GetFloatArrayRegion(weights, 0, 3, w);
    const void* data = reinterpret_cast<const void*>(static_cast<intptr_t>(held));
    const char* b = env->GetStringUTFChars(out, nullptr);
    std::string err;
    if (!data) err = "no memory";
    else {
        try {
            const char* r = rawcam_convert("", b, zoom, mono ? w : nullptr, data, (size_t)length, userBlack, userSat);
            if (r) err = r;
        } catch (const std::exception& e) {
            err = e.what();
        } catch (...) {
            err = "native error";
        }
    }
    env->ReleaseStringUTFChars(out, b);
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}
