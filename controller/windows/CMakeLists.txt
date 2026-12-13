cmake_minimum_required(VERSION 3.16)
project(RenderGridControllerP LANGUAGES CXX)

# 독립 선언만 제공한다. configure 자체도 도구 실행이므로 별도 승인 전 실행하지 않는다.
if(NOT WIN32 OR NOT CMAKE_SYSTEM_NAME STREQUAL "Windows"
   OR NOT CMAKE_CXX_COMPILER_ID STREQUAL "MSVC")
    message(FATAL_ERROR "전용 Controller는 Windows MSVC 구성만 허용합니다.")
endif()
if(NOT "${CMAKE_SIZEOF_VOID_P}" STREQUAL "8")
    message(FATAL_ERROR "전용 Controller는 Windows x64 대상만 허용합니다.")
endif()

# VS는 -A 생략 시에도 선택된 플랫폼을 사용한다. Ninja에는 -A/호스트 아키텍처를 대입하지 않는다.
if(CMAKE_GENERATOR MATCHES "^Visual Studio ")
    string(TOUPPER "${CMAKE_VS_PLATFORM_NAME}" controller_architecture)
elseif(CMAKE_GENERATOR MATCHES "^Ninja( Multi-Config)?$")
    if(NOT "${CMAKE_GENERATOR_PLATFORM}" STREQUAL "")
        message(FATAL_ERROR "Ninja의 별도 플랫폼 지정은 허용하지 않습니다.")
    endif()
    # CMake 3.16의 MSVC 대상 식별값이다. 미설정이면 추정하지 않고 아래에서 거부한다.
    string(TOUPPER "${MSVC_CXX_ARCHITECTURE_ID}" controller_architecture)
else()
    message(FATAL_ERROR "검토된 Visual Studio 또는 Ninja 생성기만 허용합니다.")
endif()
if(NOT controller_architecture STREQUAL "X64")
    message(FATAL_ERROR "Windows x64 대상 아키텍처를 확인하지 못했습니다.")
endif()
# 추가 식별값이 있으면 모두 일치해야 한다. 빈 값은 보조 근거로 사용하지 않는다.
foreach(controller_architecture_variable IN ITEMS MSVC_CXX_ARCHITECTURE_ID CMAKE_CXX_COMPILER_ARCHITECTURE_ID)
    if(NOT "${${controller_architecture_variable}}" STREQUAL "")
        string(TOUPPER "${${controller_architecture_variable}}" controller_reported_architecture)
        if(NOT controller_reported_architecture STREQUAL "X64")
            message(FATAL_ERROR "컴파일러 대상 아키텍처 식별값이 일치하지 않습니다.")
        endif()
    endif()
endforeach()

# compiler·SDK·CRT 버전/배포 및 runtime link 정책은 미정이다. 이 선언은 출처 증거가 아니다.
add_executable(rendergrid_controller_p src/main.cpp src/admission.hpp)
target_compile_features(rendergrid_controller_p PRIVATE cxx_std_17)

# 기본 build에서 제외하고 CTest/자동 실행/외부 의존성/제품 build 연결을 추가하지 않는다.
add_executable(controller_admission_test EXCLUDE_FROM_ALL tests/admission_test.cpp src/admission.hpp)
target_compile_features(controller_admission_test PRIVATE cxx_std_17)
