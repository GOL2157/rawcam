#include <jni.h>
#include <cstdint>
#include <cstring>

// 16-bit little endian samples to tightly packed samples, most significant bit first, every row padded to a whole byte.
// 10, 12 and 14 bit have unrolled fast paths (the compiler turns them into vector code); other depths use a bit accumulator.

static inline uint32_t clampTo(uint32_t v, uint32_t mask) { return v > mask ? mask : v; }

static void packRow(const uint16_t* s, uint8_t* d, int w, int bits) {
    const uint32_t mask = (1u << bits) - 1;
    int i = 0;
    if (bits == 10) {
        for (; i + 4 <= w; i += 4, d += 5) {
            uint64_t x = ((uint64_t)clampTo(s[i], mask) << 30) | ((uint64_t)clampTo(s[i + 1], mask) << 20) |
                         ((uint64_t)clampTo(s[i + 2], mask) << 10) | clampTo(s[i + 3], mask);
            d[0] = (uint8_t)(x >> 32); d[1] = (uint8_t)(x >> 24); d[2] = (uint8_t)(x >> 16); d[3] = (uint8_t)(x >> 8); d[4] = (uint8_t)x;
        }
    } else if (bits == 12) {
        for (; i + 2 <= w; i += 2, d += 3) {
            uint32_t x = (clampTo(s[i], mask) << 12) | clampTo(s[i + 1], mask);
            d[0] = (uint8_t)(x >> 16); d[1] = (uint8_t)(x >> 8); d[2] = (uint8_t)x;
        }
    } else if (bits == 14) {
        for (; i + 4 <= w; i += 4, d += 7) {
            uint64_t x = ((uint64_t)clampTo(s[i], mask) << 42) | ((uint64_t)clampTo(s[i + 1], mask) << 28) |
                         ((uint64_t)clampTo(s[i + 2], mask) << 14) | clampTo(s[i + 3], mask);
            d[0] = (uint8_t)(x >> 48); d[1] = (uint8_t)(x >> 40); d[2] = (uint8_t)(x >> 32); d[3] = (uint8_t)(x >> 24);
            d[4] = (uint8_t)(x >> 16); d[5] = (uint8_t)(x >> 8); d[6] = (uint8_t)x;
        }
    } else if (bits == 16) {
        memcpy(d, s, (size_t)w * 2);
        return;
    }
    uint64_t acc = 0;
    int nb = 0;
    for (; i < w; i++) {
        acc = (acc << bits) | clampTo(s[i], mask);
        nb += bits;
        while (nb >= 8) { nb -= 8; *d++ = (uint8_t)(acc >> nb); }
        acc &= (1ull << nb) - 1;
    }
    if (nb > 0) *d = (uint8_t)(acc << (8 - nb));
}

// Blown highlights: where a sensor channel is (nearly) saturated, the white balance gains would push red and blue past green and the
// picture turns magenta. Like the viewfinder, those 2x2 blocks are made neutral instead, so they develop as white.
// p = {black x4 (raster order of the 2x2 block), white level, red gain, green gain (1), blue gain}; cfa = channel (0 R, 1 G, 2 B) per block position.
static inline float smooth(float a, float b, float x) { float t = (x - a) / (b - a); t = t < 0 ? 0 : t > 1 ? 1 : t; return t * t * (3 - 2 * t); }

static void fixPair(uint16_t* r0, uint16_t* r1, int w, const int* cfa, const float* p) {
    const float wht = p[4], gain[3] = {p[5], p[6], p[7]};
    float inv[4];
    for (int k = 0; k < 4; k++) inv[k] = 1.0f / (wht - p[k] > 1 ? wht - p[k] : 1);
    for (int x = 0; x + 1 < w; x += 2) {
        uint16_t* px[4] = {r0 + x, r0 + x + 1, r1 + x, r1 + x + 1};
        float v[4], mx = 0, n = 0;
        for (int k = 0; k < 4; k++) {
            v[k] = ((float)*px[k] - p[k]) * inv[k];
            if (v[k] > mx) mx = v[k];
            float t = v[k] * gain[cfa[k]];
            if (t > n) n = t;
        }
        float wgt = smooth(0.80f, 0.98f, mx);
        if (wgt <= 0) continue;
        for (int k = 0; k < 4; k++) {
            float t = n / gain[cfa[k]];
            if (t > 1.0f) t = 1.0f;
            float o = v[k] + wgt * (t - v[k]);
            float raw = o * (wht - p[k]) + p[k] + 0.5f;
            *px[k] = (uint16_t)(raw < 0 ? 0 : raw > 65535 ? 65535 : raw);
        }
    }
}

static void mipiRow(const uint8_t* s, uint16_t* d, int w, int bits) {
    if (bits == 10) {
        for (int i = 0; i < w; i += 4, s += 5, d += 4) {
            d[0] = ((uint16_t)s[0] << 2) | (s[4] & 3); d[1] = ((uint16_t)s[1] << 2) | ((s[4] >> 2) & 3);
            d[2] = ((uint16_t)s[2] << 2) | ((s[4] >> 4) & 3); d[3] = ((uint16_t)s[3] << 2) | ((s[4] >> 6) & 3);
        }
    } else {
        for (int i = 0; i < w; i += 2, s += 3, d += 2) {
            d[0] = ((uint16_t)s[0] << 4) | (s[2] & 15); d[1] = ((uint16_t)s[1] << 4) | (s[2] >> 4);
        }
    }
}

// Camera hardware packing (MIPI RAW10 / RAW12): the high bytes come first and the low bits are collected in one byte per group.
// Output is the same most-significant-bit-first stream as packRow, rows tightly packed (width a multiple of 4 / 2).
extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_mipiToPacked(JNIEnv* env, jclass, jobject src, jobject dst, jint w, jint h, jint bits) {
    const uint8_t* s = (const uint8_t*)env->GetDirectBufferAddress(src);
    uint8_t* d = (uint8_t*)env->GetDirectBufferAddress(dst);
    if (!s || !d) return;
    if (bits == 10) {
        size_t groups = (size_t)(w / 4) * h;
        for (size_t g = 0; g < groups; g++, s += 5, d += 5) {
            uint64_t p0 = ((uint64_t)s[0] << 2) | (s[4] & 3), p1 = ((uint64_t)s[1] << 2) | ((s[4] >> 2) & 3),
                     p2 = ((uint64_t)s[2] << 2) | ((s[4] >> 4) & 3), p3 = ((uint64_t)s[3] << 2) | ((s[4] >> 6) & 3);
            uint64_t x = (p0 << 30) | (p1 << 20) | (p2 << 10) | p3;
            d[0] = (uint8_t)(x >> 32); d[1] = (uint8_t)(x >> 24); d[2] = (uint8_t)(x >> 16); d[3] = (uint8_t)(x >> 8); d[4] = (uint8_t)x;
        }
    } else if (bits == 12) {
        size_t groups = (size_t)(w / 2) * h;
        for (size_t g = 0; g < groups; g++, s += 3, d += 3) {
            uint32_t p0 = ((uint32_t)s[0] << 4) | (s[2] & 15), p1 = ((uint32_t)s[1] << 4) | (s[2] >> 4);
            uint32_t x = (p0 << 12) | p1;
            d[0] = (uint8_t)(x >> 16); d[1] = (uint8_t)(x >> 8); d[2] = (uint8_t)x;
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_packRaw(JNIEnv* env, jclass, jobject src, jobject dst, jint w, jint h, jint bits) {
    const uint16_t* s = (const uint16_t*)env->GetDirectBufferAddress(src);
    uint8_t* d = (uint8_t*)env->GetDirectBufferAddress(dst);
    if (!s || !d) return;
    const size_t rowBytes = ((size_t)w * bits + 7) / 8;
    for (int row = 0; row < h; row++) packRow(s + (size_t)row * w, d + row * rowBytes, w, bits);
}

// Neutralizes blown highlights in the 16-bit frame, in place.
extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_fixClip(JNIEnv* env, jclass, jobject src, jint w, jint h, jintArray cfaArr, jfloatArray pArr) {
    uint16_t* s = (uint16_t*)env->GetDirectBufferAddress(src);
    if (!s) return;
    int cfa[4]; float p[8];
    env->GetIntArrayRegion(cfaArr, 0, 4, cfa);
    env->GetFloatArrayRegion(pArr, 0, 8, p);
    for (int row = 0; row + 1 < h; row += 2) fixPair(s + (size_t)row * w, s + (size_t)(row + 1) * w, w, cfa, p);
}

// Same for the camera's packed RAW10 / RAW12: unpacks two rows at a time, fixes them and writes the stored bit-packed layout.
extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_mipiToPackedFix(JNIEnv* env, jclass, jobject src, jobject dst, jint w, jint h, jint bits, jintArray cfaArr, jfloatArray pArr) {
    const uint8_t* s = (const uint8_t*)env->GetDirectBufferAddress(src);
    uint8_t* d = (uint8_t*)env->GetDirectBufferAddress(dst);
    if (!s || !d || (bits != 10 && bits != 12)) return;
    int cfa[4]; float p[8];
    env->GetIntArrayRegion(cfaArr, 0, 4, cfa);
    env->GetFloatArrayRegion(pArr, 0, 8, p);
    const size_t rb = ((size_t)w * bits + 7) / 8;
    uint16_t* t = new uint16_t[(size_t)w * 2];
    for (int row = 0; row + 1 < h; row += 2) {
        mipiRow(s + row * rb, t, w, bits);
        mipiRow(s + (row + 1) * rb, t + w, w, bits);
        fixPair(t, t + w, w, cfa, p);
        packRow(t, d + row * rb, w, bits);
        packRow(t + w, d + (row + 1) * rb, w, bits);
    }
    delete[] t;
}
