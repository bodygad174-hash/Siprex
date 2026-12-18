cmake_minimum_required(VERSION 3.22.1)
project(siprex_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# To enable genuine on-device GGUF inference with Android NDK:
# 1. Clone https://github.com/ggerganov/llama.cpp into app/src/main/cpp/llama.cpp
# 2. Uncomment add_subdirectory(llama.cpp) and target_link_libraries(siprex_llama PRIVATE llama)
# 3. Enable externalNativeBuild { cmake { path("src/main/cpp/CMakeLists.txt") } } in app/build.gradle.kts

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    add_subdirectory(llama.cpp)
    add_library(siprex_llama SHARED siprex_llama_jni.cpp)
    target_link_libraries(siprex_llama PRIVATE llama log android)
    target_compile_definitions(siprex_llama PRIVATE SIPREX_HAS_LLAMA_CPP=1)
else()
    add_library(siprex_llama SHARED siprex_llama_jni.cpp)
    target_link_libraries(siprex_llama PRIVATE log android)
endif()
