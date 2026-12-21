cmake_minimum_required(VERSION 3.22.1)
project("orchestella_gles" C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_program(DESKTOP_GLSLC glslc
    HINTS "${CMAKE_ANDROID_NDK}/shader-tools/${ANDROID_HOST_TAG}"
          "${CMAKE_ANDROID_NDK}/shader-tools/windows-x86_64"
          "${CMAKE_ANDROID_NDK}/shader-tools/linux-x86_64"
          "${CMAKE_ANDROID_NDK}/shader-tools/darwin-x86_64"
    REQUIRED)
add_custom_command(OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/desktop_blend_spv.inc"
    COMMAND "${DESKTOP_GLSLC}" -O --target-env=vulkan1.0 -mfmt=num
            "${CMAKE_CURRENT_SOURCE_DIR}/graphics/desktop_blend.comp"
            -o "${CMAKE_CURRENT_BINARY_DIR}/desktop_blend_spv.inc"
    DEPENDS graphics/desktop_blend.comp VERBATIM)

add_library(orchestella_gles SHARED
    native_gles_presenter.cpp
    graphics/native_gles_presenter.cpp
    graphics/host_compositor.cpp
    graphics/desktop_blend.cpp
    "${CMAKE_CURRENT_BINARY_DIR}/desktop_blend_spv.inc"
    uml_ahb_compositor_jni.cpp
)

target_include_directories(orchestella_gles PRIVATE
    ${CMAKE_CURRENT_BINARY_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/graphics
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/uml-vk-host
)

target_link_options(orchestella_gles PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(orchestella_gles
    android
    dl
    EGL
    GLESv3
    log
)

# Ticket 57: In-process VirGL 3D acceleration engine
add_library(virglrenderer SHARED
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/src/virgl_android_gl_loader.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/src/virgl_memory_quota.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/src/virglrenderer.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/src/virgl_jni_bridge.cpp
)

target_include_directories(virglrenderer PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/virglrenderer/include/drm
)

target_link_options(virglrenderer PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-static-libstdc++"
)

target_link_libraries(virglrenderer
    EGL
    GLESv3
    log
    m
)

# W3-01: Standalone UML host PTY + control-pipe spawner and reaper JNI
add_library(orchestella_uml_pty SHARED
    uml_pty_jni.cpp
)

target_link_options(orchestella_uml_pty PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(orchestella_uml_pty
    log
)

# W04.10: Zero-copy UML host SHM mmap + acquire-ordered header reader JNI
add_library(orchestella_uml_shm SHARED
    uml_shm_jni.cpp
)

target_link_options(orchestella_uml_shm PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(orchestella_uml_shm
    log
)

# Explicit internal or preview builds only. Standalone, position-independent Linux
# executables packaged as native libraries for installation in nativeLibraryDir.
# They have no dynamic loader. musl's rcrt1 handles Lua's relative relocations.
if(ANDROID_ABI STREQUAL "arm64-v8a" AND
   ((ORCHESTELLA_COMPAT_LAB AND CMAKE_BUILD_TYPE STREQUAL "Debug") OR
    (ORCHESTELLA_COMPAT_PREVIEW AND CMAKE_BUILD_TYPE MATCHES "^(Release|RelWithDebInfo)$")))
    foreach(tool IN ITEMS compat wc)
        add_library(orchestella_${tool} SHARED ../../debug/cpp/${tool}.c)
        target_compile_options(orchestella_${tool} PRIVATE
            -O2 -Wall -Wextra -Werror -ffreestanding -fstack-protector-strong
            -mstack-protector-guard=global
            -fvisibility=hidden -mbranch-protection=standard
        )
        target_link_options(orchestella_${tool} PRIVATE
            -nostdlib -Wl,-e,_start,--as-needed,-z,defs,-z,max-page-size=16384
        )
    endforeach()
    include(../../debug/cpp/userland.cmake)
    include(../../debug/cpp/vulkan/plot.cmake)
endif()

