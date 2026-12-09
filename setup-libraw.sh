#!/bin/sh
# Downloads the LibRaw source that the native code needs. Run once in the project folder, then sync Gradle.
[ -f app/src/main/cpp/LibRaw/libraw/libraw.h ] && { echo "LibRaw is already there."; exit 0; }
git clone --depth 1 --branch 0.21.3 https://github.com/LibRaw/LibRaw app/src/main/cpp/LibRaw
