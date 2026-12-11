// Same pipeline as:
//   Dcraw_emu -4 -W +M -j -c 0 -w -q 11 -o 1 -Z - in.dng |
//   Magick ppm:- -set colorspace RGB -fx "sRGB encode" -depth 16 out.png
// Done in-process with LibRaw. Optional center crop for the app's crop zoom.
#include "convert.h"
#include <libraw/libraw.h>
#include <zlib.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>
#include <string>
#include <cstdlib>
#include <thread>
#include <algorithm>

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

static const char* writePng(const char* path, const libraw_processed_image_t* img, double zoom, bool encode, const float* mono) {
    const int bytes = img->bits == 16 ? 2 : 1;
    int W = img->width, H = img->height;
    int cw = (int)std::floor(W / (zoom < 1 ? 1 : zoom)), ch = (int)std::floor(H / (zoom < 1 ? 1 : zoom));
    if (cw < 1) cw = 1;
    if (ch < 1) ch = 1;
    int x0 = (W - cw) / 2, y0 = (H - ch) / 2;

    // SRGB encode of linear values, as the ImageMagick -fx step does.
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
    ihdr[8] = bytes * 8; ihdr[9] = 2; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0;
    chunk(f, "IHDR", ihdr, 13);

    z_stream z;
    memset(&z, 0, sizeof z);
    if (deflateInit(&z, 4) != Z_OK) { fclose(f); return "zlib init failed"; }
    const size_t rowBytes = 1 + (size_t)cw * 3 * bytes;
    std::vector<unsigned char> row(rowBytes), out(1 << 16);
    for (int y = 0; y < ch; y++) {
        size_t offset = ((size_t)(y0 + y) * W + x0) * 3;
        row[0] = 0;
        if (bytes == 2) {
            const uint16_t* s = (const uint16_t*)img->data + offset;
            if (mono) {   // MONO: weighted sum of the encoded channels, like the viewfinder
                for (int i = 0; i < cw; i++) {
                    float r = (encode ? lut[s[i * 3]] : s[i * 3]), g = (encode ? lut[s[i * 3 + 1]] : s[i * 3 + 1]), b = (encode ? lut[s[i * 3 + 2]] : s[i * 3 + 2]);
                    float m = mono[0] * r + mono[1] * g + mono[2] * b;
                    uint16_t v = (uint16_t)std::lround(std::fmin(65535.f, std::fmax(0.f, m)));
                    for (int k = 0; k < 3; k++) { row[1 + (i * 3 + k) * 2] = v >> 8; row[2 + (i * 3 + k) * 2] = v & 255; }
                }
            } else
            for (int i = 0; i < cw * 3; i++) {
                uint16_t v = encode ? lut[s[i]] : s[i];
                row[1 + i * 2] = v >> 8;
                row[2 + i * 2] = v & 255;
            }
        } else {
            memcpy(row.data() + 1, img->data + offset, (size_t)cw * 3);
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

// Dcraw_emu options (same meaning as dcraw_emu); everything is written as PNG.
//   -4 -6 -W -w -a +M -M -j -h -c f -q n -o n -H n -g p ts -b f -n f -k n -S n -t n -m n -r a b c d
//   -Z x, -T, -v are accepted and ignored.  --linear keeps linear output (no sRGB encode).
static bool parseOptions(libraw_output_params_t& o, const std::vector<std::string>& a, bool& keepLinear, std::string& err) {
    for (size_t i = 0; i < a.size(); i++) {
        const std::string& f = a[i];
        auto need = [&](size_t n) {
            if (i + n >= a.size()) { err = "missing value for " + f; return false; }
            return true;
        };
        auto num = [&](size_t k) { return atof(a[i + k].c_str()); };
        if (f == "-4") { o.gamm[0] = o.gamm[1] = 1; o.no_auto_bright = 1; o.output_bps = 16; }
        else if (f == "-6") o.output_bps = 16;
        else if (f == "-W") o.no_auto_bright = 1;
        else if (f == "-w") o.use_camera_wb = 1;
        else if (f == "-a") o.use_auto_wb = 1;
        else if (f == "+M") o.use_camera_matrix = 3;
        else if (f == "-M") o.use_camera_matrix = 0;
        else if (f == "-j") o.use_fuji_rotate = 0;
        else if (f == "-h") o.half_size = 1;
        else if (f == "-T" || f == "-v") { }
        else if (f == "--linear") keepLinear = true;
        else if (f == "-c") { if (!need(1)) return false; o.adjust_maximum_thr = (float)num(1); i += 1; }
        else if (f == "-q") { if (!need(1)) return false; o.user_qual = (int)num(1); i += 1; }
        else if (f == "-o") { if (!need(1)) return false; o.output_color = (int)num(1); i += 1; }
        else if (f == "-H") { if (!need(1)) return false; o.highlight = (int)num(1); i += 1; }
        else if (f == "-b") { if (!need(1)) return false; o.bright = (float)num(1); i += 1; }
        else if (f == "-n") { if (!need(1)) return false; o.threshold = (float)num(1); i += 1; }
        else if (f == "-k") { if (!need(1)) return false; o.user_black = (int)num(1); i += 1; }
        else if (f == "-S") { if (!need(1)) return false; o.user_sat = (int)num(1); i += 1; }
        else if (f == "-t") { if (!need(1)) return false; o.user_flip = (int)num(1); i += 1; }
        else if (f == "-m") { if (!need(1)) return false; o.med_passes = (int)num(1); i += 1; }
        else if (f == "-Z") { if (!need(1)) return false; i += 1; }
        else if (f == "-g") {
            if (!need(2)) return false;
            if (num(1) == 0) { err = "-g power must not be 0"; return false; }
            o.gamm[0] = 1 / num(1);
            o.gamm[1] = num(2);
            i += 2;
        } else if (f == "-r") {
            if (!need(4)) return false;
            for (int k = 0; k < 4; k++) o.user_mul[k] = (float)num(1 + k);
            i += 4;
        } else { err = "unsupported option: " + f; return false; }
    }
    return true;
}

const char* rawcam_convert_args(const char* dngPath, const char* pngPath, double zoom, const std::vector<std::string>& args, const float* mono, const void* mem, size_t memLen) {
    static std::string error;
    libraw_processed_image_t* img = nullptr;
    bool encode = false;
    {
        LibRaw p;
        bool keepLinear = false;
        if (!parseOptions(p.imgdata.params, args, keepLinear, error)) return error.c_str();
        encode = p.imgdata.params.gamm[0] == 1 && p.imgdata.params.gamm[1] == 1 && !keepLinear;
        int r;
        if ((r = mem ? p.open_buffer(const_cast<void*>(mem), memLen) : p.open_file(dngPath)) != LIBRAW_SUCCESS) { error = std::string("open: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.unpack()) != LIBRAW_SUCCESS) { error = std::string("unpack: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.dcraw_process()) != LIBRAW_SUCCESS) { error = std::string("process: ") + libraw_strerror(r); return error.c_str(); }
        img = p.dcraw_make_mem_image(&r);
        if (!img) { error = std::string("image: ") + libraw_strerror(r); return error.c_str(); }
    }   // LibRaw buffers freed here, before the PNG is encoded
    const char* result = nullptr;
    if (img->type != LIBRAW_IMAGE_BITMAP || (img->bits != 16 && img->bits != 8) || img->colors != 3) result = "unexpected image format";
    else result = writePng(pngPath, img, zoom, encode && img->bits == 16, img->bits == 16 ? mono : nullptr);
    LibRaw::dcraw_clear_mem(img);
    return result;
}

const char* rawcam_convert(const char* dngPath, const char* pngPath, double zoom, const float* mono, const void* mem, size_t memLen, int userBlack, int userSat) {
    std::vector<std::string> args = {"-4", "-W", "+M", "-j", "-c", "0", "-w", "-q", "11", "-o", "1"};
    if (userBlack >= 0 && userSat > 0) {   // White level / black level set by the user
        args.push_back("-k"); args.push_back(std::to_string(userBlack));
        args.push_back("-S"); args.push_back(std::to_string(userSat));
    }
    return rawcam_convert_args(dngPath, pngPath, zoom, args, mono, mem, memLen);
}

// ---------- video ----------
static libraw_processed_image_t* gFrame = nullptr;

void rawcam_release_frame() {
    if (gFrame) { LibRaw::dcraw_clear_mem(gFrame); gFrame = nullptr; }
}

const char* rawcam_develop(const void* mem, size_t memLen, int userBlack, int userSat, int* width, int* height) {
    static std::string error;
    rawcam_release_frame();
    std::vector<std::string> args = {"-4", "-W", "+M", "-j", "-c", "0", "-w", "-q", "11", "-o", "1"};
    if (userBlack >= 0 && userSat > 0) {
        args.push_back("-k"); args.push_back(std::to_string(userBlack));
        args.push_back("-S"); args.push_back(std::to_string(userSat));
    }
    libraw_processed_image_t* img = nullptr;
    {
        LibRaw p;
        bool keepLinear = false;
        if (!parseOptions(p.imgdata.params, args, keepLinear, error)) return error.c_str();
        int r;
        if ((r = p.open_buffer(const_cast<void*>(mem), memLen)) != LIBRAW_SUCCESS) { error = std::string("open: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.unpack()) != LIBRAW_SUCCESS) { error = std::string("unpack: ") + libraw_strerror(r); return error.c_str(); }
        if ((r = p.dcraw_process()) != LIBRAW_SUCCESS) { error = std::string("process: ") + libraw_strerror(r); return error.c_str(); }
        img = p.dcraw_make_mem_image(&r);
        if (!img) { error = std::string("image: ") + libraw_strerror(r); return error.c_str(); }
    }
    if (img->type != LIBRAW_IMAGE_BITMAP || img->bits != 16 || img->colors != 3) { LibRaw::dcraw_clear_mem(img); return "unexpected image format"; }
    gFrame = img;
    *width = img->width;
    *height = img->height;
    return nullptr;
}

// Linear sRGB-primaries 16-bit to BT.709 OETF (the same curve as the lutrgb step), BT.709 matrix, limited range, 10 bit stored in the top of 16 bits.
const char* rawcam_pack_p010(unsigned char* y, int yRow, int yPix, unsigned char* u, int uRow, int uPix, unsigned char* v, int vRow, int vPix) {
    if (!gFrame) return "no frame";
    static std::vector<float> oetf;
    if (oetf.empty()) {
        oetf.resize(65536);
        for (int i = 0; i < 65536; i++) {
            double x = i / 65535.0;
            oetf[i] = (float)(x < 0.018 ? 4.5 * x : 1.099 * std::pow(x, 0.45) - 0.099);
        }
    }
    const int W = gFrame->width, H = gFrame->height;
    const uint16_t* src = (const uint16_t*)gFrame->data;
    const float* lut = oetf.data();
    auto band = [&](int r0, int r1) {   // Rows r0..r1 in pairs
        for (int row = r0; row < r1; row += 2) {
            for (int col = 0; col < W; col += 2) {
                float cb = 0, cr = 0;
                int n = 0;
                for (int dy = 0; dy < 2 && row + dy < H; dy++) {
                    for (int dx = 0; dx < 2 && col + dx < W; dx++) {
                        const uint16_t* p = src + ((size_t)(row + dy) * W + (col + dx)) * 3;
                        float R = lut[p[0]], G = lut[p[1]], B = lut[p[2]];
                        float Y = 0.2126f * R + 0.7152f * G + 0.0722f * B;
                        int code = (int)(64.f + 876.f * Y + .5f);
                        code = std::max(64, std::min(940, code));
                        *(uint16_t*)(y + (size_t)(row + dy) * yRow + (size_t)(col + dx) * yPix) = (uint16_t)(code << 6);
                        cb += (B - Y) / 1.8556f;
                        cr += (R - Y) / 1.5748f;
                        n++;
                    }
                }
                cb /= n; cr /= n;
                int ccb = (int)(512.f + 896.f * cb + .5f), ccr = (int)(512.f + 896.f * cr + .5f);
                ccb = std::max(64, std::min(960, ccb));
                ccr = std::max(64, std::min(960, ccr));
                *(uint16_t*)(u + (size_t)(row / 2) * uRow + (size_t)(col / 2) * uPix) = (uint16_t)(ccb << 6);
                *(uint16_t*)(v + (size_t)(row / 2) * vRow + (size_t)(col / 2) * vPix) = (uint16_t)(ccr << 6);
            }
        }
    };
    int threads = (int)std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
    int pairs = (H + 1) / 2;
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; t++) {
        int a = (int)((long long)pairs * t / threads) * 2, b = std::min(H, (int)((long long)pairs * (t + 1) / threads) * 2);
        if (a < b) pool.emplace_back(band, a, b);
    }
    for (auto& th : pool) th.join();
    return nullptr;
}
