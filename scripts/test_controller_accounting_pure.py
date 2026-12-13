"""외부 센서·OS·native 모듈 없이 실행하는 자기 회계 계약의 fake 단위 검증."""
from controller_accounting_contract import ControllerAccounting, AccountingError, UNITS, LIMIT

RUN = '1' * 32


def sample(**changes):
    value = {'pid': 12, 'startIdentity': 100, 'runId': RUN, 'phase': 'PREPARE', 'elapsedNs': 0,
             'committedBytes': 10, 'workingSetBytes': 20, 'kernelCpuNs': 2, 'userCpuNs': 3,
             'handleCount': 5, 'threadCount': 1, 'units': dict(UNITS), 'origin': 'SYNTHETIC_FAKE',
             'assurance': 'SELF_REPORTED_UNVERIFIED', 'complete': True,
             'fileLedger': {'observedLogicalBytes': 0, 'reservedLogicalBytes': 0,
                            'sharedLimitBytes': LIMIT, 'reservationVerified': False,
                            'aggregateVerified': False}}
    value.update(changes)
    return value


class ExpectedError:
    def __init__(self, expected):
        self.expected, self.exception = expected, None
    def __enter__(self):
        return self
    def __exit__(self, kind, error, traceback):
        if kind is None:
            raise AssertionError('예상 예외가 발생하지 않았습니다.')
        if not issubclass(kind, self.expected):
            return False
        self.exception = error
        return True


class PureAssertions:
    # 표준 라이브러리 테스트 discovery의 import 부수효과도 피하는 작은 순수 assert 도구다.
    def assertEqual(self, expected, actual):
        if expected != actual:
            raise AssertionError('기대값과 실제값이 다릅니다.')
    def assertIs(self, expected, actual):
        if expected is not actual:
            raise AssertionError('기대 identity와 실제 identity가 다릅니다.')
    def assertRaises(self, expected):
        return ExpectedError(expected)


class AccountingTests(PureAssertions):
    def owner(self, writer=None):
        return ControllerAccounting(12, 100, RUN, writer if writer is not None else lambda row: True)

    def denied(self, value, code, owner=None):
        owner = owner or self.owner()
        with self.assertRaises(AccountingError) as caught:
            owner.record(value)
        self.assertEqual(code, caught.exception.code)
        self.assertEqual(code, owner.summary()['firstFailure']['code'])
        self.assertEqual('FAILED', owner.summary()['status'])
        return owner

    def test_positive_complete_sequence(self):
        written = []
        owner = self.owner(lambda row: written.append(row) is None)
        for index, phase in enumerate(('PREPARE', 'ACTIVE', 'DRAINING', 'CLEANUP', 'CLOSED')):
            owner.record(sample(phase=phase, elapsedNs=index + 1))
        self.assertEqual(5, len(written))
        self.assertEqual('RECORDED_UNVERIFIED', owner.summary()['status'])

    def test_pid_mismatch(self): self.denied(sample(pid=13), 'IDENTITY_CHANGED')
    def test_pid_reuse_start_changed(self): self.denied(sample(startIdentity=101), 'IDENTITY_CHANGED')
    def test_run_mismatch(self): self.denied(sample(runId='2' * 32), 'IDENTITY_CHANGED')
    def test_bool_identity_rejected(self): self.denied(sample(pid=True), 'IDENTITY_CHANGED')
    def test_missing_field(self):
        row = sample(); del row['committedBytes']; self.denied(row, 'SAMPLE_FIELDS')
    def test_extra_field(self): self.denied(sample(peakProven=True), 'SAMPLE_FIELDS')
    def test_partial(self): self.denied(sample(complete=False), 'PARTIAL_OR_UNKNOWN_SAMPLE')
    def test_unknown(self): self.denied(None, 'SAMPLE_FIELDS')
    def test_negative_commit(self): self.denied(sample(committedBytes=-1), 'COUNTER_INVALID')
    def test_negative_working_set(self): self.denied(sample(workingSetBytes=-1), 'COUNTER_INVALID')
    def test_float_counter(self): self.denied(sample(committedBytes=1.5), 'COUNTER_INVALID')
    def test_bool_counter(self): self.denied(sample(handleCount=True), 'COUNTER_INVALID')
    def test_overflow_counter(self): self.denied(sample(kernelCpuNs=2**63), 'COUNTER_INVALID')
    def test_units(self):
        row = sample(); row['units']['cpu'] = 'milliseconds'; self.denied(row, 'UNITS_MISMATCH')
    def test_memory_units(self):
        row = sample(); row['units']['memory'] = 'MiB'; self.denied(row, 'UNITS_MISMATCH')
    def test_not_os_sensor(self): self.denied(sample(origin='WINAPI'), 'SENSOR_ASSURANCE')
    def test_not_trusted_sensor(self): self.denied(sample(assurance='TRUSTED'), 'SENSOR_ASSURANCE')
    def test_zero_threads(self): self.denied(sample(threadCount=0), 'THREAD_COUNT_INVALID')
    def test_cpu_kernel_regression(self):
        owner = self.owner(); owner.record(sample()); self.denied(sample(elapsedNs=1, kernelCpuNs=1), 'CPU_REGRESSION', owner)
    def test_cpu_user_regression(self):
        owner = self.owner(); owner.record(sample()); self.denied(sample(elapsedNs=1, userCpuNs=2), 'CPU_REGRESSION', owner)
    def test_unordered(self):
        owner = self.owner(); owner.record(sample(elapsedNs=5)); self.denied(sample(elapsedNs=4), 'SAMPLE_UNORDERED', owner)
    def test_duplicate_timestamp(self):
        owner = self.owner(); owner.record(sample()); self.denied(sample(), 'SAMPLE_UNORDERED', owner)
    def test_phase_regression(self):
        owner = self.owner(); owner.record(sample(phase='ACTIVE')); self.denied(sample(elapsedNs=1), 'PHASE_REGRESSION', owner)
    def test_unknown_phase(self): self.denied(sample(phase='UNKNOWN'), 'PHASE_UNKNOWN')
    def test_normal_period(self): self.denied(sample(phase='ACTIVE', elapsedNs=100_000_000_000), 'NORMAL_PERIOD_EXPIRED')
    def test_cleanup_period(self):
        owner = self.owner(); owner.record(sample(phase='CLEANUP', elapsedNs=101_000_000_000))
        self.assertEqual('INCOMPLETE', owner.summary()['status'])
    def test_run_period(self): self.denied(sample(phase='CLEANUP', elapsedNs=120_000_000_001), 'PERIOD_OUTSIDE_RUN')
    def test_ledger_missing(self): self.denied(sample(fileLedger={}), 'LEDGER_FIELDS')
    def test_shared_ledger_not_new_budget(self):
        row = sample(); row['fileLedger']['sharedLimitBytes'] = 2 * LIMIT; self.denied(row, 'LEDGER_COUNTERS')
    def test_ledger_over_budget(self):
        row = sample(); row['fileLedger']['observedLogicalBytes'] = LIMIT + 1; self.denied(row, 'LEDGER_LIMIT_EXCEEDED')
    def test_reservation_unproven(self):
        row = sample(); row['fileLedger']['reservationVerified'] = True; self.denied(row, 'LEDGER_PROOF_UNSUPPORTED')
    def test_write_failure(self):
        def broken(row): raise OSError('비공개 fake writer 실패')
        owner = self.denied(sample(), 'EVIDENCE_WRITE_FAILED', self.owner(broken))
        self.assertEqual('OSError', owner.summary()['firstFailure']['causeType'])
        self.assertEqual(0, owner.summary()['sampleCount'])
    def test_write_no_ack(self): self.denied(sample(), 'EVIDENCE_WRITE_UNCONFIRMED', self.owner(lambda row: None))
    def test_keyboard_interrupt_not_swallowed_as_success(self):
        def broken(row): raise KeyboardInterrupt()
        owner = self.denied(sample(), 'EVIDENCE_WRITE_FAILED', self.owner(broken))
        self.assertEqual('KeyboardInterrupt', owner.summary()['firstFailure']['causeType'])
    def test_first_failure_secondary(self):
        owner = self.denied(sample(complete=False), 'PARTIAL_OR_UNKNOWN_SAMPLE')
        with self.assertRaises(AccountingError): owner.note_failure('CLEANUP_FAILED')
        with self.assertRaises(AccountingError): owner.note_failure('FINAL_WRITE_FAILED')
        with self.assertRaises(AccountingError): owner.record(sample())
        row = owner.summary()
        self.assertEqual('PARTIAL_OR_UNKNOWN_SAMPLE', row['firstFailure']['code'])
        self.assertEqual(['CLEANUP_FAILED', 'FINAL_WRITE_FAILED', 'RECORD_AFTER_FAILURE'], [x['code'] for x in row['secondary']])
    def test_late_after_close(self):
        owner = self.owner(); owner.record(sample(phase='CLOSED')); self.denied(sample(elapsedNs=1), 'RECORD_AFTER_CLOSE', owner)
    def test_no_peak_or_cap_claim(self):
        owner = self.owner(); owner.record(sample(phase='CLOSED', committedBytes=2**40))
        row = owner.summary()
        for key in ('actualLifetimePeakProven', 'osResourceCapProven', 'trustedSensorProven',
                    'fileReservationImplemented', 'globalFileAggregateProven', 'explicitMetadataReadBudgetMeasured'):
            self.assertIs(row[key], False)
    def test_memory_can_decrease_and_rss_is_not_commit(self):
        owner = self.owner(); owner.record(sample())
        owner.record(sample(elapsedNs=1, committedBytes=1, workingSetBytes=30))
        self.assertEqual(1, owner.summary()['records'][1]['committedBytes'])
    def test_writer_and_caller_mutation_isolated(self):
        def writer(row): row['fileLedger']['observedLogicalBytes'] = 999; return True
        owner = self.owner(writer); row = sample(); returned = owner.record(row)
        row['units']['cpu'] = 'wrong'; returned['fileLedger']['observedLogicalBytes'] = 777
        self.assertEqual(0, owner.summary()['records'][0]['fileLedger']['observedLogicalBytes'])
        result = owner.summary(); result['records'].clear()
        self.assertEqual(1, owner.summary()['sampleCount'])
    def test_constructor_bad_identity(self):
        with self.assertRaises(AccountingError): ControllerAccounting(0, 100, RUN, lambda row: True)
    def test_constructor_bad_run(self):
        with self.assertRaises(AccountingError): ControllerAccounting(12, 100, 'wrong', lambda row: True)
    def test_empty_incomplete(self): self.assertEqual('INCOMPLETE', self.owner().summary()['status'])


if __name__ == '__main__':
    # 실행은 이 파일의 순수 testcase만 한 번 순회하고 첫 오류에서 멈춘다.
    suite = AccountingTests()
    names = sorted(name for name in dir(suite) if name.startswith('test_'))
    passed = failed = errors = 0
    for name in names:
        try:
            getattr(suite, name)()
            passed += 1
            print('PASS ' + name)
        except BaseException as failure:
            failed += isinstance(failure, AssertionError)
            errors += not isinstance(failure, AssertionError)
            print('FAIL ' + name + ' ' + type(failure).__name__)
            print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
                  + ' fail=' + str(failed) + ' errors=' + str(errors)
                  + ' skip=0 not_run=' + str(len(names)-passed-failed-errors))
            raise SystemExit(1)
    print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
          + ' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')