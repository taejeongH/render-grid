#include "admission.hpp"

#include <cstdio>

int wmain(int argc, wchar_t* argv[]) {
    using namespace rendergrid::controller;
    const auto result = evaluate_admission(argc > 0 ? argc - 1 : -1,
                                          argc > 0 && argv != nullptr ? argv + 1 : nullptr);
    // 고정 코드만 출력하며 입력 인자·경로·토큰을 반사하지 않는다.
    if (std::fputs("{\"executionGate\":\"BLOCKED\",\"admission\":\"NOT_ADMITTED\","
                   "\"nextStage\":\"STOP\",\"canProceed\":false,\"stop\":true,\"complete\":false,"
                   "\"nativeExecutionProven\":false,\"apiExecutionVerified\":false,"
                   "\"osResourceCapProven\":false,\"custodyActuallyVerified\":false,"
                   "\"sourceAttested\":false,\"runtimeImageAttested\":false,"
                   "\"rootOwnershipVerified\":false,\"globalReservationVerified\":false,"
                   "\"t0Proven\":false,\"monotonicTimeProven\":false,\"durabilityProven\":false,"
                   "\"failureReason\":\"", stdout) == EOF
        || std::fputs(failure_code(result.failure_reason), stdout) == EOF
        || std::fputs("\"}\n", stdout) == EOF || std::fflush(stdout) == EOF) {
        return 1;
    }
    // 출력은 영속 Receipt가 아니다. 정상 문법을 포함해 모든 결과가 비허가 종료다.
    return 4;
}
