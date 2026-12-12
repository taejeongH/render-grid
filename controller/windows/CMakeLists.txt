cmake_minimum_required(VERSION 3.16)
project(RenderGridControllerP LANGUAGES CXX)

# 독립 선언만 제공한다. configure 자체도 도구 실행이므로 별도 승인 전 실행하지 않는다.
if(NOT WIN32 OR NOT CMAKE_CXX_COMPILER_ID STREQUAL "MSVC")
    message(FATAL_ERROR "전용 Controller는 Windows MSVC 구성만 허용합니다.")
endif()
string(TOUPPER "${CMAKE_CXX_COMPILER_ARCHITECTURE_ID}" controller_architecture)
if(NOT CMAKE_SIZEOF_VOID_P EQUAL 8 OR NOT controller_architecture STREQUAL "X64")
    message(FATAL_ERROR "전용 Controller는 Windows x64 대상만 허용합니다.")
endif()

# compiler·SDK·CRT 버전/배포 및 runtime link 정책은 미정이다. 이 선언은 출처 증거가 아니다.
add_executable(rendergrid_controller_p src/main.cpp src/admission.hpp)
target_compile_features(rendergrid_controller_p PRIVATE cxx_std_17)

# 기본 build에서 제외하고 CTest/자동 실행/외부 의존성/제품 build 연결을 추가하지 않는다.
add_executable(controller_admission_test EXCLUDE_FROM_ALL tests/admission_test.cpp src/admission.hpp)
target_compile_features(controller_admission_test PRIVATE cxx_std_17)
