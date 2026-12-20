# Keep the Android renderer separate from the static Linux executables.
# Compile both shaders from source using the same pinned NDK as the APK.
file(GLOB shader_dirs LIST_DIRECTORIES true "${CMAKE_ANDROID_NDK}/shader-tools/*")
find_program(compat_glslc NAMES glslc HINTS ${shader_dirs} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
add_library(orchestella_vkplot SHARED "${CMAKE_CURRENT_LIST_DIR}/plot.cpp")
foreach(stage IN ITEMS vert frag)
    set(source "${CMAKE_CURRENT_LIST_DIR}/plot.${stage}")
    set(header "${CMAKE_CURRENT_BINARY_DIR}/plot.${stage}.inc")
    add_custom_command(OUTPUT "${header}"
        COMMAND "${compat_glslc}" -O -Werror -mfmt=num "${source}" -o "${header}"
        DEPENDS "${source}" VERBATIM)
    target_sources(orchestella_vkplot PRIVATE "${header}")
endforeach()
target_include_directories(orchestella_vkplot PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_options(orchestella_vkplot PRIVATE -Wall -Wextra -Werror -Wno-missing-field-initializers -fvisibility=hidden)
target_link_options(orchestella_vkplot PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(orchestella_vkplot PRIVATE android vulkan)
