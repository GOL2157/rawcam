#pragma once
#include <cstddef>
#include <string>
#include <vector>
// All return nullptr on success, otherwise a short error message.
// The recipe used automatically after each photo (dcraw_emu -4 -W +M -j -c 0 -w -q 11 -o 1, sRGB encoded).
const char* rawcam_convert(const char* dngPath, const char* pngPath, double zoom, const float* mono = nullptr, const void* mem = nullptr, size_t memLen = 0, int userBlack = -1, int userSat = -1);
// Same, with dcraw_emu style options (see convert.cpp for the supported ones).
const char* rawcam_convert_args(const char* dngPath, const char* pngPath, double zoom, const std::vector<std::string>& args, const float* mono = nullptr, const void* mem = nullptr, size_t memLen = 0);
// Video: develop one DNG with the same recipe, keep the 16-bit linear result, then write it as BT.709 limited-range 10-bit 4:2:0 (P010 layout).
const char* rawcam_develop(const void* mem, size_t memLen, int userBlack, int userSat, int* width, int* height);
const char* rawcam_pack_p010(unsigned char* y, int yRow, int yPix, unsigned char* u, int uRow, int uPix, unsigned char* v, int vRow, int vPix);
void rawcam_release_frame();
