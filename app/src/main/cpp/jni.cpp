#include <jni.h>
#include <mutex>
#include <string>
#include <vector>
#include "convert.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convert(JNIEnv* env, jclass, jstring in, jstring out, jdouble zoom) {
    static std::mutex one;  // One conversion at a time keeps peak memory down
    std::lock_guard<std::mutex> lock(one);
    const char* a = env->GetStringUTFChars(in, nullptr);
    const char* b = env->GetStringUTFChars(out, nullptr);
    std::string err;
    try {
        const char* r = rawcam_convert(a, b, zoom);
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convertArgs(JNIEnv* env, jclass, jstring in, jstring out, jobjectArray args) {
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convertMono(JNIEnv* env, jclass, jstring in, jstring out, jdouble zoom, jfloatArray weights) {
    static std::mutex one;
    std::lock_guard<std::mutex> lock(one);
    float w[3];
    env->GetFloatArrayRegion(weights, 0, 3, w);
    const char* a = env->GetStringUTFChars(in, nullptr);
    const char* b = env->GetStringUTFChars(out, nullptr);
    std::string err;
    try {
        const char* r = rawcam_convert(a, b, zoom, w);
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

// The DNG is handed over as bytes in memory: no temporary file is written or read back.
extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convertMem(JNIEnv* env, jclass, jbyteArray dng, jstring out, jdouble zoom, jfloatArray weights) {
    static std::mutex one;
    std::lock_guard<std::mutex> lock(one);
    float w[3];
    bool mono = weights != nullptr;
    if (mono) env->GetFloatArrayRegion(weights, 0, 3, w);
    jsize n = env->GetArrayLength(dng);
    jbyte* data = env->GetByteArrayElements(dng, nullptr);
    const char* b = env->GetStringUTFChars(out, nullptr);
    std::string err;
    if (!data) err = "no memory";
    else {
        try {
            const char* r = rawcam_convert("", b, zoom, mono ? w : nullptr, data, (size_t)n);
            if (r) err = r;
        } catch (const std::exception& e) {
            err = e.what();
        } catch (...) {
            err = "native error";
        }
    }
    if (data) env->ReleaseByteArrayElements(dng, data, JNI_ABORT);
    env->ReleaseStringUTFChars(out, b);
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}
