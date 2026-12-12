#include "../src/admission.hpp"

#include <cstring>

namespace {
using namespace rendergrid::controller;

bool denied(const AdmissionResult& result) {
    return std::strcmp(result.execution_gate, "BLOCKED") == 0
        && std::strcmp(result.admission, "NOT_ADMITTED") == 0
        && std::strcmp(result.next_stage, "STOP") == 0
        && !result.can_proceed && result.stop && !result.complete
        && !result.native_execution_proven && !result.api_execution_verified
        && !result.os_resource_cap_proven && !result.custody_actually_verified
        && !result.source_attested && !result.runtime_image_attested;
}

bool expect(int count, const wchar_t* const* arguments, FailureReason reason) {
    const auto result = evaluate_admission(count, arguments);
    return denied(result) && result.failure_reason == reason;
}

bool valid_syntax_still_denied() {
    const wchar_t* arguments[] = {L"--admission-check"};
    return expect(1, arguments, FailureReason::runtime_evidence_unavailable);
}

bool missing_or_extra_denied() {
    const wchar_t* arguments[] = {L"--admission-check", L"--admission-check"};
    const wchar_t* empty[] = {nullptr};
    return expect(0, nullptr, FailureReason::invalid_arguments)
        && expect(-1, nullptr, FailureReason::invalid_arguments)
        && expect(2, nullptr, FailureReason::invalid_arguments)
        && expect(1, nullptr, FailureReason::invalid_arguments)
        && expect(1, empty, FailureReason::invalid_arguments)
        && expect(2, arguments, FailureReason::invalid_arguments);
}

bool malformed_denied() {
    const wchar_t* values[] = {L"", L"--admission", L"--admission-checkx", L"--admission-check ",
                               L"--ADMISSION-CHECK", L"--image=private", L"--admission-check\n", L"\uBE44\uBC00"};
    for (const auto value : values) {
        const wchar_t* arguments[] = {value};
        if (!expect(1, arguments, FailureReason::invalid_arguments)) return false;
    }
    return true;
}

bool bounded_read_and_no_mutation() {
    // 종결 문자 없는 작은 배열도 고정 토큰의 종결 위치에서 거부한다. 동적 할당은 없다.
    constexpr wchar_t expected[] = L"--admission-check";
    wchar_t input[sizeof(expected) / sizeof(expected[0])];
    for (std::size_t index = 0; index < sizeof(input) / sizeof(input[0]); ++index) input[index] = expected[index];
    input[sizeof(input) / sizeof(input[0]) - 1] = L'x';
    const wchar_t* arguments[] = {input};
    const auto first = evaluate_admission(1, arguments);
    const auto second = evaluate_admission(1, arguments);
    if (!denied(first) || !denied(second) || first.failure_reason != FailureReason::invalid_arguments
        || second.failure_reason != first.failure_reason || arguments[0] != input) return false;
    for (std::size_t index = 0; index + 1 < sizeof(input) / sizeof(input[0]); ++index) {
        if (input[index] != expected[index]) return false;
    }
    if (input[sizeof(input) / sizeof(input[0]) - 1] != L'x') return false;
    input[sizeof(input) / sizeof(input[0]) - 1] = L'\0';
    if (!expect(1, arguments, FailureReason::runtime_evidence_unavailable)) return false;
    for (std::size_t index = 0; index < sizeof(input) / sizeof(input[0]); ++index) {
        if (input[index] != expected[index]) return false;
    }
    return true;
}

bool fixed_codes_only() {
    return std::strcmp(failure_code(FailureReason::invalid_arguments), "INVALID_ARGUMENTS") == 0
        && std::strcmp(failure_code(FailureReason::runtime_evidence_unavailable), "RUNTIME_EVIDENCE_UNAVAILABLE") == 0;
}
} // 익명 네임스페이스

// 이번에는 실행하지 않는 순수 테스트다. 합성 결과는 OS 자원·프로세스·Admission 증거가 아니다.
int main() {
    return valid_syntax_still_denied() && missing_or_extra_denied() && malformed_denied()
        && bounded_read_and_no_mutation() && fixed_codes_only() ? 0 : 1;
}
