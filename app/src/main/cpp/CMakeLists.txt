cmake_minimum_required(VERSION 3.22.1)
project(carplay_audio LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Fetch Google Oboe cleanly during GitHub Actions / local NDK builds
include(FetchContent)
FetchContent_Declare(
    oboe
    GIT_REPOSITORY https://github.com/google/oboe.git
    GIT_TAG 1.9.3
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(oboe)

add_library(carplay_audio SHARED
    OboeThreeChannelEngine.cpp
    CarPlayAudioJni.cpp
)

# Safe portable ARMv7 NEON flags (NO strict -mcpu=cortex-a7)
if(${ANDROID_ABI} STREQUAL "armeabi-v7a")
    target_compile_options(carplay_audio PRIVATE
        -march=armv7-a
        -mfpu=neon
        -O3
        -fvisibility=hidden
        -ffast-math
    )
elseif(${ANDROID_ABI} STREQUAL "arm64-v8a")
    target_compile_options(carplay_audio PRIVATE
        -O3
        -fvisibility=hidden
        -ffast-math
    )
else()
    target_compile_options(carplay_audio PRIVATE
        -O3
        -fvisibility=hidden
    )
endif()

# Disable hot-path verbose logging by default to avoid Android 8.1 logd audio jitter
target_compile_definitions(carplay_audio PRIVATE
    ENABLE_HOT_LOGS=0
)

target_link_libraries(carplay_audio
    oboe
    log
    OpenSLES
    android
)
