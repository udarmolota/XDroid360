# The app's native side (phase 5): libgame.so, the game as an SDL3 application
# (SDL owns the activity, the window, the gamepads and the audio device), on the runtime
# library from android/runtime and Xenia's Vulkan GPU painting into the window; and
# libvkdriverhook.so, part of the private Vulkan loader that runs the game on a Turnip
# build instead of the phone's driver (vulkan_private_loader.c). Built by Gradle
# (android/app/build.gradle), or directly:
#   cmake -G Ninja -S android/app/src/main/cpp -B build/app \
#     -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
#     -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release
cmake_minimum_required(VERSION 3.22)
project(DaoDroidApp C CXX ASM)

if (NOT ANDROID)
    message(FATAL_ERROR "This target is for the Android NDK toolchain.")
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# No C++20 module scanning: on Linux CMake would pick the host's clang-scan-deps, which can't
# read the NDK clang's precompiled headers (as android/runtime already sets).
set(CMAKE_CXX_SCAN_FOR_MODULES OFF)

set(DAO_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../../..)
get_filename_component(DAO_ROOT ${DAO_ROOT} ABSOLUTE)
set(RECOMP ${DAO_ROOT}/recomp)
set(DAO_SRC ${RECOMP}/DAORecomp)

# ---------------------------------------------------------------- SDL3 (shared)

set(SDL_SHARED ON CACHE BOOL "" FORCE)
set(SDL_STATIC OFF CACHE BOOL "" FORCE)
set(SDL_TEST_LIBRARY OFF CACHE BOOL "" FORCE)
set(SDL_TESTS OFF CACHE BOOL "" FORCE)
set(SDL_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SDL_INSTALL OFF CACHE BOOL "" FORCE)
set(SDL_ANDROID_JAR OFF CACHE BOOL "" FORCE)
set(SDL_CAMERA OFF CACHE BOOL "" FORCE)
set(SDL_GPU OFF CACHE BOOL "" FORCE)
set(SDL_RENDER OFF CACHE BOOL "" FORCE)
add_subdirectory(${RECOMP}/thirdparty/SDL ${CMAKE_BINARY_DIR}/sdl)

# DAO_LAUNCHER_ONLY: the launcher APK, without the game library (no translated code needed to
# build it; the game library comes in the player's game package).
option(DAO_LAUNCHER_ONLY "Build only SDL3 and the driver hook (the launcher APK)" OFF)

# ---------------------------------------------------------------- the runtime

if (NOT DAO_LAUNCHER_ONLY)
    add_subdirectory(${DAO_ROOT}/android/runtime ${CMAKE_BINARY_DIR}/runtime)
endif()

# ---------------------------------------------------------------- private Vulkan loader

# liblinkernsbypass (BSD-2-Clause, Billy Laws): linker namespaces for the private loader.
add_library(linkernsbypass STATIC
    linkernsbypass/android_linker_ns.cpp
    linkernsbypass/elf_soname_patcher.cpp)
target_include_directories(linkernsbypass PUBLIC linkernsbypass)
target_compile_options(linkernsbypass PRIVATE -w)
target_link_libraries(linkernsbypass android dl)

# Loaded into the private loader's namespace ahead of the system libvulkan.so copy;
# hands that copy the chosen driver when it looks for the phone's (-z global: it comes
# before libdl for every library in that namespace).
add_library(vkdriverhook SHARED vkdriverhook.c)
target_compile_options(vkdriverhook PRIVATE -fvisibility=hidden -Wall -Wextra)
target_link_options(vkdriverhook PRIVATE -Wl,-z,global -Wl,-z,max-page-size=16384)

# ------------------------------------------------------ Android surface recovery
# Launcher JNI bridge that posts SDL lifecycle events to restore the Vulkan
# presenter after Android replaces the surface during Home / Recents.
# Back on 2026-11-19 (her choice): SDL's own nativePause/nativeResume didn't bring the picture
# back (Xenia and Native stayed black on the S25), so the events go straight into SDL's event
# queue again, as PR #6 did. Google Drive flagged an APK that carried it; VirusTotal's Google
# row has flagged builds without it too.
add_library(xdroid_surface_recovery SHARED surface_recovery.c)
target_link_libraries(xdroid_surface_recovery PRIVATE SDL3::SDL3 log)
target_link_options(xdroid_surface_recovery PRIVATE -Wl,-z,max-page-size=16384)

# ---------------------------------------------------------------- the game library

if (DAO_LAUNCHER_ONLY)
    return()
endif()

set(DAO_FRONT_SOURCES
    ${DAO_SRC}/input/input.cpp
    ${DAO_SRC}/apu/audio_output.cpp
    app_main.cpp
    app_stubs.cpp
    sdl_window.cpp
    virtual_pad_jni.cpp
    keyboard_android.cpp
    cheats_android.cpp
    achievements_android.cpp
    vulkan_private_loader.c
    xdroid360_note.c)
if (NOT XDROID360_PROFILE_BUILD) # the profile build has no generated code to link the game with
add_library(game SHARED ${DAO_FRONT_SOURCES})
target_compile_options(game PRIVATE ${DAO_RUNTIME_OPTIONS})
# The runtime's kernel imports and hooks register through static initializers: the whole
# archive goes in, not only what is referenced.
target_link_libraries(game PRIVATE -Wl,--whole-archive daodroid-runtime -Wl,--no-whole-archive SDL3::SDL3 linkernsbypass android log)
# SDL_main must be visible to SDL's Java side (dlsym); the rest stays hidden.
# -Bsymbolic: FFmpeg's NEON assembly addresses its tables directly (no GOT).
target_link_options(game PRIVATE -Wl,--gc-sections -Wl,-Bsymbolic -Wl,-z,max-page-size=16384)
endif()

# ---------------------------------------------------------------- the DAO profile

# For building the game on the phone (scripts/make_dao_profile.py): the same front end as a
# static library, which the phone links whole with the runtime, the deps and the code it
# translated and compiled itself. Built only on request.
add_library(dao-front STATIC EXCLUDE_FROM_ALL ${DAO_FRONT_SOURCES})
target_compile_options(dao-front PRIVATE ${DAO_RUNTIME_OPTIONS})
target_link_libraries(dao-front PRIVATE daodroid-runtime SDL3::SDL3 linkernsbypass)
# The front end for a game built with Title Update 6 or 7, with the runtime built for it
# (daodroid-runtime-tu: DAO_TU_ONLY): the game build headers it includes (kernel/game_build.h)
# must agree with that runtime's.
add_library(dao-front-tu STATIC EXCLUDE_FROM_ALL ${DAO_FRONT_SOURCES})
target_compile_options(dao-front-tu PRIVATE ${DAO_RUNTIME_OPTIONS} -include ${CMAKE_BINARY_DIR}/tu6_names.h)
target_compile_definitions(dao-front-tu PRIVATE DAO_HAS_TU6=1 DAO_TU_ONLY=1)
target_link_libraries(dao-front-tu PRIVATE daodroid-runtime-tu SDL3::SDL3 linkernsbypass)
