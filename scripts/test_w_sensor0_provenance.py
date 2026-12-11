"""invocation 소유권·receipt 결합의 직접 Mock subset. binder는 호출하지 않는다."""
import sys
import controller_self_windows as sensor
from controller_os_observation import ObservationJournal, SensorError, copy_value


def context():
    return {'runId': 'a'*32, 'sourceCommit': 'b'*40, 'clockId': 'caller-clock', 'startedSeconds': 10.0,
            'pythonImageSha256': 'c'*64, 'observedBeforeUnixMs': 100_000, 'expiresUnixMs': 130_000}


def ok(value=1, data=None, error=0):
    return {'returnValue': value, 'data': {} if data is None else data, 'lastError': error}


class Fake:
    def __init__(self):
        self.calls, self.writes = [], []
        self.counter = 0
        self.failure_api = None
        self.clock_values = [10_000_000_100, 10_000_000_200]
        self.ack_changes = {}
        self.writer_error = None
    def clock(self):
        value = self.clock_values.pop(0)
        if isinstance(value, BaseException): raise value
        return value
    def call(self, api, *args):
        self.calls.append((api, args))
        if api == self.failure_api: return ok(value=0, error=5)
        if api == 'GetCurrentProcess': return ok(value=2**64-1)
        if api == 'GetCurrentProcessId': return ok(value=41)
        if api == 'GetProcessTimes':
            self.counter += 1
            return ok(data={'creation': [0, 1000], 'kernel': [0, self.counter], 'user': [0, self.counter]})
        if api == 'K32GetProcessMemoryInfo':
            return ok(data={'cb': 80, 'privateUsage': 50, 'workingSetSize': 90,
                            'peakPagefileUsage': 100, 'peakWorkingSetSize': 110})
        return ok(data={'count': 4})
    def writer(self, row):
        self.writes.append(copy_value(row))
        if self.writer_error is not None: raise self.writer_error
        ack = {'accepted': True, 'writtenBytes': 100, 'flushConfirmed': True, 'fsyncConfirmed': True,
               'runId': row['sourceContext']['runId'], 'sourceCommit': row['sourceContext']['sourceCommit']}
        ack.update(self.ack_changes)
        return ack
    def owner(self, ctx=None):
        clock = self.clock
        table = {name: (lambda *args, api=name: self.call(api, *args)) for name in sensor.APIS}
        return sensor.SensorInvocation(table, clock, clock, ctx or context(), ctx or context(), self.writer,
                                       now_unix_ms=100_010, fake_only=True)


class ExpectedError:
    def __enter__(self): return self
    def __exit__(self, kind, error, traceback):
        if kind is None: raise AssertionError('예외가 필요합니다.')
        return issubclass(kind, SensorError)


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def capture(self, fake=None):
        f = fake or Fake(); owner = f.owner(); ticket, view = owner.capture('PREPARE', now_unix_ms=100_010)
        return f, owner, ticket, view
    def record(self, owner, ticket, view, ctx=None, now=100_011):
        return owner.record(ticket, view, ctx or context(), now_unix_ms=now, expected_bytes=100)
    def first(self, result, code):
        self.equal(code, result['firstFailure']['code'])
        self.equal(False, result['complete']); self.equal('NOT_ADMITTED', result['admission'])
    def test_owned_mock_capture_and_receipt(self):
        f, owner, ticket, view = self.capture(); result = self.record(owner, ticket, view)
        self.equal(None, result['firstFailure']); self.equal(10, len(f.calls)); self.equal(1, len(f.writes))
        row = result['records'][0]['observation']; self.equal(True, row['invocationBinding']['ownerScoped'])
        self.equal(True, row['invocationBinding']['mockOnly']); self.equal(False, row['invocationBinding']['nativeBinderInvoked'])
    def test_no_native_proof_even_on_success(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)
        for key in ('apiExecutionVerified', 'nativeExecutionProven', 'sourceAttested', 'runtimeImageAttested'):
            self.equal(False, row[key])
        self.equal(False, row['records'][0]['durabilityProven'])
    def test_ticket_dictionary_spoof(self):
        f, owner, _, view = self.capture(); self.first(self.record(owner, {'owner': 'native'}, view), 'INVOCATION_OWNER_MISMATCH')
        self.equal([], f.writes)
    def test_ticket_from_other_owner(self):
        _, _, ticket, _ = self.capture(); f, owner, _, view = self.capture()
        self.first(self.record(owner, ticket, view), 'INVOCATION_OWNER_MISMATCH'); self.equal([], f.writes)
    def test_copied_view_not_issued(self):
        f, owner, ticket, view = self.capture(); self.first(self.record(owner, ticket, copy_value(view)), 'CAPTURE_VIEW_CHANGED')
        self.equal([], f.writes)
    def test_old_raw_replay_even_equal_bytes(self):
        _, _, _, old_view = self.capture(); f, owner, ticket, new_view = self.capture()
        self.equal(old_view, new_view)
        self.first(self.record(owner, ticket, old_view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_mode_spoof(self):
        f, owner, ticket, view = self.capture(); view['raw']['bindingMode'] = 'OS_REPORTED_UNATTESTED'
        self.first(self.record(owner, ticket, view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_verified_marker_spoof(self):
        f, owner, ticket, view = self.capture(); view['apiExecutionVerified'] = True
        self.first(self.record(owner, ticket, view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_source_marker_spoof(self):
        f, owner, ticket, view = self.capture(); view['context']['sourceCommit'] = 'd'*40
        self.first(self.record(owner, ticket, view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_raw_mutation(self):
        f, owner, ticket, view = self.capture(); view['raw']['events'][3]['result']['data']['privateUsage'] = 1
        self.first(self.record(owner, ticket, view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_bool_int_equal_mutation(self):
        f, owner, ticket, view = self.capture(); view['raw']['events'][3]['result']['returnValue'] = True
        self.first(self.record(owner, ticket, view), 'CAPTURE_VIEW_CHANGED'); self.equal([], f.writes)
    def test_record_replay(self):
        f, owner, ticket, view = self.capture(); self.record(owner, ticket, view)
        self.first(self.record(owner, ticket, view), 'RECEIPT_REPLAY_DENIED'); self.equal(1, len(f.writes))
    def test_capture_retry_denied(self):
        f, owner, _, _ = self.capture()
        with ExpectedError(): owner.capture('PREPARE', now_unix_ms=100_010)
        self.equal(10, len(f.calls))
    def test_consumed_after_changed_view(self):
        f, owner, ticket, view = self.capture(); view['bindingKind'] = 'native'
        self.record(owner, ticket, view); view['bindingKind'] = 'MOCK_ONLY'
        result = self.record(owner, ticket, view); self.first(result, 'CAPTURE_VIEW_CHANGED')
        self.equal('RECEIPT_REPLAY_DENIED', result['secondary'][-1]['code']); self.equal([], f.writes)
    def test_wrong_run_context(self):
        f, owner, ticket, view = self.capture(); ctx = context(); ctx['runId'] = 'd'*32
        self.first(self.record(owner, ticket, view, ctx), 'CONTEXT_MISMATCH'); self.equal([], f.writes)
    def test_wrong_clock_context(self):
        f, owner, ticket, view = self.capture(); ctx = context(); ctx['startedSeconds'] = 0
        self.first(self.record(owner, ticket, view, ctx), 'CONTEXT_MISMATCH'); self.equal([], f.writes)
    def test_stale_receipt(self):
        f, owner, ticket, view = self.capture(); self.first(self.record(owner, ticket, view, now=130_000), 'SOURCE_FRESHNESS')
        self.equal([], f.writes)
    def test_stale_capture_no_api(self):
        f = Fake(); owner = f.owner()
        with ExpectedError(): owner.capture('PREPARE', now_unix_ms=130_000)
        self.equal([], f.calls)
    def test_invalid_phase_no_api(self):
        f = Fake(); owner = f.owner()
        with ExpectedError(): owner.capture('bad', now_unix_ms=100_010)
        self.equal([], f.calls)
    def test_baseline_failure_stops_window(self):
        f = Fake(); f.failure_api = 'GetProcessTimes'; f, owner, ticket, view = self.capture(f)
        result = self.record(owner, ticket, view); self.first(result, 'API_RETURNED_FALSE')
        self.equal(3, len(f.calls)); self.equal(1, len(f.writes))
        self.equal(5, result['records'][0]['observation']['baselineApiEvents'][-1]['result']['lastError'])
    def test_first_api_clock_writer_cleanup(self):
        f = Fake(); f.failure_api = 'K32GetProcessMemoryInfo'; f.clock_values[1] = MemoryError(); f.writer_error = OSError()
        f, owner, ticket, view = self.capture(f); self.record(owner, ticket, view)
        owner._journal.failure({'code': 'CLEANUP_FAILED', 'exceptionType': 'MemoryError'})
        result = owner.summary(); self.first(result, 'API_RETURNED_FALSE')
        codes = [row['code'] for row in result['secondary']]
        self.equal(True, 'CLOCK_UNKNOWN' in codes); self.equal(True, 'WRITE_FAILED' in codes)
        self.equal('CLEANUP_FAILED', codes[-1])
    def test_short_write(self):
        f = Fake(); f.ack_changes['writtenBytes'] = 99; _, owner, ticket, view = self.capture(f)
        self.first(self.record(owner, ticket, view), 'WRITE_UNCONFIRMED')
    def test_fsync_unknown(self):
        f = Fake(); f.ack_changes['fsyncConfirmed'] = None; _, owner, ticket, view = self.capture(f)
        self.first(self.record(owner, ticket, view), 'WRITE_UNCONFIRMED')
    def test_wrong_run_ack(self):
        f = Fake(); f.ack_changes['runId'] = 'd'*32; _, owner, ticket, view = self.capture(f)
        self.first(self.record(owner, ticket, view), 'WRITE_UNCONFIRMED')
    def test_wrong_source_ack(self):
        f = Fake(); f.ack_changes['sourceCommit'] = 'd'*40; _, owner, ticket, view = self.capture(f)
        self.first(self.record(owner, ticket, view), 'WRITE_UNCONFIRMED')
    def test_summary_mutation_does_not_change_owner(self):
        _, owner, ticket, view = self.capture(); result = self.record(owner, ticket, view)
        result['apiExecutionVerified'] = True; result['records'][0]['observation']['complete'] = True
        current = owner.summary(); self.equal(False, current['apiExecutionVerified'])
        self.equal(False, current['records'][0]['observation']['complete'])
    def test_borrowed_only_allowlist(self):
        f, owner, ticket, view = self.capture(); self.record(owner, ticket, view)
        self.equal(set(sensor.APIS), {api for api, _ in f.calls})
        for api, args in f.calls:
            self.equal(() if api in ('GetCurrentProcess', 'GetCurrentProcessId') else (2**64-1,), args)
    def test_bound_receipt_has_run_source_and_no_budget_proof(self):
        _, owner, ticket, view = self.capture(); record = self.record(owner, ticket, view)['records'][0]
        self.equal({'runId': 'a'*32, 'sourceCommit': 'b'*40}, record['receiptBinding'])
        self.equal(False, record['globalBudgetVerified']); self.equal(False, record['reservationVerified'])
        self.equal(None, record['observation']['threadCount'])
    def test_direct_partial_api_flag_cannot_be_promoted(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)['records'][0]['observation']
        row['apiExecutionVerified'] = True; writes = []
        journal = ObservationJournal(lambda item: writes.append(item))
        self.equal(False, journal.record_partial(row, 100)); self.equal([], writes)
    def test_legacy_writer_api_flag_cannot_be_promoted(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)['records'][0]['observation']
        row['apiExecutionVerified'] = True; writes = []
        journal = ObservationJournal(lambda item: writes.append(item))
        self.equal(False, journal.record(row)); self.equal([], writes)
    def test_source_attested_marker_rejected(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)['records'][0]['observation']
        row['sourceAttested'] = True; journal = ObservationJournal(lambda item: True)
        self.equal(False, journal.record_partial(row, 100))
    def test_complete_marker_rejected(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)['records'][0]['observation']
        row['complete'] = True; row['admission'] = 'PASS'; journal = ObservationJournal(lambda item: True)
        self.equal(False, journal.record_partial(row, 100))
    def test_context_binding_checked_before_writer(self):
        _, owner, ticket, view = self.capture(); row = self.record(owner, ticket, view)['records'][0]['observation']
        writes = []; journal = ObservationJournal(lambda item: writes.append(item))
        self.equal(False, journal.record_partial(row, 100, receipt_binding={'runId': 'd'*32, 'sourceCommit': 'b'*40}))
        self.equal([], writes)
    def test_native_import_absent(self):
        for name in ('ctypes', 'psutil', 'subprocess', 'g1_empty_job', 'g2_single_helper', 'g2_job_list_native'):
            self.equal(False, name in sys.modules)
        self.equal(False, 'C' in vars(sensor)); self.equal(False, 'kernel' in vars(sensor))
    def test_both_native_boundaries_statically_blocked(self):
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in sensor.bind_windows.__code__.co_consts)
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in sensor.SensorInvocation._from_native.__func__.__code__.co_consts)
        self.equal(0, sensor.bind_windows.__code__.co_argcount)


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