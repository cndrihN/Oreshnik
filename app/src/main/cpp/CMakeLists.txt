cmake_minimum_required(VERSION 3.22.1)
project(oreshnik_php_runtime LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(PHP_LIB_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI})
set(PHP_INCLUDE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/includes/php)

if(EXISTS "${PHP_LIB_DIR}/libphp.so" AND EXISTS "${PHP_INCLUDE_DIR}/main/php.h")
    add_library(native-lib SHARED native-lib.cpp)
    target_compile_features(native-lib PRIVATE cxx_std_20)
    target_include_directories(native-lib PRIVATE
        ${PHP_INCLUDE_DIR}
        ${PHP_INCLUDE_DIR}/main
        ${PHP_INCLUDE_DIR}/Zend
        ${PHP_INCLUDE_DIR}/TSRM
        ${PHP_INCLUDE_DIR}/sapi/embed
    )
    add_library(php SHARED IMPORTED)
    set_target_properties(php PROPERTIES IMPORTED_LOCATION "${PHP_LIB_DIR}/libphp.so")
    find_library(log-lib log)
    find_library(android-lib android)
    target_link_libraries(native-lib PRIVATE ${log-lib} ${android-lib} php atomic m)
else()
    message(WARNING "PHPAndro Android runtime is not staged. This local build will use a safe PHP-unavailable stub; CI packages the native runtime.")
    add_library(native-lib SHARED native_stub.cpp)
endif()
