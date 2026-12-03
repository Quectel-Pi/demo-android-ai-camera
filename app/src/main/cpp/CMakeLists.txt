# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html.
# For more examples on how to use CMake, see https://github.com/android/ndk-samples.

# Sets the minimum CMake version required for this project.
cmake_minimum_required(VERSION 3.18.1)

message(STATUS "Android NDK version: ${CMAKE_ANDROID_NDK_VERSION}")
message(STATUS "Android NDK path: ${CMAKE_ANDROID_NDK}")

# Declares the project name. The project name can be accessed via ${ PROJECT_NAME},
# Since this is the top level CMakeLists.txt, the project name is also accessible
# with ${CMAKE_PROJECT_NAME} (both CMake variables are in-sync within the top level
# build script scope).
project("envset")

# Creates and names a library, sets it as either STATIC
# or SHARED, and provides the relative paths to its source code.
# You can define multiple libraries, and CMake builds them for you.
# Gradle automatically packages shared libraries with your APK.
#
# In this top level CMakeLists.txt, ${CMAKE_PROJECT_NAME} is used to define
# the target library name; in the sub-module's CMakeLists.txt, ${PROJECT_NAME}
# is preferred for the same purpose.
#
# In order to load a library into your app from Java/Kotlin, you must call
# System.loadLibrary() and pass the name of the library defined here;
# for GameActivity/NativeActivity derived applications, the same library name must be
# used in the AndroidManifest.xml file.
add_library(${CMAKE_PROJECT_NAME} SHARED
        # List C/C++ source files with relative paths to this CMakeLists.txt.
        envset.cpp)



# Specifies libraries CMake should link to your target library. You
# can link libraries from various origins, such as libraries defined in this
# build script, prebuilt third-party libraries, or Android system libraries.
target_link_libraries(${CMAKE_PROJECT_NAME}
        # List libraries link to the target library

        android
        log)

# 端侧 AI 相机：RKNN 目标检测 + 白盒卡通滤镜
add_library(aicam SHARED
        rknn_detector.cpp
        rknn_jni.cpp
        cartoon_styler.cpp
        cartoon_jni.cpp
        face_detector.cpp
        face_jni.cpp)

add_library(rknnrt SHARED IMPORTED)
set_target_properties(rknnrt PROPERTIES
        IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/librknnrt.so)

set_target_properties(aicam PROPERTIES
        CXX_STANDARD 17
        CXX_STANDARD_REQUIRED ON)

# debug 默认 -O0，像素级转换/缩放会慢到 70ms；这里强制开优化
target_compile_options(aicam PRIVATE -O3 -funroll-loops)

target_include_directories(aicam PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(aicam
        android
        log
        jnigraphics
        rknnrt)
