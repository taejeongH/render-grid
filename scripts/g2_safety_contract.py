"""OS 비의존 cooperative budget과 내부 handle lease. native 안전성 증명은 아니다."""
from dataclasses import dataclass


class BudgetExpired(Exception):
    def __init__(self, code):
        super().__init__('G2 cooperative 실행 예산을 확인하지 못했습니다.')
        self.code, self.operation_not_started = code, None


class CooperativeBudget:
    def __init__(self, started, clock):
        self.started, self.clock = started, clock
        self.normal_checks = self.cleanup_checks = self.clock_errors = 0
        self.normal_expired = self.cleanup_expired = False
        self.first_problem = None

    def sample(self, phase, boundary, cleanup):
        if cleanup:
            self.cleanup_checks += 1
        else:
            self.normal_checks += 1
        try:
            elapsed = self.clock()-self.started
            if type(elapsed) not in (int, float) or not 0 <= elapsed < float('inf'):
                raise ValueError('유효한 monotonic 경과 시간이 아닙니다.')
            expired = elapsed >= (120 if cleanup else 100)
            error = None
        except BaseException as caught:
            elapsed, expired, error = None, True, type(caught).__name__
            self.clock_errors += 1
        if expired:
            if cleanup:
                self.cleanup_expired = True
            else:
                self.normal_expired = True
            if self.first_problem is None:
                self.first_problem = {'phase': phase, 'boundary': boundary, 'cleanup': cleanup,
                                      'elapsedSeconds': elapsed, 'clockErrorType': error}
        return expired

    def normal(self, phase, boundary):
        self.sample(phase, boundary, False)
        if self.clock_errors or self.normal_expired:
            raise BudgetExpired('BUDGET_CLOCK_UNCONFIRMED' if self.clock_errors else 'NORMAL_BUDGET_EXPIRED')

    def observe_normal(self, phase, boundary):
        # 반환 ownership을 먼저 저장할 수 있도록 사후 관측은 표시만 하고 다음 checkpoint가 중단한다.
        self.sample(phase, boundary, False)

    def cleanup(self, phase, boundary):
        # 기한/clock 오류로 Delete와 known handle 정리를 막지 않는다. 최종 판정은 반드시 nonzero다.
        self.sample(phase, boundary, True)

    def summary(self):
        return {'normalChecks': self.normal_checks, 'cleanupChecks': self.cleanup_checks,
                'normalExpired': self.normal_expired, 'cleanupExpired': self.cleanup_expired,
                'clockErrors': self.clock_errors, 'firstProblem': self.first_problem,
                'hardTimeoutGuaranteed': False}


def guarded_native(budget, phase, operation, cleanup=False):
    if cleanup:
        budget.cleanup(phase, 'before')
    else:
        try:
            budget.normal(phase, 'before')
        except BudgetExpired as error:
            error.operation_not_started = phase
            raise
    try:
        return operation()
    finally:
        if cleanup:
            budget.cleanup(phase, 'after')
        else:
            budget.observe_normal(phase, 'after')


@dataclass(frozen=True, eq=False)
class CustodyLease:
    # backend 참조와 반환값 묶음은 내부에만 유지하고 공개 JSON에 넘기지 않는다.
    backend: object
    process: int
    thread: int
    pid: int

    def valid_values(self):
        return (self.backend is not None and type(self.process) is int and type(self.thread) is int
                and 0 < self.process < 2**64-2 and 0 < self.thread < 2**64-2
                and self.process != self.thread and type(self.pid) is int and 0 < self.pid <= 0xffffffff)

    def matches(self, other):
        return (isinstance(other, CustodyLease) and self.backend is other.backend
                and (self.process, self.thread, self.pid) == (other.process, other.thread, other.pid))
