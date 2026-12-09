cmake_minimum_required(VERSION 3.22.1)
project(lumen_superres_native LANGUAGES CXX)

add_library(
    lumen_superres_native
    SHARED
    superres_native.cpp
)

target_compile_options(lumen_superres_native PRIVATE -O3 -fno-exceptions -fno-rtti)

find_library(log-lib log)

target_link_libraries(
    lumen_superres_native
    ${log-lib}
)
