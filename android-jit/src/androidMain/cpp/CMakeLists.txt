cmake_minimum_required(VERSION 3.22.1)
project(jitdynamo_android LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS ON)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(DYNAMO_BRIDGE_ARCH_SRC bridge_arm64_v8a.c)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(DYNAMO_BRIDGE_ARCH_SRC bridge_armeabi_v7a.c)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(DYNAMO_BRIDGE_ARCH_SRC bridge_x86_64.c)
elseif(ANDROID_ABI STREQUAL "x86")
    set(DYNAMO_BRIDGE_ARCH_SRC bridge_x86.c)
else()
    message(FATAL_ERROR "Unsupported ANDROID_ABI for jitdynamo_android: ${ANDROID_ABI}")
endif()

add_library(jitdynamo_android SHARED
    dynamo_android_bridge.c
    ${DYNAMO_BRIDGE_ARCH_SRC}
)

target_include_directories(jitdynamo_android PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_definitions(jitdynamo_android PRIVATE _GNU_SOURCE)
target_compile_options(jitdynamo_android PRIVATE
    -O2
    -Wall
    -Wextra
    -Werror=implicit-function-declaration
    -fvisibility=hidden
)

target_link_libraries(jitdynamo_android PRIVATE m)
if(ANDROID)
    target_link_libraries(jitdynamo_android PRIVATE log)
endif()

target_link_options(jitdynamo_android PRIVATE "-Wl,-z,max-page-size=16384")
