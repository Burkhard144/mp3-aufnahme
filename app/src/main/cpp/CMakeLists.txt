cmake_minimum_required(VERSION 3.18.1)
project(mp3enc C)

# LAME 3.100 (MP3-Encoder, LGPL – siehe lame/COPYING)
file(GLOB LAME_SRC ${CMAKE_CURRENT_SOURCE_DIR}/lame/*.c)

add_library(mp3enc SHARED mp3enc.c ${LAME_SRC})
target_include_directories(mp3enc PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_compile_definitions(mp3enc PRIVATE HAVE_CONFIG_H)
target_compile_options(mp3enc PRIVATE -O2 -w)
# 16-KB-Seiten (neuere Android-Geräte)
target_link_options(mp3enc PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(mp3enc m)
