cmake_minimum_required(VERSION 3.22.1)
project(archbox)

# STUB: builds an empty libarchbox.so so the scaffold's externalNativeBuild
# wiring (NDK 27.0.12077973, CMake 3.22.1, ANDROID_PLATFORM=android-26,
# arm64-v8a) is exercised end to end. Replace this file and archbox_stub.cpp
# with the real native module (e.g. proot/launcher sources) at merge time;
# keep the CMake 3.22.1 / ANDROID_PLATFORM contract from app/build.gradle.kts.
add_library(archbox SHARED archbox_stub.cpp)
