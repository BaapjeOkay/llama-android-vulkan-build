cmake_minimum_required(VERSION 3.22.1)
project("malivulkanprobe" LANGUAGES CXX)

if (NOT DEFINED LLAMA_SRC_DIR OR LLAMA_SRC_DIR STREQUAL "")
    message(FATAL_ERROR "LLAMA_SRC_DIR must point to the llama.cpp b11913 source tree")
endif()

add_library(malivulkanprobe SHARED native-lib.cpp)
target_compile_features(malivulkanprobe PRIVATE cxx_std_17)
target_include_directories(malivulkanprobe PRIVATE
        "${LLAMA_SRC_DIR}/include"
        "${LLAMA_SRC_DIR}/ggml/include"
)
target_link_libraries(malivulkanprobe PRIVATE log dl)
