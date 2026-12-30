cmake_minimum_required(VERSION 3.22.1)
project(archloader C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

if(ANDROID_ABI AND NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(WARNING
        "archloader targets arm64-v8a (aarch64 guest ld.so); "
        "ANDROID_ABI=${ANDROID_ABI} will build but trap.c is a no-op there")
endif()

# --- libarchloader.so: JNI loader + seccomp trap skeleton -------------------
add_library(archloader SHARED loader.c trap.c)
target_include_directories(archloader PRIVATE .)
target_compile_definitions(archloader PRIVATE _GNU_SOURCE=1)
target_compile_options(archloader PRIVATE -O2 -Wall -Wextra)

# --- libarchshim.so: LD_PRELOAD-style path rewriter (+ trap reinstall) ------
# NOTE: this target is built against bionic here so it compiles under the
# NDK. To actually preload it into a glibc guest it must be relinked
# against the guest glibc (same pathshim.c/trap.c sources, aarch64-linux-gnu
# toolchain); a bionic-linked .so will not load under the guest ld.so.
# See README-INTEGRATION.md.
add_library(archshim SHARED pathshim.c trap.c)
target_include_directories(archshim PRIVATE .)
target_compile_definitions(archshim PRIVATE _GNU_SOURCE=1)
target_compile_options(archshim PRIVATE -O2 -Wall -Wextra)
target_link_libraries(archshim PRIVATE dl)

# 16 KiB page alignment for Android 15+ 16 KiB-page devices (harmless below).
target_link_options(archloader PRIVATE "LINKER:-z,max-page-size=16384")
target_link_options(archshim PRIVATE "LINKER:-z,max-page-size=16384")

set_target_properties(archloader PROPERTIES OUTPUT_NAME archloader)
set_target_properties(archshim PROPERTIES OUTPUT_NAME archshim)
