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

extern "C" JNIEXPORT void JNICALL
Java_com_joshua_rawcam_Raw_packRaw(JNIEnv* env, jclass, jobject src, jobject dst, jint w, jint h, jint bits) {
    const uint16_t* s = (const uint16_t*)env->GetDirectBufferAddress(src);
    uint8_t* d = (uint8_t*)env->GetDirectBufferAddress(dst);
    if (!s || !d) return;
    const size_t rowBytes = ((size_t)w * bits + 7) / 8;
    for (int row = 0; row < h; row++) packRow(s + (size_t)row * w, d + row * rowBytes, w, bits);
}
