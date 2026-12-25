cmake_minimum_required(VERSION 3.22)
project(gtavi_cli LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(ANDROID)
    message(FATAL_ERROR "This project builds the desktop CLI, not the Android app.")
endif()
find_package(ZLIB REQUIRED) # Police WVT1/SPF1 templates are compressed.
find_package(Threads REQUIRED)
add_subdirectory(../app/src/main/cpp native)
add_executable(gtavi_pcm_engine pcm_engine.cpp)
target_include_directories(gtavi_pcm_engine PRIVATE ../app/src/main/cpp)
target_link_libraries(gtavi_pcm_engine PRIVATE gamesub_core Threads::Threads ZLIB::ZLIB)
if(NOT MSVC)
    target_compile_options(gtavi_pcm_engine PRIVATE -Wall -Wextra)
endif()
enable_testing()
add_test(NAME native_bench_suite COMMAND test_engine bench_suite)
find_package(Python3 COMPONENTS Interpreter REQUIRED)
add_test(NAME cli_tests
    COMMAND ${CMAKE_COMMAND} -E env GTAVI_ENGINE=$<TARGET_FILE:gtavi_pcm_engine>
    ${Python3_EXECUTABLE} -m unittest discover -s ${CMAKE_CURRENT_SOURCE_DIR}/tests -v)
