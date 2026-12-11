cmake_minimum_required(VERSION 3.22)
project(rawcam CXX)
set(CMAKE_CXX_STANDARD 14)
set(CMAKE_CXX_FLAGS_DEBUG "-O2")   # debug APKs would otherwise develop RAW very slowly

set(LR ${CMAKE_CURRENT_SOURCE_DIR}/LibRaw)
if(NOT EXISTS ${LR}/libraw/libraw.h)
  message(FATAL_ERROR "LibRaw source missing. Run: git clone --depth 1 --branch 0.21.3 https://github.com/LibRaw/LibRaw ${LR}")
endif()

file(GLOB_RECURSE LIBRAW_SRC ${LR}/src/*.cpp)
list(FILTER LIBRAW_SRC EXCLUDE REGEX "_ph\\.cpp$")   # included by other files, not built alone

add_library(rawcam SHARED jni.cpp convert.cpp pack.cpp ${LIBRAW_SRC})
target_include_directories(rawcam PRIVATE ${LR})
target_compile_definitions(rawcam PRIVATE LIBRAW_NOTHREADS)
target_compile_options(rawcam PRIVATE -O2 -w -fexceptions -frtti)
set_source_files_properties(pack.cpp PROPERTIES COMPILE_OPTIONS "-O3")
target_link_libraries(rawcam z log)
