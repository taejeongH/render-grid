"""기존 Mock fixture를 재사용하는 native 경로 준비의 직접 subset. 두 native gate 호출0."""
import sys
import controller_self_windows as sensor
from test_w_sensor0_provenance import Fake, context, ExpectedError


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def captured(self, fake=None):
        fake = fake or Fake(); owner = fake.owner()
        ticket, view = owner.capture('PREPARE', now_unix_ms=100_010)
        return fake, owner, ticket, view
    def recorded(self, owner, ticket, view):
        return owner.record(ticket, view, context(), now_unix_ms=100_011, expected_bytes=100)
    def test_mock_path_never_claims_native_binder(self):
        _, owner, ticket, view = self.captured(); result = self.recorded(owner, ticket, view)
        self.equal(None, result['firstFailure']); self.equal('MOCK_ONLY', result['bindingKind'])
        self.equal(False, result['nativeBinderInvoked'])
        row = result['records'][0]['observation']
        self.equal('FAKE_BINDING', row['bindingMode'])
        self.equal(True, row['invocationBinding']['mockOnly']); self.equal(False, row['invocationBinding']['nativeBinderInvoked'])
    def test_same_collector_baseline3_sample7_allowlist(self):
        fake, owner, ticket, view = self.captured(); self.recorded(owner, ticket, view)
        self.equal(10, len(fake.calls)); self.equal(set(sensor.SIGNATURES), {api for api, _ in fake.calls})
        for api, args in fake.calls:
            self.equal(() if api in ('GetCurrentProcess', 'GetCurrentProcessId') else (2**64-1,), args)
    def test_baseline_failure_no_sample(self):
        fake = Fake(); fake.failure_api = 'GetProcessTimes'; fake, owner, ticket, view = self.captured(fake)
        row = self.recorded(owner, ticket, view)
        self.equal('API_RETURNED_FALSE', row['firstFailure']['code']); self.equal(3, len(fake.calls))
    def test_api_clock_writer_error_priority(self):
        fake = Fake(); fake.failure_api = 'K32GetProcessMemoryInfo'; fake.clock_values[1] = MemoryError(); fake.writer_error = OSError()
        _, owner, ticket, view = self.captured(fake); result = self.recorded(owner, ticket, view)
        self.equal('API_RETURNED_FALSE', result['firstFailure']['code'])
        codes = [error['code'] for error in result['secondary']]
        self.equal(True, 'CLOCK_UNKNOWN' in codes); self.equal(True, 'WRITE_FAILED' in codes)
    def test_opaque_replay_still_one_writer(self):
        fake, owner, ticket, view = self.captured(); self.recorded(owner, ticket, view)
        result = self.recorded(owner, ticket, view)
        self.equal('RECEIPT_REPLAY_DENIED', result['firstFailure']['code']); self.equal(1, len(fake.writes))
    def test_native_marker_in_view_rejected(self):
        fake, owner, ticket, view = self.captured(); view['nativeBinderInvoked'] = True
        self.equal('CAPTURE_VIEW_CHANGED', self.recorded(owner, ticket, view)['firstFailure']['code'])
        self.equal([], fake.writes)
    def test_no_attestation_or_admission_promotion(self):
        _, owner, ticket, view = self.captured(); result = self.recorded(owner, ticket, view)
        for key in ('apiExecutionVerified', 'nativeExecutionProven', 'sourceAttested', 'runtimeImageAttested', 'complete'):
            self.equal(False, result[key])
        self.equal('NOT_ADMITTED', result['admission'])
        self.equal(None, result['records'][0]['observation']['threadCount'])
    def test_run_source_receipt_and_budget_stay_separate(self):
        _, owner, ticket, view = self.captured(); row = self.recorded(owner, ticket, view)['records'][0]
        self.equal({'runId': 'a'*32, 'sourceCommit': 'b'*40}, row['receiptBinding'])
        for key in ('durabilityProven', 'reservationVerified', 'globalBudgetVerified'): self.equal(False, row[key])
    def test_source_only_native_gate_signatures(self):
        binder = sensor.bind_windows.__code__; factory = sensor.SensorInvocation._from_native.__func__.__code__
        self.equal(0, binder.co_argcount); self.equal(6, binder.co_kwonlyargcount)
        self.equal(2, factory.co_argcount); self.equal(6, factory.co_kwonlyargcount)
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in binder.co_consts)
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in factory.co_consts)
    def test_shared_static_abi_not_runtime_proof(self):
        abi = sensor.static_abi()
        self.equal(80, abi['memory']['size']); self.equal(72, abi['memory']['offsets']['private'])
        self.equal(8, abi['filetime']['size']); self.equal(False, abi['runtimeVerified'])
    def test_explicit_mock_constructor_gate(self):
        fake = Fake(); clock = fake.clock
        table = {api: (lambda *args, name=api: fake.call(name, *args)) for api in sensor.APIS}
        with ExpectedError():
            sensor.SensorInvocation(table, clock, clock, context(), context(), fake.writer, now_unix_ms=100_010)
        self.equal([], fake.calls)
    def test_imports_no_native_execution(self):
        for name in ('ctypes', 'psutil', 'subprocess', 'g1_empty_job', 'g2_single_helper', 'g2_job_list_native'):
            self.equal(False, name in sys.modules)
        self.equal(False, 'C' in vars(sensor)); self.equal(False, 'kernel' in vars(sensor))


if __name__ == '__main__':
    suite = Tests(); names = sorted(name for name in dir(suite) if name.startswith('test_')); passed = 0
    for name in names:
        try:
            getattr(suite, name)(); passed += 1; print('PASS ' + name)
        except BaseException as failure:
            failed = int(isinstance(failure, AssertionError)); errors = 1-failed
            print('FAIL ' + name + ' ' + type(failure).__name__)
            print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed) + ' fail=' + str(failed)
                  + ' errors=' + str(errors) + ' skip=0 not_run=' + str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
          + ' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')