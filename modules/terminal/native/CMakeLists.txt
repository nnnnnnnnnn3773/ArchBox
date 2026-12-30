# archpty - minimal PTY JNI library (libarchpty.so) for M0/M3 guest shell.
#
# Usage from the app module's CMakeLists.txt (the file that declares
# externalNativeBuild), add ONE of:
#
#   add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../modules/terminal/native
#                    ${CMAKE_CURRENT_BINARY_DIR}/archpty)
#
# or, if using Gradle's externalNativeBuild.cmake.path pointing at a
# wrapper CMakeLists.txt in src/main/cpp/, call add_subdirectory() there
# with the correct relative/absolute path to this directory.
#
# This file is self-contained: `add_subdirectory()` into this directory
# builds pty.c (found next to it) as the `archpty` target automatically.

cmake_minimum_required(VERSION 3.22.1)
project(archpty C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(archpty SHARED
    pty.c
)

find_library(log-lib log)

target_link_libraries(archpty
    ${log-lib}
)

target_compile_options(archpty PRIVATE
    -Wall
    -Wextra
    -O2
)
