cmake_minimum_required(VERSION 3.22)
project(panel_touch_zygisk LANGUAGES CXX)

if(NOT ZYGISK_OUTPUT_NAME)
    set(ZYGISK_OUTPUT_NAME "arm64-v8a")
endif()

add_library(panel_touch_zygisk SHARED module.cpp)
set_target_properties(panel_touch_zygisk PROPERTIES
    OUTPUT_NAME "${ZYGISK_OUTPUT_NAME}"
    PREFIX "")
target_compile_options(panel_touch_zygisk PRIVATE
    -O2 -fPIC -Wall -Wextra -Wno-unused-parameter
    -fno-exceptions -fno-rtti)
target_link_options(panel_touch_zygisk PRIVATE "-s")
target_link_libraries(panel_touch_zygisk PRIVATE log dl)
