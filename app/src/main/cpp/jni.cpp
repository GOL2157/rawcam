#include <jni.h>
#include <mutex>
#include <string>
#include "convert.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_joshua_rawcam_Raw_convert(JNIEnv* env, jclass, jstring in, jstring out, jdouble zoom) {
    static std::mutex one;  // one conversion at a time keeps peak memory down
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
