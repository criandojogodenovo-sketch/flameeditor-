cmake_minimum_required(VERSION 3.22.1)
project(fe_m0a LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Prefab do AAR com.google.oboe:oboe injeta o pacote oboe CONFIG apenas
# quando construído pelo Android Gradle Plugin. Fora dele (host), o alvo
# Android não é construído — só os testes do DSP correm (ver abaixo).

if(ANDROID)
    # ---------------- Biblioteca partilhada: DSP + audio engine (Oboe) ------
    add_library(fe_native SHARED
        audio_engine.cpp
        fe_jni.cpp)

    find_package(oboe REQUIRED CONFIG)
    find_library(log-lib log)

    target_link_libraries(fe_native
        oboe::oboe
        ${log-lib}
        android)

    target_compile_options(fe_native PRIVATE
        -Wall -Wextra -Wpedantic)
else()
    # Host (CI/Linux/Mac): sem Android — só o DSP puro é testável.
    if(FE_BUILD_TESTS)
        enable_testing()
        add_executable(fe_dsp_test fe_dsp_test.cpp)
        add_test(NAME fe_dsp_test COMMAND fe_dsp_test)
        target_compile_options(fe_dsp_test PRIVATE -Wall -Wextra -Wpedantic)
    endif()
endif()
