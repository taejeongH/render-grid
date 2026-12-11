"""자기 프로세스 회계의 합성 기록 계약. OS 센서·상한·실행 경로를 제공하지 않는다."""

PHASES = ('PREPARE', 'ACTIVE', 'DRAINING', 'CLEANUP', 'CLOSED')
UNITS = {'memory': 'bytes', 'cpu': 'nanoseconds', 'elapsed': 'nanoseconds', 'counts': 'count'}
LIMIT = 16 * 1024 * 1024
MAX_COUNTER = 2**63 - 1
FIELDS = {'pid', 'startIdentity', 'runId', 'phase', 'elapsedNs', 'committedBytes',
          'workingSetBytes', 'kernelCpuNs', 'userCpuNs', 'handleCount', 'threadCount',
          'units', 'origin', 'assurance', 'complete', 'fileLedger'}
LEDGER_FIELDS = {'observedLogicalBytes', 'reservedLogicalBytes', 'sharedLimitBytes',
                 'reservationVerified', 'aggregateVerified'}


class AccountingError(Exception):
    def __init__(self, code):
        super().__init__('합성 회계 기록 계약을 충족하지 못했습니다.')
        self.code = code


def require(condition, code):
    if not condition:
        raise AccountingError(code)


def counter(value):
    return type(value) is int and 0 <= value <= MAX_COUNTER


def clone(value):
    # 검증을 마친 primitive record만 복사한다. 외부 callback이 내부 기록을 변경하지 못하게 한다.
    if type(value) is dict:
        return {key: clone(item) for key, item in value.items()}
    if type(value) is list:
        return [clone(item) for item in value]
    return value


class ControllerAccounting:
    """fake 입력과 fake writer만을 위한 비활성 TEST 계약이다. 신뢰된 센서로 승격하지 않는다."""

    def __init__(self, pid, start_identity, run_id, writer):
        require(counter(pid) and 0 < pid <= 0xffffffff, 'IDENTITY_PID')
        require(counter(start_identity) and start_identity > 0, 'IDENTITY_START')
        require(type(run_id) is str and len(run_id) == 32
                and all(char in '0123456789abcdef' for char in run_id), 'IDENTITY_RUN')
        require(callable(writer), 'WRITER_REQUIRED')
        self.identity = (pid, start_identity, run_id)
        self.writer = writer
        self.records = []
        self.first_failure = None
        self.secondary = []
        self.closed = False

    def fail(self, code, cause=None):
        error = {'code': code, 'causeType': type(cause).__name__ if cause is not None else None}
        if self.first_failure is None:
            self.first_failure = error
        else:
            self.secondary.append(error)
        raise AccountingError(code)

    def validate(self, sample):
        require(type(sample) is dict and set(sample) == FIELDS, 'SAMPLE_FIELDS')
        require(sample['complete'] is True, 'PARTIAL_OR_UNKNOWN_SAMPLE')
        require(type(sample['pid']) is int and type(sample['startIdentity']) is int
                and type(sample['runId']) is str
                and (sample['pid'], sample['startIdentity'], sample['runId']) == self.identity,
                'IDENTITY_CHANGED')
        require(type(sample['phase']) is str and sample['phase'] in PHASES, 'PHASE_UNKNOWN')
        require(type(sample['units']) is dict and sample['units'] == UNITS, 'UNITS_MISMATCH')
        require(sample['origin'] == 'SYNTHETIC_FAKE'
                and sample['assurance'] == 'SELF_REPORTED_UNVERIFIED', 'SENSOR_ASSURANCE')
        for name in ('elapsedNs', 'committedBytes', 'workingSetBytes', 'kernelCpuNs',
                     'userCpuNs', 'handleCount', 'threadCount'):
            require(counter(sample[name]), 'COUNTER_INVALID')
        require(sample['threadCount'] > 0, 'THREAD_COUNT_INVALID')
        # 기존 시간 경계의 합성 입력만 검증한다. native hard timeout이나 자원 cap은 아니다.
        require(sample['elapsedNs'] <= 120_000_000_000, 'PERIOD_OUTSIDE_RUN')
        require(sample['phase'] in ('CLEANUP', 'CLOSED')
                or sample['elapsedNs'] < 100_000_000_000, 'NORMAL_PERIOD_EXPIRED')
        ledger = sample['fileLedger']
        require(type(ledger) is dict and set(ledger) == LEDGER_FIELDS, 'LEDGER_FIELDS')
        require(counter(ledger['observedLogicalBytes']) and counter(ledger['reservedLogicalBytes'])
                and type(ledger['sharedLimitBytes']) is int and ledger['sharedLimitBytes'] == LIMIT,
                'LEDGER_COUNTERS')
        require(ledger['reservationVerified'] is False and ledger['aggregateVerified'] is False,
                'LEDGER_PROOF_UNSUPPORTED')
        # 이 값은 기존 공유 예산의 관측일 뿐이다. 새 reservation 발급이나 전체 합산 증명이 아니다.
        require(max(ledger['observedLogicalBytes'], ledger['reservedLogicalBytes']) <= LIMIT,
                'LEDGER_LIMIT_EXCEEDED')
        if self.records:
            previous = self.records[-1]
            require(sample['elapsedNs'] > previous['elapsedNs'], 'SAMPLE_UNORDERED')
            require(PHASES.index(sample['phase']) >= PHASES.index(previous['phase']), 'PHASE_REGRESSION')
            require(sample['kernelCpuNs'] >= previous['kernelCpuNs']
                    and sample['userCpuNs'] >= previous['userCpuNs'], 'CPU_REGRESSION')
        return clone(sample)

    def record(self, sample):
        if self.first_failure is not None:
            self.fail('RECORD_AFTER_FAILURE')
        if self.closed:
            self.fail('RECORD_AFTER_CLOSE')
        try:
            normalized = self.validate(sample)
        except AccountingError as error:
            self.fail(error.code)
        except BaseException as error:
            self.fail('VALIDATION_UNKNOWN', error)
        try:
            # True는 fake writer의 명시적 수락이다. fsync/영속성의 증거가 아니다.
            require(self.writer(clone(normalized)) is True, 'EVIDENCE_WRITE_UNCONFIRMED')
        except AccountingError as error:
            self.fail(error.code)
        except BaseException as error:
            self.fail('EVIDENCE_WRITE_FAILED', error)
        self.records.append(normalized)
        self.closed = normalized['phase'] == 'CLOSED'
        return clone(normalized)

    def note_failure(self, code):
        # 측정 실패와 cleanup/추가 기록 오류가 최초 원인을 덮지 않도록 한다.
        require(type(code) is str and code in ('SENSOR_UNKNOWN', 'CLEANUP_FAILED', 'FINAL_WRITE_FAILED'),
                'FAILURE_CODE_INVALID')
        self.fail(code)

    def summary(self):
        if self.first_failure is not None:
            status = 'FAILED'
        elif self.closed:
            status = 'RECORDED_UNVERIFIED'
        else:
            status = 'INCOMPLETE'
        return clone({'status': status, 'sampleCount': len(self.records),
                      'firstFailure': self.first_failure, 'secondary': self.secondary,
                      'records': self.records, 'actualLifetimePeakProven': False,
                      'osResourceCapProven': False, 'trustedSensorProven': False,
                      'fileReservationImplemented': False, 'globalFileAggregateProven': False,
                      'explicitMetadataReadBudgetMeasured': False})