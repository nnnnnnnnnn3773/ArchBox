# CMakeLists.snippet.cmake -- m3-execve integrator snippet.
#
# Copy the active lines into app/src/main/cpp/CMakeLists.txt (next to
# the existing archloader/archshim targets). This file is never
# included by the build as-is (hence .snippet.cmake).
#
# ---------------------------------------------------------------------
# Why an EXECUTABLE named like a library
# ---------------------------------------------------------------------
# Re-exec needs a real program image: the kernel must be able to
# execve() it in phase2 after a guest execve traps. A .so loaded with
# dlopen cannot be execve'd (no PT_INTERP entry point the kernel will
# run). Android packaging extracts files under src/main/jniLibs/<abi>
# into the APK's nativeLibraryDir, where app code may execve() them
# (files the app wrote under filesDir are W^X / execute_no_trans
# denied on modern Android; nativeLibraryDir is the sanctioned
# location -- this is also how the reference design this skeleton is
# modelled on ships its loader). The output is therefore an
# ET_DYN PIE *executable* whose file name ends in .so so AGP treats
# it as a native library end-to-end:
#   jniLibs/arm64-v8a/libarchloader-bin.so
#     -> APK lib/arm64-v8a/libarchloader-bin.so (extractNativeLibs)
#     -> <app nativeLibraryDir>/libarchloader-bin.so   (execve-able)
#
# Phase1 launch (libarchloader.so fork child) and phase2 re-entry
# (trap handler) both execve() that path.
#
# ---------------------------------------------------------------------
# Option A (default, recommended first): dynamic PIE
# ---------------------------------------------------------------------
# Plain add_executable: NDK clang emits a PIE with PT_INTERP
# /system/bin/linker64 and DT_NEEDED libc/libdl. execve()ing it from
# nativeLibraryDir works on Android because the dynamic linker is a
# system binary the app domain may execute, and the file itself sits
# in the exec-allowed native library directory. Downsides: depends
# on the system linker/libc sonames (stable on Android), and the
# libc execve *wrapper* svc lives in libc text -- which is why this
# module raw-svcs its own execve from .text.archload instead of
# calling libc execve().
#
# ---------------------------------------------------------------------
# Option B: static PIE (-static-pie)
# ---------------------------------------------------------------------
# Bionic static PIE (available in recent NDKs: clang -static-pie,
# crtbegin_static.o based self-relocating startup) removes the
# PT_INTERP/DT_NEEDED dependency entirely: the image relocates
# itself and needs no linker64. Attractive for a loader that must
# start reliably inside a trapped, half-torn-down process image.
# Risks to verify on your NDK/device before enabling: NDK version
# support for -static-pie with the c++_shared STL setting (this
# target is pure C, so force the C STL / no STL), and any
# constructors in libc.a that assume a "normal" process start.
# Default OFF; flip ARCHBOX_LOADER_STATIC_PIE only after an
# on-device smoke test (phase1 launch + guest bash->ls execve).
#
# ---------------------------------------------------------------------

option(ARCHBOX_LOADER_STATIC_PIE "Build libarchloader-bin.so as bionic static PIE" OFF)

add_executable(archloader-bin
    # m3-execve staging files become loader/ files at integration:
    archloader_main.c        # phase1/phase2 main()
    execve_reentry.c         # resolver + reenter + raw execve
    trap_execve_hook.c       # trap.c <-> reentry bridge
    loader/trap.c            # integrated seccomp trap (unchanged API,
                             # plus trap_execve_patch.inc insertions)
    )
target_include_directories(archloader-bin PRIVATE
    loader
    # <m3-execve dir> -- the directory holding execve_reentry.h /
    # trap_execve_hook.h at integration time (e.g. loader/).
    )
target_compile_definitions(archloader-bin PRIVATE
    _GNU_SOURCE=1
    # Puts arch_loader_raw_execve* in .text.archload so the filter's
    # instruction_pointer range ALLOW covers exactly them. Needs
    # archloader_text_range.ld linked (below) or the range is taken
    # from /proc/self/maps only (also implemented -- either is fine).
    ARCHBOX_EXECVE_TEXT_SECTION=1
    )
target_link_libraries(archloader-bin log dl)
target_link_options(archloader-bin PRIVATE
    "LINKER:-z,max-page-size=16384"   # same 16K-page setting as archloader/archshim
    # "LINKER:-T${CMAKE_CURRENT_SOURCE_DIR}/archloader_text_range.ld"
    )

# Ship the executable under a library name so AGP puts it in jniLibs.
# The file lands in the build's native-lib output dir as
# libarchloader-bin.so; AGP packaging picks up *.so from the CMake
# output the same way it does for archloader. Verify in the APK:
#   unzip -l app-debug.apk | grep archloader-bin
set_target_properties(archloader-bin PROPERTIES
    OUTPUT_NAME "libarchloader-bin"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    )

if(ARCHBOX_LOADER_STATIC_PIE)
    # Pure C target: no libc++ needed (and none wanted) statically.
    target_link_options(archloader-bin PRIVATE "-static-pie")
    set_target_properties(archloader-bin PROPERTIES LINK_SEARCH_START_STATIC ON)
    # If your NDK clang rejects -static-pie for Android arm64, leave
    # the option OFF -- dynamic PIE (Option A) is fully supported by
    # this design; static PIE is an optimisation, not a requirement.
endif()

# ---------------------------------------------------------------------
# Optional: same reentry objects into libarchshim for the libc-level
# execve fast path (trap remains authoritative for raw syscalls).
# Only if the integrator wants trap_execve_patch.inc section 6.
# Do NOT link pathshim into archloader-bin.
# ---------------------------------------------------------------------
# target_sources(archshim PRIVATE execve_reentry.c trap_execve_hook.c)
# target_include_directories(archshim PRIVATE <m3-execve dir>)
# target_compile_definitions(archshim PRIVATE _GNU_SOURCE=1 ARCHBOX_EXECVE_TEXT_SECTION=1)
