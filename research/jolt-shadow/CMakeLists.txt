cmake_minimum_required(VERSION 3.24)
project(nv_jolt_shadow LANGUAGES CXX)

include(FetchContent)
# A standalone developer tool, not a dependency of nv-rs or its packages.
set(INTERPROCEDURAL_OPTIMIZATION OFF)
set(ENABLE_ALL_WARNINGS OFF)
set(CPP_RTTI_ENABLED ON)
set(USE_STATIC_MSVC_RUNTIME_LIBRARY OFF)
set(ENABLE_INSTALL OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(JPH_USE_DX12 OFF)
set(JPH_USE_VK OFF)
set(JPH_USE_MTL OFF)
set(JPH_USE_CPU_COMPUTE OFF)
FetchContent_Declare(Jolt
    # v5.7.0
    URL https://codeload.github.com/jrouwe/JoltPhysics/tar.gz/cf16769bb0ede9c45d57d06068ff0689e9702f5c
    URL_HASH SHA256=4a6b3fed152fd0fa3d9a855f0e8ed06e74ecd5fa1021ae2e1fc3249c30d769bd
    SOURCE_SUBDIR Build)
FetchContent_MakeAvailable(Jolt)

add_executable(jolt-drop drop.cpp)
target_compile_features(jolt-drop PRIVATE cxx_std_17)
target_link_libraries(jolt-drop PRIVATE Jolt)

# Optional native backend. No Jolt types or C++ ownership cross its C boundary.
add_library(nv-jolt SHARED backend.cpp)
target_compile_features(nv-jolt PRIVATE cxx_std_17)
target_link_libraries(nv-jolt PRIVATE Jolt)
target_compile_definitions(nv-jolt PRIVATE NVJ_BUILD)

include(CTest)
if(BUILD_TESTING)
    add_executable(backend-test backend_test.cpp)
    target_compile_features(backend-test PRIVATE cxx_std_17)
    target_link_libraries(backend-test PRIVATE nv-jolt)
    add_test(NAME packed-floor-unload COMMAND backend-test)
    add_test(NAME free-flight COMMAND backend-test free-flight)
    add_test(NAME fixed-impact COMMAND backend-test fixed-impact)
    add_test(NAME placed-bodies COMMAND backend-test placed-bodies)
endif()
