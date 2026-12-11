#include <jni.h>
#include <mutex>
#include <string>
#include <vector>
#include "convert.h"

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

// The DNG is handed over as bytes in memory: no temporary file is written or read back.
extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convertMem(JNIEnv* env, jclass, jbyteArray dng, jstring out, jdouble zoom, jfloatArray weights, jint userBlack, jint userSat) {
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
            const char* r = rawcam_convert("", b, zoom, mono ? w : nullptr, data, (size_t)n, userBlack, userSat);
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

static std::mutex gVideo;

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_develop(JNIEnv* env, jclass, jbyteArray dng, jint userBlack, jint userSat, jintArray size) {
    std::lock_guard<std::mutex> lock(gVideo);
    jsize n = env->GetArrayLength(dng);
    jbyte* data = env->GetByteArrayElements(dng, nullptr);
    std::string err;
    int w = 0, h = 0;
    if (!data) err = "no memory";
    else {
        try {
            const char* r = rawcam_develop(data, (size_t)n, userBlack, userSat, &w, &h);
            if (r) err = r;
        } catch (const std::exception& e) {
            err = e.what();
        } catch (...) {
            err = "native error";
        }
        env->ReleaseByteArrayElements(dng, data, JNI_ABORT);
    }
    if (err.empty()) { jint wh[2] = {w, h}; env->SetIntArrayRegion(size, 0, 2, wh); }
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_pack(JNIEnv* env, jclass, jobject y, jint yRow, jint yPix, jobject u, jint uRow, jint uPix, jobject v, jint vRow, jint vPix) {
    std::lock_guard<std::mutex> lock(gVideo);
    unsigned char* py = (unsigned char*)env->GetDirectBufferAddress(y);
    unsigned char* pu = (unsigned char*)env->GetDirectBufferAddress(u);
    unsigned char* pv = (unsigned char*)env->GetDirectBufferAddress(v);
    if (!py || !pu || !pv) return env->NewStringUTF("encoder buffer is not direct memory");
    std::string err;
    try {
        const char* r = rawcam_pack_p010(py, yRow, yPix, pu, uRow, uPix, pv, vRow, vPix);
        if (r) err = r;
    } catch (...) {
        err = "native error";
    }
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_release(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gVideo);
    rawcam_release_frame();
}
