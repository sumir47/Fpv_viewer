cmake_minimum_required(VERSION 3.22.1)
project(kepyur_fpv LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(KEPYUR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/kepyur/native/dsp")
if(NOT EXISTS "${KEPYUR_DIR}/sources.cmake")
  message(FATAL_ERROR "kepyur not found at ${KEPYUR_DIR}. Run ./fetch-kepyur.sh first.")
endif()

include("${KEPYUR_DIR}/sources.cmake")

add_library(kepyur_fpv SHARED
  kepyur_jni.cpp
  ${KEPYUR_DSP_SOURCES}
)

target_include_directories(kepyur_fpv PRIVATE
  "${KEPYUR_DIR}"
)

target_compile_options(kepyur_fpv PRIVATE
  -O3
  -ffast-math
  -fvisibility=hidden
  -Wall
  -Wno-unused-parameter
  -Wno-sign-compare
)

target_link_libraries(kepyur_fpv
  log
  m
)
