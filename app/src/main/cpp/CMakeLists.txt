cmake_minimum_required(VERSION 3.22.1)
project(zypher_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(zypher_native SHARED
    native_hook.cpp
)

target_link_options(zypher_native PRIVATE
    -Wl,--gc-sections
)

find_library(log-lib log)

target_link_libraries(zypher_native
    ${log-lib}
    dl
)
