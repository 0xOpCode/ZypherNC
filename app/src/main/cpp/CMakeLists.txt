cmake_minimum_required(VERSION 3.22.1)
project(zypher_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(zypher_native SHARED
    native_hook.cpp
)

target_compile_options(zypher_native PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -fno-exceptions
    -fno-rtti
    -ffunction-sections
    -fdata-sections
)

target_link_options(zypher_native PRIVATE
    -Wl,--strip-all
    -Wl,--gc-sections
    -Wl,--icf=all
)

target_link_libraries(zypher_native
    dl
)
