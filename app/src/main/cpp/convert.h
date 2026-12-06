#pragma once
// Returns nullptr on success, otherwise a short error message.
const char* rawcam_convert(const char* dngPath, const char* pngPath, double zoom);
