cmake_minimum_required(VERSION 3.14)
project(nvrs_driver_hooks LANGUAGES C CXX)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_subdirectory("${ADRENOTOOLS_SOURCE_DIR}" adrenotools)
# The pinned fork calls __android_log_print but doesn't list liblog on this target.
target_link_libraries(adrenotools log)
