cmake_minimum_required(VERSION 3.22.1)
project(gamesub_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(GAMESUB_BUILD_HOST_TEST "Build standalone test_engine executable" OFF)
option(GAMESUB_HAS_CHIAKI "Link chiaki-ng audio-only streaming (arm64-v8a only)" OFF)

# chiaki 静态库与头文件的安装目录，由 scripts/build_android_deps.sh 生成
set(CHIAKI_DIST_DIR "" CACHE PATH "chiaki-android dist dir (static libs + headers)")

# 仅 arm64-v8a 接入 chiaki；其余 ABI 用 bridge 里的 stub 实现
set(GS_CHIAKI_ENABLED OFF)
if(GAMESUB_HAS_CHIAKI AND ANDROID_ABI STREQUAL "arm64-v8a")
    if(NOT CHIAKI_DIST_DIR OR NOT EXISTS "${CHIAKI_DIST_DIR}/include/chiaki/session.h")
        message(FATAL_ERROR "GAMESUB_HAS_CHIAKI=ON 需要有效的 CHIAKI_DIST_DIR（含 include/chiaki/session.h）")
    endif()
    set(GS_CHIAKI_ENABLED ON)
endif()

set(GAMESUB_CORE_SOURCES
    audfprint_extractor.cpp
    fp_index.cpp
    mic_array_dsp.cpp
    spectral_denoiser.cpp
    conversation_engine.cpp
    police_matcher.cpp
    tracker.cpp
    recognition_session.cpp
)

if(ANDROID AND NOT GAMESUB_BUILD_HOST_TEST)
    add_library(gamesub_engine SHARED
        ${GAMESUB_CORE_SOURCES}
        engine_jni.cpp
        chiaki_bridge.cpp
    )
    target_compile_options(gamesub_engine PRIVATE -O3 -fno-math-errno -Wall -Wextra)
    target_link_options(gamesub_engine PRIVATE "-Wl,-z,max-page-size=16384")
    find_library(log-lib log)
    find_library(z-lib z)
    target_link_libraries(gamesub_engine ${log-lib} ${z-lib})

    if(GS_CHIAKI_ENABLED)
        target_compile_definitions(gamesub_engine PRIVATE GAMESUB_HAS_CHIAKI=1)
        target_include_directories(gamesub_engine PRIVATE
            "${CHIAKI_DIST_DIR}/include"
            "${CHIAKI_DIST_DIR}/include/chiaki/protobuf"
        )
        # chiaki-lib 及其依赖均为交叉编译出的静态库，按固定顺序链接
        set(GS_CHIAKI_LIBS chiaki protobuf-nanopb jerasure gf_complete opus curl json-c
            miniupnpc event_core event_extra event_pthreads ssl crypto)
        foreach(lib IN LISTS GS_CHIAKI_LIBS)
            if(NOT EXISTS "${CHIAKI_DIST_DIR}/lib/lib${lib}.a")
                message(FATAL_ERROR "缺少 chiaki 静态库: lib${lib}.a")
            endif()
            target_link_libraries(gamesub_engine "${CHIAKI_DIST_DIR}/lib/lib${lib}.a")
        endforeach()
        target_link_libraries(gamesub_engine ${z-lib} ${log-lib} dl) # chiaki 所需的系统库（pthread 在 libc 中）
    endif()
else()
    add_library(gamesub_core STATIC ${GAMESUB_CORE_SOURCES})
    if(ANDROID)
        target_compile_options(gamesub_core PRIVATE -O2 -fno-math-errno -Wall -Wextra)
        find_library(log-lib log)
        find_library(z-lib z)
        target_link_libraries(gamesub_core PRIVATE ${log-lib} ${z-lib})
    else()
        find_package(ZLIB QUIET)
        if(ZLIB_FOUND)
            target_link_libraries(gamesub_core PRIVATE ZLIB::ZLIB)
        else()
            target_compile_definitions(gamesub_core PRIVATE GAMESUB_NO_ZLIB=1)
        endif()
        if(NOT MSVC)
            target_compile_options(gamesub_core PRIVATE -O2 -Wall -Wextra)
        endif()
    endif()
    add_executable(test_engine host_test.cpp)
    target_link_libraries(test_engine PRIVATE gamesub_core)
    if(NOT ANDROID AND NOT MSVC)
        target_link_libraries(test_engine PRIVATE pthread)
    endif()
endif()
