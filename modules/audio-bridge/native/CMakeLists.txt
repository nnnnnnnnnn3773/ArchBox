# libarchaudio.so — M7 audio bridge host sink (AAudio + ring buffer).
# Build via the Android Gradle plugin (see ../README-INTEGRATION.md) or
# standalone with the NDK toolchain:
#   cmake -S native -B native/build \
#     -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
#     -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=26
cmake_minimum_required(VERSION 3.22.1)
project(archaudio C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

# ON = 440 Hz test tone on ring underrun (device smoke test, no PA needed).
option(ARCHBOX_AUDIO_TEST "Emit 440Hz sine when ring is empty" OFF)

add_library(archaudio SHARED pulse_aaudio_sink.c)

target_include_directories(archaudio PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(archaudio PRIVATE -O2 -Wall -Wextra)

if(ARCHBOX_AUDIO_TEST)
  target_compile_definitions(archaudio PRIVATE ARCHBOX_AUDIO_TEST=1)
endif()

# aaudio: NDK (API 26+), log: liblog.
target_link_libraries(archaudio aaudio log)
