cmake_minimum_required(VERSION 3.22.1)
project(lumen_cleanshot_native LANGUAGES CXX)

add_library(
    lumen_cleanshot_native
    SHARED
    cleanshot_native.cpp
)

target_compile_options(lumen_cleanshot_native PRIVATE -O3 -fno-exceptions -fno-rtti)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(
    lumen_cleanshot_native
    ${jnigraphics-lib}
    ${log-lib}
)
