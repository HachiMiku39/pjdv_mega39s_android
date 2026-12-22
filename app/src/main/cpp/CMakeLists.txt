cmake_minimum_required(VERSION 3.22)
project(pjdv_preview LANGUAGES C CXX)

file(GLOB sdk_shader_dirs "${CMAKE_ANDROID_NDK}/shader-tools/*")
find_program(GLSLC glslc HINTS ${sdk_shader_dirs} NO_CMAKE_FIND_ROOT_PATH REQUIRED)
set(shader_headers)
foreach(shader fullscreen.vert scene.frag present.frag)
    set(output "${CMAKE_CURRENT_BINARY_DIR}/${shader}.h")
    add_custom_command(OUTPUT "${output}"
        COMMAND "${GLSLC}" --target-env=vulkan1.0 -O -mfmt=c
                "${CMAKE_CURRENT_SOURCE_DIR}/${shader}" -o "${output}"
        DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/${shader}" VERBATIM)
    list(APPEND shader_headers "${output}")
endforeach()
set(cache_fingerprint "${CMAKE_CURRENT_BINARY_DIR}/cache-fingerprint.h")
set(cache_layout_sources Renderer.cpp GuestWindowImages.cpp GuestWindowImages.h GuestSpriteGpuDraw.cpp
    GuestSpriteGeometry.hpp GuestSpriteTextures.hpp GuestSpriteShaders.h GuestSpriteShaders.cpp
    ../java/org/pjdv/android/GuestSpriteShaderStore.java
    ../../../../tools/shaders/translate-sprite.py ../../../../tools/shaders/TranslateOne.java)
add_custom_command(OUTPUT "${cache_fingerprint}"
    COMMAND ${CMAKE_COMMAND} "-DOBJ=${CMAKE_CURRENT_BINARY_DIR}" "-DHOST=${CMAKE_CURRENT_SOURCE_DIR}" "-DSOURCES=${cache_layout_sources}"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/cache-fingerprint.cmake"
    DEPENDS ${shader_headers} ${cache_layout_sources} cache-fingerprint.cmake VERBATIM)
add_library(pjdv_preview SHARED Session.cpp Renderer.cpp GuestSpriteShaders.cpp GuestSpriteGpuDraw.cpp nvn_texture/nvn/nvn_tex.c nvn_texture/tex/nvn_deswizzle.c GuestWindowImages.cpp PipelineDiskCache.cpp ${shader_headers} "${cache_fingerprint}")
target_include_directories(pjdv_preview PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_features(pjdv_preview PRIVATE cxx_std_17)
target_compile_options(pjdv_preview PRIVATE -Wall -Wextra -Wno-missing-field-initializers)
target_link_options(pjdv_preview PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(pjdv_preview PRIVATE android log vulkan z)

# tools/guest-bootstrap/prepare.py installs the pinned ARM64 engine outside the checkout.
set(default_guest_deps "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../PJDV-Android-Tools/guest-unicorn")
if(DEFINED ENV{PJDV_GUEST_DEPS})
    set(default_guest_deps "$ENV{PJDV_GUEST_DEPS}")
endif()
set(PJDV_GUEST_DEPS "${default_guest_deps}" CACHE PATH "Prepared Unicorn + LZ4 directory")
if(NOT EXISTS "${PJDV_GUEST_DEPS}/lib/libunicorn.a")
    message(FATAL_ERROR "Prepare the guest CPU dependency with tools/guest-bootstrap/prepare.py or set PJDV_GUEST_DEPS.")
endif()
enable_language(C)
add_library(pjdv_bootstrap SHARED GuestBootstrap.cpp "${PJDV_GUEST_DEPS}/include/lz4.c")
target_include_directories(pjdv_bootstrap PRIVATE "${PJDV_GUEST_DEPS}/include")
target_compile_features(pjdv_bootstrap PRIVATE cxx_std_17)
target_link_options(pjdv_bootstrap PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL")
target_link_libraries(pjdv_bootstrap PRIVATE pjdv_preview "${PJDV_GUEST_DEPS}/lib/libunicorn.a" m log)

# Compile only the bundled RAR readers. libarchive never writes to the filesystem.
set(MOD_RAR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/ModRAR")
file(GLOB mod_rar_sources CONFIGURE_DEPENDS "${MOD_RAR_DIR}/src/archive*.c")
add_library(pjdv_rar SHARED ModRar.c ${mod_rar_sources})
target_compile_definitions(pjdv_rar PRIVATE PLATFORM_CONFIG_H="android_config.h")
target_include_directories(pjdv_rar PRIVATE "${MOD_RAR_DIR}" "${MOD_RAR_DIR}/include" "${MOD_RAR_DIR}/src")
target_compile_options(pjdv_rar PRIVATE -fvisibility=hidden -Werror=implicit-function-declaration)
target_link_options(pjdv_rar PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(pjdv_rar PRIVATE z)
