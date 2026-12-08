cmake_minimum_required(VERSION 3.22)
project(bako_core C CXX)

option(BAKO_CORE_BUILD_TESTS "Build runtime/core host property tests" ON)

get_filename_component(BAKO_CORE_REPO_ROOT "${CMAKE_CURRENT_LIST_DIR}/../.." ABSOLUTE)
set(BAKO_LLAMA_CPP_DIR "${BAKO_CORE_REPO_ROOT}/third_party/llama.cpp"
    CACHE PATH "Path to third_party/llama.cpp source directory")

if (NOT TARGET llama)
    if (NOT EXISTS "${BAKO_LLAMA_CPP_DIR}/CMakeLists.txt")
        message(FATAL_ERROR
            "third_party/llama.cpp not found at '${BAKO_LLAMA_CPP_DIR}'. "
            "Run 'git submodule update --init third_party/llama.cpp' or pass -DBAKO_LLAMA_CPP_DIR=<path>.")
    endif()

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
    set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

    if (APPLE)
        enable_language(OBJC)
        if (NOT DEFINED GGML_METAL)
            set(GGML_METAL ON CACHE BOOL "" FORCE)
        endif()
        if (GGML_METAL AND NOT DEFINED GGML_METAL_EMBED_LIBRARY)
            set(GGML_METAL_EMBED_LIBRARY ON CACHE BOOL "" FORCE)
        endif()
    endif()

    add_subdirectory("${BAKO_LLAMA_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)
endif()

add_library(bako_core STATIC
    src/LlamaChatSession.cpp
    src/LlamaEmbeddingSession.cpp
    src/DecisionSession.cpp
    src/decision_backend.cpp
)
add_library(bako::core ALIAS bako_core)

target_compile_features(bako_core PUBLIC cxx_std_17)
target_include_directories(bako_core
    PUBLIC
        "${CMAKE_CURRENT_LIST_DIR}/include"
    PRIVATE
        "${BAKO_LLAMA_CPP_DIR}/include"
        "${BAKO_LLAMA_CPP_DIR}/ggml/include"
        "${BAKO_LLAMA_CPP_DIR}/vendor/nlohmann"
)

if (NOT MSVC)
    target_compile_options(bako_core PRIVATE "-ffile-prefix-map=${BAKO_CORE_REPO_ROOT}=.")
endif()

if (TARGET mtmd)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_MTMD=1)
    target_include_directories(bako_core PRIVATE "${BAKO_LLAMA_CPP_DIR}/tools/mtmd")
    target_link_libraries(bako_core PUBLIC mtmd)
endif()

if (TARGET ggml-metal OR GGML_METAL)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_METAL=1)
endif()
if (OMNI_LLAMA_KLEIDIAI OR GGML_CPU_KLEIDIAI)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_KLEIDIAI=1)
endif()
if (OMNI_LLAMA_VULKAN OR GGML_VULKAN)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_VULKAN=1)
endif()
if (OMNI_LLAMA_OPENCL OR GGML_OPENCL)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_OPENCL=1)
endif()
if (OMNI_LLAMA_HEXAGON OR GGML_HEXAGON)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HAS_HEXAGON=1)
endif()
if (OMNI_LLAMA_HEXAGON_PREBUILT)
    target_compile_definitions(bako_core PRIVATE OMNI_LLAMA_HEXAGON_PREBUILT=1)
endif()

target_link_libraries(bako_core PUBLIC llama ggml)
if (ANDROID)
    target_link_libraries(bako_core PRIVATE log dl)
endif()

if (BAKO_CORE_BUILD_TESTS AND NOT CMAKE_CROSSCOMPILING)
    add_executable(bako_core_plan_test tests/LlamaRuntimePlanPropertyTest.cpp)
    target_compile_features(bako_core_plan_test PRIVATE cxx_std_17)
    target_include_directories(bako_core_plan_test PRIVATE "${CMAKE_CURRENT_LIST_DIR}/include")
endif()
