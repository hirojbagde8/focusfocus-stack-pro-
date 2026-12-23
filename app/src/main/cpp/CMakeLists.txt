cmake_minimum_required(VERSION 3.22.1)
project(focusstack CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(focusstack SHARED focus_stacker.cpp photo_editor.cpp preview_analysis.cpp jni_bridge.cpp)
target_compile_options(focusstack PRIVATE -O3 -ffast-math -fno-finite-math-only -Wall -fvisibility=hidden)
target_link_libraries(focusstack jnigraphics log)
