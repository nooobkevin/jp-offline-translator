cmake_minimum_required(VERSION 3.31)
project(jptranslator LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

include(FetchContent)
FetchContent_Declare(vulkan_headers
    URL https://codeload.github.com/KhronosGroup/Vulkan-Headers/tar.gz/refs/tags/v1.4.350
    URL_HASH SHA256=6dd105e5cc7ddab6e7b611ae2c1872740d1727557cc8bf9daf13d6de1e4b3999
)
FetchContent_Declare(SPIRV-Headers
    URL https://codeload.github.com/KhronosGroup/SPIRV-Headers/tar.gz/refs/tags/vulkan-sdk-1.4.350.0
    URL_HASH SHA256=9905d9341f20388adb852c77dd982f2c4d539fd68e6c1f1bcebf034715f2d1d5
    OVERRIDE_FIND_PACKAGE
)
set(VULKAN_HEADERS_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
set(SPIRV_HEADERS_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(vulkan_headers SPIRV-Headers)
file(GLOB ndk_shader_tools "${CMAKE_ANDROID_NDK}/shader-tools/*")
find_program(ndk_glslc glslc PATHS ${ndk_shader_tools} NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
set(Vulkan_GLSLC_EXECUTABLE "${ndk_glslc}" CACHE FILEPATH "" FORCE)
set(Vulkan_INCLUDE_DIR "${vulkan_headers_SOURCE_DIR}/include" CACHE PATH "" FORCE)
set(GGML_VULKAN ON CACHE BOOL "" FORCE)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8.6-a+dotprod+i8mm+nosve+nosve2" CACHE STRING "" FORCE)
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
    foreach(feature AVX AVX_VNNI AVX2 BMI2 FMA F16C SSE42)
        set(GGML_${feature} OFF CACHE BOOL "" FORCE)
    endforeach()
endif()

add_subdirectory(../../../../third_party/llama.cpp llama.cpp EXCLUDE_FROM_ALL)
include(repack-loader-patch.cmake)
get_filename_component(llama_root "../../../../third_party/llama.cpp" ABSOLUTE)
hymt_patch_repack_loader("${llama_root}")
add_library(jptranslator SHARED translator.cpp)
target_link_libraries(jptranslator PRIVATE llama log)
