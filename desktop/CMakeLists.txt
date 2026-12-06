cmake_minimum_required(VERSION 3.22)
project(bako_desktop C CXX)

if (APPLE)
    enable_language(OBJC)
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

get_filename_component(BAKO_REPO_ROOT "${CMAKE_CURRENT_LIST_DIR}/.." ABSOLUTE)
set(BAKO_LLAMA_CPP_DIR "${BAKO_REPO_ROOT}/third_party/llama.cpp"
    CACHE PATH "Path to third_party/llama.cpp source directory")

# Configure llama.cpp / ggml options before adding runtime/core
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

if (APPLE)
    set(GGML_METAL ON CACHE BOOL "" FORCE)
    set(GGML_METAL_EMBED_LIBRARY ON CACHE BOOL "" FORCE)
    set(GGML_ACCELERATE ON CACHE BOOL "" FORCE)
endif()

set(BAKO_CORE_BUILD_TESTS ON CACHE BOOL "" FORCE)
add_subdirectory("${BAKO_REPO_ROOT}/runtime/core" "${CMAKE_CURRENT_BINARY_DIR}/bako_core")

# Ensure ggml/llama targets always compile with -O3 even in Debug builds.
foreach(opt_target ggml-base ggml-cpu ggml llama ggml-metal ggml-blas)
    if (TARGET ${opt_target} AND NOT MSVC)
        target_compile_options(${opt_target} PRIVATE -O3)
    endif()
endforeach()

add_executable(bako-desktop
    src/main.cpp
    src/WorkspaceOps.cpp
    src/McpHandler.cpp
    src/HttpServer.cpp
)

target_compile_features(bako-desktop PRIVATE cxx_std_17)
target_include_directories(bako-desktop PRIVATE
    "${CMAKE_CURRENT_LIST_DIR}/src"
    "${BAKO_LLAMA_CPP_DIR}/vendor/nlohmann"
)
if (NOT MSVC)
    target_compile_options(bako-desktop PRIVATE -Wall -Wextra "-ffile-prefix-map=${BAKO_REPO_ROOT}=.")
endif()

target_link_libraries(bako-desktop PRIVATE bako_core)

if (APPLE)
    find_library(APPLE_FOUNDATION Foundation REQUIRED)
    find_library(APPLE_METAL Metal REQUIRED)
    find_library(APPLE_METALKIT MetalKit REQUIRED)
    find_library(APPLE_ACCELERATE Accelerate REQUIRED)
    target_link_libraries(bako-desktop PRIVATE
        ${APPLE_FOUNDATION}
        ${APPLE_METAL}
        ${APPLE_METALKIT}
        ${APPLE_ACCELERATE}
    )
endif()
