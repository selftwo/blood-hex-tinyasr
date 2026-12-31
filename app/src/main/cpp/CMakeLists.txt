cmake_minimum_required(VERSION 3.22)
project(hextinyasr LANGUAGES C)

set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
add_compile_options(-O3 -fvisibility=hidden -ffunction-sections -fdata-sections)

# Telegram TinyASR static library (built from Rust with --features c-api for aarch64-linux-android)
add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_LIST_DIR}/tinyasr/lib/${ANDROID_ABI}/libtinyasr.a"
)

# Blood 0.0.28 core shared library (built with --target android-arm64 --emit cdylib)
add_library(hexblood SHARED IMPORTED)
set_target_properties(hexblood PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_LIST_DIR}/../jniLibs/${ANDROID_ABI}/libhexblood.so"
)

add_library(hextinyasr SHARED hextinyasr_jni.c)
target_include_directories(hextinyasr PRIVATE
    "${CMAKE_CURRENT_LIST_DIR}"
    "${CMAKE_CURRENT_LIST_DIR}/tinyasr/include"
)
target_link_libraries(hextinyasr PRIVATE tinyasr hexblood android log m dl)
target_link_options(hextinyasr PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
)

add_custom_command(TARGET hextinyasr POST_BUILD VERBATIM
    COMMAND ${CMAKE_COMMAND} -DNM=${CMAKE_NM} -DLIB=$<TARGET_FILE:hextinyasr> -P ${CMAKE_CURRENT_LIST_DIR}/check-imports.cmake
)
