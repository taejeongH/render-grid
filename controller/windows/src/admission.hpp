#pragma once

#if !defined(_WIN32) || !defined(_MSC_VER) || !defined(_M_X64) || defined(__clang__)
#error Windows x64 MSVC target required
#endif

#include <cstddef>

namespace rendergrid::controller {

static_assert(sizeof(void*) == 8);
static_assert(sizeof(wchar_t) == 2);

enum class FailureReason { invalid_arguments, runtime_evidence_unavailable };

struct AdmissionResult {
    const char* execution_gate = "BLOCKED";
    const char* admission = "NOT_ADMITTED";
    const char* next_stage = "STOP";
    bool can_proceed = false;
    bool stop = true;
    bool complete = false;
    bool native_execution_proven = false;
    bool api_execution_verified = false;
    bool os_resource_cap_proven = false;
    bool custody_actually_verified = false;
    bool source_attested = false;
    bool runtime_image_attested = false;
    FailureReason failure_reason = FailureReason::invalid_arguments;
};

// 프로세스 이름을 제외한 인자만 받는다. NUL 종료 문자열 또는 고정 비교 범위를 읽을 수 있는 저장소가 필요하다.
// 임의 포인터의 유효성·OS 증거를 인증하지 않으며 입력을 읽는 횟수도 고정 토큰 길이로 제한한다.
inline AdmissionResult evaluate_admission(int argument_count, const wchar_t* const* arguments) noexcept {
    AdmissionResult result;
    if (argument_count != 1 || arguments == nullptr || arguments[0] == nullptr) {
        return result;
    }
    constexpr wchar_t expected[] = L"--admission-check";
    constexpr std::size_t units = sizeof(expected) / sizeof(expected[0]);
    for (std::size_t index = 0; index < units; ++index) {
        if (arguments[0][index] != expected[index]) {
            return result;
        }
    }
    // 올바른 문법도 실행 허가가 아니다. evidence parser·검증자·native backend는 없다.
    result.failure_reason = FailureReason::runtime_evidence_unavailable;
    return result;
}

inline const char* failure_code(FailureReason reason) noexcept {
    return reason == FailureReason::runtime_evidence_unavailable
        ? "RUNTIME_EVIDENCE_UNAVAILABLE" : "INVALID_ARGUMENTS";
}

// D120·전역16MiB·P cap·인수·사망 처리는 향후 의무이며 이 프로그램의 집행 증거가 아니다.
// 이 코어는 상태 소비·파일 읽기·환경 조회·핸들 획득·생성·정리 권한을 제공하지 않는다.

} // rendergrid::controller 네임스페이스
