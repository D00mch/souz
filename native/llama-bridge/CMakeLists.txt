cmake_minimum_required(VERSION 3.21)
project(souz_llama_bridge C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_WEBUI OFF CACHE BOOL "" FORCE)
if(WIN32)
    set(GGML_METAL OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_AVX OFF CACHE BOOL "" FORCE)
    set(GGML_AVX2 OFF CACHE BOOL "" FORCE)
    set(GGML_F16C OFF CACHE BOOL "" FORCE)
    set(GGML_FMA OFF CACHE BOOL "" FORCE)
    set(GGML_BMI2 OFF CACHE BOOL "" FORCE)
else()
    set(GGML_METAL ON CACHE BOOL "" FORCE)
endif()

set(
    LLAMA_CPP_SOURCE_DIR
    "${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/llama.cpp"
    CACHE PATH
    "Path to a llama.cpp source checkout"
)
get_filename_component(LLAMA_CPP_SOURCE_DIR "${LLAMA_CPP_SOURCE_DIR}" ABSOLUTE)

if(NOT EXISTS "${LLAMA_CPP_SOURCE_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "LLAMA_CPP_SOURCE_DIR must point to a llama.cpp checkout: ${LLAMA_CPP_SOURCE_DIR}")
endif()

if(WIN32 AND CMAKE_CXX_COMPILER_ID MATCHES "Clang")
    add_compile_options(
        "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=native/llama-bridge"
        "-ffile-prefix-map=${LLAMA_CPP_SOURCE_DIR}=llama.cpp"
    )
endif()

add_subdirectory("${LLAMA_CPP_SOURCE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp")
if(NOT DEFINED LLAMA_INSTALL_VERSION)
    set(LLAMA_INSTALL_VERSION "0.0.0")
endif()
add_subdirectory("${LLAMA_CPP_SOURCE_DIR}/tools/mtmd" "${CMAKE_CURRENT_BINARY_DIR}/mtmd")

add_library(souz_llama_bridge SHARED
    include/souz_llama_bridge.h
    src/souz_llama_bridge.cpp
)

target_include_directories(souz_llama_bridge
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${LLAMA_CPP_SOURCE_DIR}/include
        ${LLAMA_CPP_SOURCE_DIR}/ggml/include
        ${LLAMA_CPP_SOURCE_DIR}/tools/mtmd
        ${LLAMA_CPP_SOURCE_DIR}/vendor
)

target_link_libraries(souz_llama_bridge PRIVATE llama mtmd)

if(WIN32)
    set_target_properties(souz_llama_bridge PROPERTIES
        PREFIX ""
        RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin"
    )
    if(MINGW)
        target_link_options(souz_llama_bridge PRIVATE -static)
        if(CMAKE_CXX_COMPILER_ID MATCHES "Clang")
            # This pinned upstream needs the C runtime declarations with MinGW's libc++ headers.
            target_compile_options(llama PRIVATE -include cstdlib)
        endif()
    endif()
endif()

set_target_properties(souz_llama_bridge PROPERTIES
    OUTPUT_NAME "souz_llama_bridge"
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin
)
