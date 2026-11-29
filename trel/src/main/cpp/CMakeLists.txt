cmake_minimum_required(VERSION 3.13)
project(trelndk C)
add_library(trelndk SHARED trel_ndk.c)
find_library(log-lib log)
target_link_libraries(trelndk ${log-lib})
# Google Play requires 16 KB-aligned LOAD segments for 64-bit native code (Android 15+ 16 KB page
# devices). NDK r28+ does this by default; older NDKs (AGP 8.5 uses r27) link at 4 KB.
target_link_options(trelndk PRIVATE "-Wl,-z,max-page-size=16384")
