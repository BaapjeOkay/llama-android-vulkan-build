cmake_minimum_required(VERSION 3.22.1)
project("malivulkanprobe" LANGUAGES CXX)

add_library(malivulkanprobe SHARED native-lib.cpp)
target_compile_features(malivulkanprobe PRIVATE cxx_std_17)
target_link_libraries(malivulkanprobe PRIVATE log dl)
