cmake_minimum_required(VERSION 3.22.1)
project(wuwa-zerofg-integration LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Pinned upstream Android host: Vulkan/AHardwareBuffer/ZeroFG native pipeline.
get_filename_component(
    ZEROFG_ANDROID_ROOT
    "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/zeroFG-Android"
    ABSOLUTE
)
set(ZEROFG_NATIVE_CMAKE "${ZEROFG_ANDROID_ROOT}/app/src/main/cpp/CMakeLists.txt")
if(NOT EXISTS "${ZEROFG_NATIVE_CMAKE}")
    message(FATAL_ERROR "ZeroFG Android submodule missing; run git submodule update --init --recursive")
endif()

add_subdirectory("${ZEROFG_ANDROID_ROOT}/app/src/main/cpp" zeroFG-Android-native)
set_target_properties(lsfg-android PROPERTIES OUTPUT_NAME "zerofg_android")
