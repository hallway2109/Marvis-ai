cmake_minimum_required(VERSION 3.22.1)
project(marvis_native CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# vault_keys.h is generated, with fresh random key shares, by the Gradle task `generateSkillVault` on every build.
if(NOT DEFINED MV_VAULT_DIR)
    message(FATAL_ERROR "MV_VAULT_DIR must point at the folder holding vault_keys.h (made by the Gradle task generateSkillVault).")
endif()

add_library(marvis_native SHARED marvis_native.cpp aes_gcm.cpp)
target_include_directories(marvis_native PRIVATE ${MV_VAULT_DIR})
target_compile_options(marvis_native PRIVATE -O2 -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(marvis_native PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
