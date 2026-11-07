cmake_minimum_required(VERSION 3.22)
project(mpvbridge C)
# libmpv is NOT linked: it is dlopen()ed at runtime from the Termux prefix (mpv 0.41.0-8+).
add_library(mpvbridge SHARED mpvbridge.c)
target_include_directories(mpvbridge PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(mpvbridge log dl android)
