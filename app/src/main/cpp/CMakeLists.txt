cmake_minimum_required(VERSION 3.22.1)
project(siprex_llama VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Pinned official ggml-org/llama.cpp revision:
# Tag: v1.2.0 | Commit: 7b923e60af99239b876f33c192b736623ab573cf
set(SIPREX_LLAMA_CPP_TAG "v1.2.0")
set(SIPREX_LLAMA_CPP_COMMIT "7b923e60af99239b876f33c192b736623ab573cf")
set(LLAMA_SRC "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(NOT EXISTS "${LLAMA_SRC}/CMakeLists.txt")
    message(FATAL_ERROR "Pinned llama.cpp source missing at ${LLAMA_SRC}. Expected ${SIPREX_LLAMA_CPP_TAG} (${SIPREX_LLAMA_CPP_COMMIT}).")
endif()

# Android cross-compilation options following official llama.cpp docs/android.md
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
set(LLAMA_TESTS_INSTALL OFF CACHE BOOL "" FORCE)
set(LLAMA_TOOLS_INSTALL OFF CACHE BOOL "" FORCE)

if(DEFINED ANDROID_ABI)
    message(STATUS "Siprex native build targeting ABI: ${ANDROID_ABI}")
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_SYSTEM_ARCH "ARM" CACHE STRING "" FORCE)
    endif()
endif()

add_subdirectory("${LLAMA_SRC}" "${CMAKE_CURRENT_BINARY_DIR}/llama-build" EXCLUDE_FROM_ALL)

add_library(siprex_llama SHARED siprex_llama_jni.cpp)

target_include_directories(siprex_llama PRIVATE
    "${LLAMA_SRC}/include"
    "${LLAMA_SRC}/ggml/include"
)

target_compile_definitions(siprex_llama PRIVATE
    SIPREX_HAS_LLAMA_CPP=1
    SIPREX_LLAMA_CPP_TAG="${SIPREX_LLAMA_CPP_TAG}"
    SIPREX_LLAMA_CPP_COMMIT="${SIPREX_LLAMA_CPP_COMMIT}"
)

target_compile_options(siprex_llama PRIVATE
    -O3
    -fvisibility=hidden
    -Wall
    -Wextra
)

target_link_libraries(siprex_llama PRIVATE
    llama
    log
    android
)
