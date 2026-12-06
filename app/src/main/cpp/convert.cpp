// Same pipeline as:
//   dcraw_emu -4 -W +M -j -c 0 -w -q 11 -o 1 -Z - in.dng |
//   magick ppm:- -set colorspace RGB -fx "sRGB encode" -depth 16 out.png
// done in-process with LibRaw. Optional centre crop for the app's crop zoom.
#include "convert.h"
#include <libraw/libraw.h>
#include <zlib.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>
#include <string>

static void be32(unsigned char* p, uint32_t v) { p[0] = v >> 24; p[1] = v >> 16; p[2] = v >> 8; p[3] = v; }

static void chunk(FILE* f, const char* type, const unsigned char* d, uint32_t n) {
    unsigned char h[8];
    be32(h, n);
    memcpy(h + 4, type, 4);
    fwrite(h, 1, 8, f);
    uLong crc = crc32(0, (const Bytef*)type, 4);
    if (n) { fwrite(d, 1, n, f); crc = crc32(crc, d, n); }
    unsigned char t[4];
    be32(t, (uint32_t)crc);
    fwrite(t, 1, 4, f);
}

static const char* writePng(const char* path, const libraw_processed_image_t* img, double zoom) {
    int W = img->width, H = img->height;
    int cw = (int)std::floor(W / (zoom < 1 ? 1 : zoom)), ch = (int)std::floor(H / (zoom < 1 ? 1 : zoom));
    if (cw < 1) cw = 1;
    if (ch < 1) ch = 1;
    int x0 = (W - cw) / 2, y0 = (H - ch) / 2;

    // sRGB encode of linear values, as the ImageMagick -fx step does.
    std::vector<uint16_t> lut(65536);
    for (int i = 0; i < 65536; i++) {
        double u = i / 65535.0;
        double e = u <= 0.0031308 ? 12.92 * u : 1.055 * std::pow(u, 1 / 2.4) - 0.055;
        lut[i] = (uint16_t)std::lround(std::fmin(1.0, std::fmax(0.0, e)) * 65535.0);
    }

    FILE* f = fopen(path, "wb");
    if (!f) return "cannot create PNG";
    static const unsigned char sig[8] = {137, 80, 78, 71, 13, 10, 26, 10};
    fwrite(sig, 1, 8, f);
    unsigned char ihdr[13];
    be32(ihdr, cw);
    be32(ihdr + 4, ch);
    ihdr[8] = 16; ihdr[9] = 2; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0;
    chunk(f, "IHDR", ihdr, 13);

    z_stream z;
    memset(&z, 0, sizeof z);
    if (deflateInit(&z, 4) != Z_OK) { fclose(f); return "zlib init failed"; }
    const size_t rowBytes = 1 + (size_t)cw * 6;
    std::vector<unsigned char> row(rowBytes), out(1 << 16);
    const uint16_t* src = (const uint16_t*)img->data;
    for (int y = 0; y < ch; y++) {
        const uint16_t* s = src + ((size_t)(y0 + y) * W + x0) * 3;
        row[0] = 0;
        for (int i = 0; i < cw * 3; i++) {
            uint16_t v = lut[s[i]];
            row[1 + i * 2] = v >> 8;
            row[2 + i * 2] = v & 255;
        }
        z.next_in = row.data();
        z.avail_in = (uInt)rowBytes;
        int flush = y == ch - 1 ? Z_FINISH : Z_NO_FLUSH;
        int r;
        do {
            z.next_out = out.data();
            z.avail_out = (uInt)out.size();
            r = deflate(&z, flush);
            size_t have = out.size() - z.avail_out;
            if (have) chunk(f, "IDAT", out.data(), (uint32_t)have);
        } while (z.avail_out == 0 || (flush == Z_FINISH && r != Z_STREAM_END));
    }
    deflateEnd(&z);
    chunk(f, "IEND", nullptr, 0);
    bool ok = fflush(f) == 0 && !ferror(f);
    fclose(f);
    return ok ? nullptr : "write failed (storage full?)";
}

const char* rawcam_convert(const char* dngPath, const char* pngPath, double zoom) {
    static std::string error;
    libraw_processed_image_t* img = nullptr;
    {
        LibRaw p;
        auto& o = p.imgdata.params;
        o.output_bps = 16;                                  // -4
        o.gamm[0] = o.gamm[1] = 1;                          // -4 (linear)
        o.no_auto_bright = 1;                               // -4, -W
        o.use_camera_matrix = 3;                            // +M
        o.use_fuji_rotate = 0;                              // -j
        o.adjust_maximum_thr = 0;                           // -c 0
        o.use_camera_wb = 1;                                // -w
        o.user_qual = 11;                                   // -q 11 (DHT)
        o.output_color = 1;                                 // -o 1 (sRGB)
        int r;
        if ((r = p.open_file(dngPath)) != LIBRAW_SUCCESS) { error = std::string("open: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.unpack()) != LIBRAW_SUCCESS) { error = std::string("unpack: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.dcraw_process()) != LIBRAW_SUCCESS) { error = std::string("process: ") + libraw_strerror(r); return error.c_str(); }
        img = p.dcraw_make_mem_image(&r);
        if (!img) { error = std::string("image: ") + libraw_strerror(r); return error.c_str(); }
    }   // LibRaw buffers freed here, before the PNG is encoded
    const char* result = nullptr;
    if (img->type != LIBRAW_IMAGE_BITMAP || img->bits != 16 || img->colors != 3) result = "unexpected image format";
    else result = writePng(pngPath, img, zoom);
    LibRaw::dcraw_clear_mem(img);
    return result;
}
