"""기존 Journal/Fake를 재사용하는 pre-owner handoff 직접 subset. native 호출0."""
import sys
import controller_self_windows as sensor
from controller_os_observation import ObservationJournal, SensorError
from test_w_sensor0_provenance import Fake, context


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def invoke(self, f, journal, builder, *, ctx=None, expected=None):
        clock = f.clock
        return sensor.call_preowner(journal, builder, ctx or context(), expected or context(), clock, clock,
                                    now_unix_ms=100_010, expected_bytes=100)
    def failed(self, phase, error, fake=None):
        f = fake or Fake(); journal = ObservationJournal(f.writer); calls = []
        def builder(mark): calls.append(phase); mark(phase); raise error
        result = self.invoke(f, journal, builder)
        self.equal(True, result['error'] is error); self.equal(True, result['journal'] is journal)
        self.equal(None, result['owner']); self.equal(False, result['ownerReturned'])
        self.equal(phase, journal.firstFailure['phase']); self.equal(type(error).__name__, journal.firstFailure['exceptionType'])
        self.equal(False, result['complete']); self.equal('NOT_ADMITTED', result['admission'])
        return f, journal, result, calls
    def test_prepare_first_error(self): self.failed('PREPARE', SensorError('CONTEXT_MISMATCH'))
    def test_ctypes_stage_without_import(self): self.failed('CTYPES_IMPORT', ImportError('비공개 fake import 오류'))
    def test_abi_failure(self):
        _, journal, _, _ = self.failed('ABI', SensorError('WINDOWS_X64_ABI'))
        self.equal('WINDOWS_X64_ABI', journal.firstFailure['code'])
    def test_dll_failure_no_dll_call(self): self.failed('DLL_LOAD', OSError('비공개 fake DLL 오류'))
    def test_export_failure(self): self.failed('EXPORT_BIND', AttributeError('비공개 fake export 오류'))
    def test_callback_table_failure(self): self.failed('CALLBACK_TABLE', MemoryError())
    def test_owner_factory_failure(self): self.failed('OWNER_FACTORY', SensorError('WINDOWS_SENSOR_BIND_BLOCKED'))
    def test_owner_return_boundary_failure(self): self.failed('OWNER_RETURN', RuntimeError('비공개 fake return 오류'))
    def test_partial_record_has_run_source_and_no_proof(self):
        f, journal, _, _ = self.failed('DLL_LOAD', OSError())
        self.equal(1, len(f.writes)); record = journal.records[0]
        self.equal({'runId': 'a'*32, 'sourceCommit': 'b'*40}, record['receiptBinding'])
        row = record['observation']; self.equal(True, row['preOwnerFailure']['callerPhaseReportOnly'])
        self.equal(False, row['preOwnerFailure']['ownerReturned']); self.equal(False, row['complete'])
        self.equal(False, row['apiExecutionVerified']); self.equal(False, row['nativeExecutionProven'])
        self.equal(False, record['durabilityProven']); self.equal(False, record['globalBudgetVerified'])
    def test_writer_failure_secondary(self):
        f = Fake(); f.writer_error = OSError()
        _, journal, _, _ = self.failed('ABI', SensorError('WINDOWS_X64_ABI'), f)
        self.equal('WINDOWS_X64_ABI', journal.firstFailure['code']); self.equal('WRITE_FAILED', journal.secondary[-1]['code'])
    def test_short_write_secondary(self):
        f = Fake(); f.ack_changes['writtenBytes'] = 99
        _, journal, _, _ = self.failed('DLL_LOAD', OSError(), f)
        self.equal('WRITE_UNCONFIRMED', journal.secondary[-1]['code'])
    def test_fsync_unknown_secondary(self):
        f = Fake(); f.ack_changes['fsyncConfirmed'] = None
        _, journal, _, _ = self.failed('EXPORT_BIND', AttributeError(), f)
        self.equal('WRITE_UNCONFIRMED', journal.secondary[-1]['code'])
    def test_cleanup_does_not_replace_first(self):
        _, journal, _, _ = self.failed('ABI', SensorError('WINDOWS_X64_ABI'))
        journal.failure({'code': 'CLEANUP_FAILED', 'exceptionType': 'MemoryError'})
        self.equal('WINDOWS_X64_ABI', journal.firstFailure['code']); self.equal('CLEANUP_FAILED', journal.secondary[-1]['code'])
    def test_retry_zero_no_builder_or_writer_again(self):
        f, journal, _, calls = self.failed('DLL_LOAD', OSError())
        def builder(mark): calls.append('retry'); return None
        result = self.invoke(f, journal, builder)
        self.equal('CAPTURE_RETRY_DENIED', result['error'].code)
        self.equal(['DLL_LOAD'], calls); self.equal(1, len(f.writes))
    def test_context_failure_before_builder(self):
        f = Fake(); journal = ObservationJournal(f.writer); calls = []; ctx = context(); ctx['sourceCommit'] = 'd'*40
        result = self.invoke(f, journal, lambda mark: calls.append(1), ctx=ctx)
        self.equal('CONTEXT_MISMATCH', result['error'].code); self.equal([], calls); self.equal([], f.calls)
        self.equal('PREPARE', journal.firstFailure['phase'])
    def test_bad_clock_identity_before_builder(self):
        f = Fake(); journal = ObservationJournal(f.writer); clock = f.clock; calls = []
        result = sensor.call_preowner(journal, lambda mark: calls.append(1), context(), context(), clock, lambda: 0,
                                       now_unix_ms=100_010, expected_bytes=100)
        self.equal('CLOCK_CALLABLE_MISMATCH', result['error'].code); self.equal([], calls)
    def test_missing_expected_binding_cannot_fake_receipt(self):
        f = Fake(); journal = ObservationJournal(f.writer); bad = context(); bad['runId'] = 'bad'
        result = self.invoke(f, journal, lambda mark: None, ctx=bad, expected=bad)
        self.equal('CONTEXT_IDENTITY', result['error'].code); self.equal([], f.writes)
        self.equal('CONTEXT_IDENTITY', journal.firstFailure['code']); self.equal('WRITE_UNCONFIRMED', journal.secondary[-1]['code'])
    def test_prior_failure_preserved_no_builder(self):
        f = Fake(); journal = ObservationJournal(f.writer); journal.failure({'code': 'FIRST', 'exceptionType': 'OSError'})
        calls = []; self.invoke(f, journal, lambda mark: calls.append(1))
        self.equal('FIRST', journal.firstFailure['code']); self.equal([], calls); self.equal([], f.writes)
    def test_no_owner_return_is_failure(self):
        f = Fake(); journal = ObservationJournal(f.writer); result = self.invoke(f, journal, lambda mark: None)
        self.equal('INVOCATION_OWNER_MISMATCH', result['error'].code); self.equal(False, result['ownerReturned'])
        self.equal('OWNER_RETURN', journal.firstFailure['phase'])
    def test_wrong_owner_journal_rejected(self):
        f = Fake(); journal = ObservationJournal(f.writer); result = self.invoke(f, journal, lambda mark: f.owner())
        self.equal('INVOCATION_OWNER_MISMATCH', result['error'].code); self.equal(None, result['owner'])
    def test_same_journal_handoff_and_postowner_record(self):
        f = Fake(); journal = ObservationJournal(f.writer)
        def builder(mark):
            mark('OWNER_FACTORY'); owner = f.owner(); owner._journal = journal; return owner
        result = self.invoke(f, journal, builder)
        self.equal(None, result['error']); self.equal(True, result['ownerReturned'])
        self.equal(True, result['owner']._journal is journal); self.equal([], f.writes)
        ticket, view = result['owner'].capture('PREPARE', now_unix_ms=100_011)
        summary = result['owner'].record(ticket, view, context(), now_unix_ms=100_012, expected_bytes=100)
        self.equal(None, summary['firstFailure']); self.equal(1, len(journal.records)); self.equal(1, len(f.writes))
    def test_phase_regression_is_not_hidden(self):
        f = Fake(); journal = ObservationJournal(f.writer)
        def builder(mark): mark('DLL_LOAD'); mark('ABI')
        result = self.invoke(f, journal, builder); self.equal('PHASE', result['error'].code)
        self.equal('DLL_LOAD', journal.firstFailure['phase'])
    def test_source_only_native_guards(self):
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in sensor.bind_windows.__code__.co_consts)
        self.equal(True, 'WINDOWS_SENSOR_BIND_BLOCKED' in sensor.SensorInvocation._from_native.__func__.__code__.co_consts)
        self.equal(8, sensor.bind_windows.__code__.co_kwonlyargcount)
        self.equal(7, sensor.SensorInvocation._from_native.__func__.__code__.co_kwonlyargcount)
    def test_static_abi_and_native_import_absence(self):
        self.equal(80, sensor.static_abi()['memory']['size']); self.equal(False, sensor.static_abi()['runtimeVerified'])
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