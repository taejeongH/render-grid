"""pre-owner 최초 오류 순서만 검증한다. 기존 Fake를 사용하며 native 호출은 없다."""
import sys
from controller_os_observation import ObservationJournal, SensorError, copy_value
from test_w_sensor0_provenance import Fake, context
import controller_self_windows as sensor


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def run_case(self, size=100, *, ctx=None, fake=None, error=None):
        f = fake or Fake(); journal = ObservationJournal(f.writer)
        error = error or OSError('공개하지 않을 원형 오류')
        first = {'phase': 'DLL_LOAD', 'code': error.code if isinstance(error, SensorError) else 'OBSERVATION_UNKNOWN',
                 'exceptionType': type(error).__name__}
        result = journal.record_preowner_failure(context() if ctx is None else ctx, 'DLL_LOAD', error, size)
        self.equal(False, result); self.equal(first, journal.firstFailure)
        self.equal(False, first in journal.secondary)
        return f, journal, first
    def bad_size(self, size):
        f, journal, _ = self.run_case(size)
        self.equal([], f.writes); self.equal([], journal.records)
        self.equal(['WRITE_UNCONFIRMED'], [row['code'] for row in journal.secondary])
    def retained(self, fake, journal, first, code, exception_type=None):
        # 유효한 관측은 writer 실패 뒤에도 남지만 ack/영속 proof로 승격되지 않는다.
        self.equal(1, len(fake.writes)); self.equal(1, len(journal.records))
        record = journal.records[0]
        self.equal(fake.writes[0], record['observation']); self.equal([first], record['observation']['errors'])
        self.equal(None, record['writeClaim']); self.equal(100, record['expectedBytes'])
        self.equal({'runId': 'a'*32, 'sourceCommit': 'b'*40}, record['receiptBinding'])
        self.equal(first, journal.firstFailure); self.equal(False, first in journal.secondary)
        self.equal([{'code': code, 'exceptionType': exception_type}], journal.secondary)
        for key in ('durabilityProven', 'reservationVerified', 'globalBudgetVerified'):
            self.equal(False, record[key])
        self.equal(False, record['observation']['complete']); self.equal('NOT_ADMITTED', record['observation']['admission'])
        self.equal([], fake.calls)
    def test_zero(self): self.bad_size(0)
    def test_negative(self): self.bad_size(-1)
    def test_missing_none(self): self.bad_size(None)
    def test_string(self): self.bad_size('100')
    def test_bool(self): self.bad_size(True)
    def test_float(self): self.bad_size(100.0)
    def test_over_limit(self): self.bad_size(16*1024*1024+1)
    def test_bad_context(self):
        f, journal, _ = self.run_case(ctx={'runId': 'bad', 'sourceCommit': 'b'*40})
        self.equal([], f.writes); self.equal('WRITE_UNCONFIRMED', journal.secondary[0]['code'])
        self.equal([], journal.records)
    def test_bad_context_type(self):
        f, journal, _ = self.run_case(ctx=[])
        self.equal([], f.writes); self.equal(1, len(journal.secondary))
        self.equal([], journal.records)
    def test_valid_ack_no_duplicate(self):
        f, journal, first = self.run_case()
        self.equal(1, len(f.writes)); self.equal([], journal.secondary); self.equal(1, len(journal.records))
        record = journal.records[0]; self.equal([first], record['observation']['errors'])
        self.equal({'runId': 'a'*32, 'sourceCommit': 'b'*40}, record['receiptBinding'])
        self.equal(False, record['durabilityProven']); self.equal(False, record['observation']['complete'])
        self.equal('NOT_ADMITTED', record['observation']['admission'])
    def test_sensor_code_preserved(self):
        _, journal, _ = self.run_case(0, error=SensorError('WINDOWS_X64_ABI'))
        self.equal('WINDOWS_X64_ABI', journal.firstFailure['code'])
    def test_writer_short(self):
        f=Fake(); f.ack_changes['writtenBytes']=99
        f, journal, first = self.run_case(fake=f)
        self.retained(f, journal, first, 'WRITE_UNCONFIRMED')
    def test_writer_exception(self):
        f=Fake(); f.writer_error=OSError('공개하지 않을 writer 오류')
        f, journal, first = self.run_case(fake=f)
        self.retained(f, journal, first, 'WRITE_FAILED', 'OSError')
    def test_fsync_unknown(self):
        f=Fake(); f.ack_changes['fsyncConfirmed']=None
        f, journal, first=self.run_case(fake=f)
        self.retained(f, journal, first, 'WRITE_UNCONFIRMED')
    def test_binding_mismatch_ack(self):
        f=Fake(); f.ack_changes['runId']='d'*32
        f, journal, first=self.run_case(fake=f)
        self.retained(f, journal, first, 'WRITE_UNCONFIRMED')
    def test_preexisting_first(self):
        f=Fake(); journal=ObservationJournal(f.writer); first={'code':'ORIGINAL','exceptionType':'MemoryError'}
        journal.failure(first)
        journal.record_preowner_failure(context(), 'ABI', SensorError('WINDOWS_X64_ABI'), 0)
        self.equal(first, journal.firstFailure); self.equal(1, len(journal.secondary)); self.equal([], f.writes)
        self.equal([], journal.records)
    def test_retry_and_cleanup(self):
        f, journal, first=self.run_case()
        journal.record_preowner_failure(context(), 'ABI', SensorError('SECOND'), 100)
        journal.failure({'code':'CLEANUP_FAILED','exceptionType':'OSError'})
        self.equal(first, journal.firstFailure); self.equal(1, len(f.writes)); self.equal(1, len(journal.records))
        self.equal(['SECOND','CLEANUP_FAILED'], [row['code'] for row in journal.secondary])
        self.equal([first], journal.records[0]['observation']['errors'])
        self.equal(False, journal.records[0]['durabilityProven'])
    def test_invalid_row_after_registered_first(self):
        f=Fake(); journal=ObservationJournal(f.writer); first={'phase':'ABI','code':'FIRST','exceptionType':'SensorError'}
        journal.failure(first); saved=journal.firstFailure
        journal.record_partial(None, 100, _preowner_first=saved)
        self.equal(first, journal.firstFailure); self.equal('OBSERVATION_ADMISSION_INVALID', journal.secondary[0]['code'])
        self.equal([], f.writes)
        self.equal([], journal.records)
    def test_invalid_binding_after_registered_first(self):
        f, source, _=self.run_case(); row=copy_value(source.records[0]['observation'])
        journal=ObservationJournal(f.writer); journal.failure(row['errors'][0]); first=journal.firstFailure
        journal.record_partial(row, 100, receipt_binding={'runId':'wrong'}, _preowner_first=first)
        self.equal(first, journal.firstFailure); self.equal('WRITE_UNCONFIRMED', journal.secondary[0]['code'])
        self.equal(1, len(f.writes))
        self.equal([], journal.records)
    def test_postowner_semantics_unchanged(self):
        f, source, _=self.run_case(); row=copy_value(source.records[0]['observation'])
        journal=ObservationJournal(f.writer)
        journal.record_partial(row, 0)
        self.equal('WRITE_UNCONFIRMED', journal.firstFailure['code'])
        journal.record_partial(row, 100)
        self.equal('RECORD_AFTER_FAILURE', journal.secondary[0]['code']); self.equal(1, len(f.writes))
        self.equal([], journal.records)
    def test_import_absence_and_no_proof(self):
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native'):
            self.equal(False, name in sys.modules)
        f, journal, _=self.run_case(); row=journal.records[0]['observation']
        for key in ('apiExecutionVerified','nativeExecutionProven','sourceAttested','runtimeImageAttested'):
            self.equal(False, row[key])
        self.equal(None, row['threadCount']); self.equal([], f.calls)


if __name__ == '__main__':
    suite=Tests(); names=sorted(name for name in dir(suite) if name.startswith('test_')); passed=0
    for name in names:
        try:
            getattr(suite,name)(); passed+=1; print('PASS '+name)
        except BaseException as failure:
            failed=int(isinstance(failure,AssertionError)); errors=1-failed
            print('FAIL '+name+' '+type(failure).__name__)
            print('SUMMARY planned='+str(len(names))+' pass='+str(passed)+' fail='+str(failed)
                  +' errors='+str(errors)+' skip=0 not_run='+str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned='+str(len(names))+' pass='+str(passed)+' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')
