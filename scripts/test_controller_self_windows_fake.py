"""native bind를 호출하지 않는 adapter fake-binding 단일 subset이다."""
import sys
import controller_self_windows as adapter_module
from controller_self_windows import SelfWindowsAdapter
from controller_os_observation import SensorError, ObservationJournal, observation, api_value, cpu_ns, ticks, copy_value

RUN = 'a' * 32
EXPECTED = {'pid': 71, 'startIdentity': 1000, 'runId': RUN}
PSEUDO = 2**64 - 1


def ok(data=None, value=1, error=0):
    return {'returnValue': value, 'lastError': error, 'data': {} if data is None else data}


def parts(value):
    return [value >> 32, value & 0xffffffff]


class Fake:
    def __init__(self):
        self.calls = []
        self.changes = {}
        self.clock_values = [100, 200]
        self.pid_values = [71, 71]
        self.times_values = [ok({'creation': parts(1000), 'kernel': parts(12), 'user': parts(15)}),
                             ok({'creation': parts(1000), 'kernel': parts(13), 'user': parts(16)})]

    def clock(self):
        value = self.clock_values.pop(0)
        if isinstance(value, BaseException):
            raise value
        return value

    def call(self, api, *args):
        self.calls.append((api, args))
        if api in self.changes:
            changed = self.changes[api]
            if isinstance(changed, BaseException):
                raise changed
            return copy_value(changed)
        if api == 'GetCurrentProcess': return ok(value=PSEUDO)
        if api == 'GetCurrentProcessId': return ok(value=self.pid_values.pop(0))
        if api == 'GetProcessTimes': return copy_value(self.times_values.pop(0))
        if api == 'K32GetProcessMemoryInfo':
            return ok({'cb': 80, 'privateUsage': 50, 'workingSetSize': 80,
                       'peakPagefileUsage': 99, 'peakWorkingSetSize': 100})
        return ok({'count': 8})

    def table(self):
        return {name: (lambda *args, api=name: self.call(api, *args)) for name in
                ('GetCurrentProcess', 'GetCurrentProcessId', 'GetProcessTimes', 'K32GetProcessMemoryInfo', 'GetProcessHandleCount')}

    def raw(self):
        return SelfWindowsAdapter(self.table(), self.clock, fake_only=True).collect()


class ExpectedError:
    def __enter__(self): return self
    def __exit__(self, kind, error, traceback):
        if kind is None: raise AssertionError('예외가 필요합니다.')
        return issubclass(kind, SensorError)


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')

    def observed(self, fake=None, **kwargs):
        return observation((fake or Fake()).raw(), EXPECTED, 0, kwargs.pop('phase', 'PREPARE'), **kwargs)

    def error(self, code, fake=None, raw=None, **kwargs):
        value = observation(raw if raw is not None else (fake or Fake()).raw(),
                            kwargs.pop('expected', EXPECTED), 0, kwargs.pop('phase', 'PREPARE'), **kwargs)
        if code not in [row['code'] for row in value['errors']]:
            raise AssertionError('필요한 오류가 없습니다.')
        self.equal(False, value['complete']); self.equal('NOT_ADMITTED', value['admission'])
        return value

    def test_success_values(self):
        row = self.observed(); self.equal([], row['errors'])
        self.equal(50, row['values']['committedBytes']); self.equal(80, row['values']['workingSetBytes'])
        self.equal(1300, row['values']['kernelCpuNs']); self.equal(1600, row['values']['userCpuNs'])
        self.equal(8, row['values']['handleCount']); self.equal(1000, row['values']['startIdentity'])
    def test_units_and_origin(self):
        row = self.observed(); self.equal('OS_REPORTED_UNATTESTED', row['origin'])
        self.equal('FAKE_BINDING', row['bindingMode']); self.equal('UNATTESTED', row['assurance'])
        self.equal('bytes', row['units']['memory']); self.equal('nanoseconds', row['units']['cpu'])
        self.equal('FILETIME_100ns', row['units']['identity'])
    def test_thread_and_ledger_unavailable(self):
        row = self.observed(); self.equal(None, row['threadCount']); self.equal(None, row['fileLedger'])
        self.equal(False, row['complete']); self.equal('NOT_ADMITTED', row['admission'])
        for key in ('threadCount', 'fileLedger', 'metadataReadMeasurement'):
            self.equal(True, key in row['unavailable'])
    def test_no_cap_or_peak_claim(self):
        row = self.observed()
        for key in ('trustedSensorProven', 'osResourceCapProven', 'actualLifetimePeakProven'): self.equal(False, row[key])
        self.equal(99, row['values']['osReportedPeakCommitBytes'])
    def test_pseudo_is_borrowed_not_closed(self):
        f = Fake(); row = self.observed(f)
        self.equal('BORROWED_SELF_PSEUDO_NO_CLOSE', row['handleOwnership'])
        self.equal(7, len(f.calls))
        for api, args in f.calls:
            self.equal(() if api in ('GetCurrentProcess', 'GetCurrentProcessId') else (PSEUDO,), args)
    def test_explicit_gate_required(self):
        f = Fake()
        with ExpectedError(): SelfWindowsAdapter(f.table(), f.clock)
        self.equal([], f.calls)
    def test_bad_api_table(self):
        with ExpectedError(): SelfWindowsAdapter({}, lambda: 0, fake_only=True)
    def test_missing_api(self):
        f = Fake(); table = f.table(); del table['GetProcessTimes']
        with ExpectedError(): SelfWindowsAdapter(table, f.clock, fake_only=True)
    def test_no_native_import_side_effect(self):
        for name in ('ctypes', 'psutil', 'g1_empty_job', 'g2_single_helper', 'g2_job_list_native', 'subprocess'):
            self.equal(False, name in sys.modules)
        self.equal(False, 'C' in vars(adapter_module))
    def test_bind_never_invoked(self):
        self.equal(True, callable(adapter_module.bind_windows))
        self.equal(False, 'kernel' in vars(adapter_module))
    def test_filetime_high_low(self): self.equal((1 << 32) + 2, ticks([1, 2]))
    def test_cpu_high_low(self): self.equal(((1 << 32) + 2) * 100, cpu_ns([1, 2]))
    def test_cpu_overflow(self):
        f = Fake(); f.times_values[0]['data']['kernel'] = parts((2**63 - 1)//100 + 1)
        self.error('CPU_CONVERSION_OVERFLOW', f)
    def test_filetime_negative(self):
        with ExpectedError(): cpu_ns([-1, 0])
    def test_filetime_bool(self):
        with ExpectedError(): ticks([True, 0])
    def test_filetime_dword_overflow(self):
        with ExpectedError(): ticks([2**32, 0])
    def test_creation_not_multiplied(self): self.equal(1000, self.observed()['values']['startIdentity'])
    def test_creation_zero(self):
        f = Fake(); f.times_values[0]['data']['creation'] = parts(0); self.error('CREATION_IDENTITY_RANGE', f)
    def test_memory_failure(self):
        f = Fake(); f.changes['K32GetProcessMemoryInfo'] = ok(value=0, error=5)
        row = self.error('API_RETURNED_FALSE', f)
        self.equal(5, row['apiEvents'][-1]['result']['lastError']); self.equal(4, len(f.calls))
    def test_times_failure(self):
        f = Fake(); f.changes['GetProcessTimes'] = ok(value=0, error=6); self.error('API_RETURNED_FALSE', f)
        self.equal(3, len(f.calls))
    def test_handles_failure(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok(value=0, error=5); self.error('API_RETURNED_FALSE', f)
    def test_success_stale_last_error(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok({'count': 5}, error=123)
        row = self.observed(f); self.equal([], row['errors']); self.equal(123, row['apiEvents'][4]['result']['lastError'])
    def test_nonzero_bool(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok({'count': 0}, value=-1)
        self.equal(0, self.observed(f)['values']['handleCount'])
    def test_python_bool_not_winbool(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok({'count': 1}, value=True); self.error('BOOL_INVALID', f)
    def test_bad_last_error(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok({'count': 1}, error=-1); self.error('LAST_ERROR_INVALID', f)
    def test_bad_memory_cb(self):
        f = Fake(); row = f.call('K32GetProcessMemoryInfo'); f.changes['K32GetProcessMemoryInfo'] = row
        row['data']['cb'] = 72; self.error('MEMORY_ABI_SIZE', f)
    def test_negative_memory(self):
        f = Fake(); row = f.call('K32GetProcessMemoryInfo'); row['data']['privateUsage'] = -1
        f.changes['K32GetProcessMemoryInfo'] = row; self.error('MEMORY_RANGE', f)
    def test_missing_memory_field(self):
        f = Fake(); row = f.call('K32GetProcessMemoryInfo'); del row['data']['privateUsage']
        f.changes['K32GetProcessMemoryInfo'] = row; self.error('MEMORY_FIELDS', f)
    def test_handle_count_overflow(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = ok({'count': 2**32}); self.error('HANDLE_COUNT', f)
    def test_pid_changed(self):
        f = Fake(); f.pid_values[1] = 72; self.error('PID_IDENTITY_CHANGED', f)
    def test_pid_reused_start_changed(self):
        f = Fake(); f.times_values[1]['data']['creation'] = parts(1001); self.error('START_IDENTITY_CHANGED', f)
    def test_expected_identity_forged(self): self.error('PID_IDENTITY_CHANGED', expected={**EXPECTED, 'pid': 9})
    def test_bad_run(self): self.error('RUN_ID', expected={**EXPECTED, 'runId': 'bad'})
    def test_cpu_regression_within_sample(self):
        f = Fake(); f.times_values[1]['data']['user'] = parts(1); self.error('CPU_REGRESSION', f)
    def test_non_atomic_window(self):
        row = self.observed(); self.equal(False, row['atomic']); self.equal(100, row['window']['beforeNs'])
        self.equal(200, row['window']['afterNs'])
    def test_clock_backwards(self):
        f = Fake(); f.clock_values = [200, 100]; self.error('CLOCK_WINDOW', f)
    def test_clock_before_exception(self):
        f = Fake(); f.clock_values = [RuntimeError(), 200]; self.error('CLOCK_WINDOW', f)
        self.equal([], f.calls)
    def test_clock_after_exception(self):
        f = Fake(); f.clock_values = [100, RuntimeError()]; row = self.error('CLOCK_WINDOW', f)
        self.equal('CLOCK_UNKNOWN', row['errors'][0]['code'])
    def test_first_api_error_preserved_after_clock_error(self):
        f = Fake(); f.changes['GetProcessTimes'] = MemoryError(); f.clock_values = [100, RuntimeError()]
        row = self.error('CLOCK_WINDOW', f); self.equal('API_OR_CLOCK_UNKNOWN', row['errors'][0]['code'])
        self.equal('MemoryError', row['errors'][0]['exceptionType']); self.equal('CLOCK_UNKNOWN', row['errors'][1]['code'])
    def test_normal_deadline(self):
        f = Fake(); f.clock_values = [99_000_000_000, 100_000_000_000]; self.error('PERIOD_EXPIRED', f)
    def test_cleanup_deadline(self):
        f = Fake(); f.clock_values = [119_000_000_000, 120_000_000_000]; self.error('PERIOD_EXPIRED', f, phase='CLEANUP')
    def test_cleanup_within_reserve(self):
        f = Fake(); f.clock_values = [101_000_000_000, 102_000_000_000]
        self.equal([], self.observed(f, phase='CLEANUP')['errors'])
    def test_partial_event_list(self):
        raw = Fake().raw(); raw['events'].pop(); self.error('PARTIAL_API_SAMPLE', raw=raw)
    def test_api_order(self):
        raw = Fake().raw(); raw['events'][0], raw['events'][1] = raw['events'][1], raw['events'][0]
        self.error('API_ORDER', raw=raw)
    def test_fake_cannot_claim_native_binding(self):
        raw = Fake().raw(); raw['bindingMode'] = 'NATIVE'; self.error('BINDING_MODE_NOT_APPROVED', raw=raw)
    def test_previous_identity(self):
        previous = self.observed(); previous['values']['runId'] = 'b' * 32
        f = Fake(); f.clock_values = [300, 400]; self.error('PREVIOUS_IDENTITY_CHANGED', f, previous=previous)
    def test_previous_time(self): self.error('SAMPLE_UNORDERED', previous=self.observed())
    def test_previous_cpu(self):
        previous = self.observed(); previous['values']['kernelCpuNs'] = 9999
        f = Fake(); f.clock_values = [300, 400]; self.error('CPU_REGRESSION', f, previous=previous)
    def test_phase_regression(self):
        previous = self.observed(phase='ACTIVE'); f = Fake(); f.clock_values = [300, 400]
        self.error('PHASE_REGRESSION', f, previous=previous)
    def test_raw_missing(self): self.error('RAW_FIELDS', raw={})
    def test_api_missing_return(self):
        f = Fake(); f.changes['GetProcessHandleCount'] = {'lastError': 0, 'data': {}}; self.error('API_ROW', f)
    def test_writer_success_not_admission(self):
        rows = []; journal = ObservationJournal(lambda row: rows.append(row) is None)
        self.equal(True, journal.record(self.observed())); self.equal(False, rows[0]['complete'])
        self.equal('NOT_ADMITTED', rows[0]['admission'])
    def test_writer_false(self):
        journal = ObservationJournal(lambda row: None); self.equal(False, journal.record(self.observed()))
        self.equal('WRITE_UNCONFIRMED', journal.firstFailure['code'])
    def test_writer_exception(self):
        def broken(row): raise OSError('비공개 fake writer 오류')
        journal = ObservationJournal(broken); self.equal(False, journal.record(self.observed()))
        self.equal('WRITE_FAILED', journal.firstFailure['code']); self.equal('OSError', journal.firstFailure['exceptionType'])
    def test_api_first_writer_secondary(self):
        f = Fake(); f.changes['GetProcessTimes'] = RuntimeError()
        def broken(row): raise MemoryError()
        journal = ObservationJournal(broken); self.equal(False, journal.record(self.observed(f)))
        self.equal('API_OR_CLOCK_UNKNOWN', journal.firstFailure['code'])
        self.equal('WRITE_FAILED', journal.secondary[-1]['code'])
        self.equal(False, journal.record(self.observed())); self.equal('RECORD_AFTER_FAILURE', journal.secondary[-1]['code'])
    def test_origin_separation(self):
        row = self.observed(); row['origin'] = 'SYNTHETIC_FAKE'
        journal = ObservationJournal(lambda row: True); self.equal(False, journal.record(row))
    def test_no_trusted_promotion(self):
        row = self.observed(); row['trustedSensorProven'] = True
        journal = ObservationJournal(lambda row: True); self.equal(False, journal.record(row))
    def test_no_complete_promotion(self):
        row = self.observed(); row['complete'] = True
        journal = ObservationJournal(lambda row: True); self.equal(False, journal.record(row))
    def test_writer_mutation_isolated(self):
        def change(row): row['values'].clear(); return True
        journal = ObservationJournal(change); row = self.observed(); journal.record(row)
        row['values'].clear(); self.equal(50, journal.records[0]['values']['committedBytes'])


    def test_units_injection_rejected(self):
        raw = Fake().raw(); raw['units'] = {'cpu': 'milliseconds'}
        self.error('RAW_FIELDS', raw=raw)
    def test_null_self_handle(self):
        f = Fake(); f.changes['GetCurrentProcess'] = ok(value=0); self.error('SELF_HANDLE_INVALID', f)
        self.equal(1, len(f.calls))
    def test_missing_raw_clock(self):
        raw = Fake().raw(); del raw['clockAfterNs']; self.error('RAW_FIELDS', raw=raw)

if __name__ == '__main__':
    suite = Tests()
    names = sorted(name for name in dir(suite) if name.startswith('test_'))
    passed = 0
    for name in names:
        try:
            getattr(suite, name)()
            passed += 1
            print('PASS ' + name)
        except BaseException as failure:
            failed = int(isinstance(failure, AssertionError))
            errors = 1 - failed
            print('FAIL ' + name + ' ' + type(failure).__name__)
            print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed) + ' fail=' + str(failed)
                  + ' errors=' + str(errors) + ' skip=0 not_run=' + str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned=' + str(len(names)) + ' pass=' + str(passed)
          + ' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')