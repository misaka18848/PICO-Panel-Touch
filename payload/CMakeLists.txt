cmake_minimum_required(VERSION 3.22)
project(panelhook LANGUAGES C)

add_library(panelhook SHARED panelhook.c)
set_target_properties(panelhook PROPERTIES
    OUTPUT_NAME "panelhook"
    PREFIX "lib")
target_compile_options(panelhook PRIVATE
    -O2 -fPIC -Wall -Wextra -Wno-unused-parameter)
target_link_options(panelhook PRIVATE "-s")
target_link_libraries(panelhook PRIVATE log dl)
