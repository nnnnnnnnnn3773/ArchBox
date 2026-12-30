cmake_minimum_required(VERSION 3.22.1)
set(ANDROID_STL c++_shared CACHE STRING "" FORCE)
project(ArchBox)

# Pre-copy libc++_shared.so during configure (same workaround as CronyX):
# avoids parallel-copy conflicts and guarantees the STL runtime is packaged.
if(WIN32 AND CMAKE_ANDROID_NDK)
    execute_process(COMMAND ${CMAKE_COMMAND} -E make_directory "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
        ERROR_QUIET)
    execute_process(COMMAND ${CMAKE_COMMAND} -E copy_if_different
        "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/lib/${CMAKE_ANDROID_ARCH_ABI}/libc++_shared.so"
        "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libc++_shared.so"
        ERROR_QUIET)
endif()

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wno-unused-function")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O2 -Wno-unused-function")

# M0 stub lib (proves NDK pipeline; replaced/kept alongside loader module).
add_library(archbox SHARED archbox_stub.c)
target_link_libraries(archbox log)

# Terminal PTY JNI (modules/terminal + modules/m1-pty-guest guest exec;
# loader/trap.c linked in so pty_guest can install the seccomp trap pre-exec).
add_library(archpty SHARED pty.c pty_guest.c loader/trap.c)
target_include_directories(archpty PRIVATE loader)
target_compile_definitions(archpty PRIVATE _GNU_SOURCE=1)
target_link_libraries(archpty log dl)
target_link_options(archpty PRIVATE "LINKER:-z,max-page-size=16384")

# Native guest loader + seccomp trap + path shim (modules/native-loader).
add_library(archloader SHARED loader/loader.c loader/trap.c)
target_include_directories(archloader PRIVATE loader)
target_compile_definitions(archloader PRIVATE _GNU_SOURCE=1)
target_link_libraries(archloader log dl)
target_link_options(archloader PRIVATE "LINKER:-z,max-page-size=16384")

add_library(archshim SHARED loader/pathshim.c loader/trap.c)
target_include_directories(archshim PRIVATE loader)
target_compile_definitions(archshim PRIVATE _GNU_SOURCE=1)
target_link_libraries(archshim dl)
target_link_options(archshim PRIVATE "LINKER:-z,max-page-size=16384")

# Audio bridge skeleton (modules/audio-bridge): PulseAudio->AAudio seam.
add_library(archaudio SHARED audio/pulse_aaudio_sink.c)
target_include_directories(archaudio PRIVATE audio)
target_link_libraries(archaudio log aaudio)
target_link_options(archaudio PRIVATE "LINKER:-z,max-page-size=16384")

# Manual-map loader (modules/m3-manualmap): maps guest ELF + ld.so in-process
# and jumps to ld.so entry with the trap handler already installed — the
# execve-free path that survives platform-seccomp SIGSYS traps (99/293).
add_library(archmanual SHARED manualmap/map_load.c manualmap/pathtrap.c loader/trap.c)
target_include_directories(archmanual PRIVATE manualmap loader)
target_compile_definitions(archmanual PRIVATE _GNU_SOURCE=1)
target_link_libraries(archmanual log dl)
target_link_options(archmanual PRIVATE "LINKER:-z,max-page-size=16384")

# SysV IPC emulation shim (modules/m2-sysv; compile-checked here, guest
# deployment needs a glibc-linked build — see modules/m2-sysv/INTEGRATION.md).
add_library(archsysvshim SHARED sysv/sysv_shim.c sysv/sysvshm.c)
target_include_directories(archsysvshim PRIVATE sysv loader)
target_compile_definitions(archsysvshim PRIVATE _GNU_SOURCE=1)
target_link_libraries(archsysvshim dl)
target_link_options(archsysvshim PRIVATE "LINKER:-z,max-page-size=16384")

# Vendored Wayland compositor from CronyX (read-only copy, see
# modules/wayland-vendor/ATTRIBUTION.txt). Order matters: adrenotools first.
# arm64-v8a only (adrenotools CMake enforces it).
add_subdirectory(adrenotools)
add_subdirectory(waylandcomp)

# Native guest loader + seccomp trap (modules/native-loader) is added here
# during integration: add_library(archloader SHARED loader/trap/pathshim).
