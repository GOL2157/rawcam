#pragma once
#include <cstddef>
#include <string>
#include <vector>
// All return nullptr on success, otherwise a short error message.
// The recipe used automatically after each photo (dcraw_emu -4 -W +M -j -c 0 -w -q 11 -o 1, sRGB encoded).
const char* rawcam_convert(const char* dngPath, const char* pngPath, double zoom, const float* mono = nullptr, const void* mem = nullptr, size_t memLen = 0, int userBlack = -1, int userSat = -1);
// Same, with dcraw_emu style options (see convert.cpp for the supported ones).
const char* rawcam_convert_args(const char* dngPath, const char* pngPath, double zoom, const std::vector<std::string>& args, const float* mono = nullptr, const void* mem = nullptr, size_t memLen = 0);
