"""기존 Fake/메모리 receipt fixture만 재사용하는 staging 직접 subset. 실제 native/file I/O는 없다."""
import sys
sys.modules['_json']=None
import json
from controller_os_observation import ObservationJournal, SensorError, copy_value
from controller_self_windows import call_preowner
from test_w_sensor0_provenance import Fake, context
from test_w_sensor0_receipt import Tests as ReceiptFixture


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def binding(self): return {'runId':'a'*32,'sourceCommit':'b'*40}
    def row(self, api_failure=False):
        f=Fake()
        if api_failure: f.failure_api='K32GetProcessMemoryInfo'
        owner=f.owner(); ticket,view=owner.capture('PREPARE',now_unix_ms=100_010)
        summary=owner.record(ticket,view,context(),now_unix_ms=100_011,expected_bytes=100)
        return copy_value(summary['records'][0]['observation'])
    def staged(self, row=None):
        row=self.row() if row is None else row; journal=ObservationJournal(None)
        result=journal.record_partial(row,None,receipt_binding=self.binding())
        self.equal(1,len(journal.records)); self.equal(None,journal.records[0]['writeClaim'])
        self.equal(False,journal.records[0]['durabilityProven'])
        return journal,row,result
    def caller(self, journal):
        caller,storage,files,events,_=ReceiptFixture().setup()
        caller['journal']=journal
        return caller,storage,files,events
    def written(self, files): return json.loads(next(iter(files.values())).decode('utf-8'))
    def test_explicit_staging_no_ack(self):
        journal,row,result=self.staged()
        self.equal(True,result); self.equal(None,journal.firstFailure)
        self.equal(None,journal.records[0]['expectedBytes']); self.equal(row,journal.records[0]['observation'])
    def test_stage_raw_api_error(self):
        journal,row,result=self.staged(self.row(True))
        self.equal(False,result); self.equal('API_RETURNED_FALSE',journal.firstFailure['code'])
        self.equal(row['rawObservation'],journal.records[0]['observation']['rawObservation'])
    def test_writer_raise_preserves_partial_and_first(self):
        row=self.row(True); f=Fake(); f.writer_error=OSError('비공개 writer 오류'); journal=ObservationJournal(f.writer)
        self.equal(False,journal.record_partial(row,100,receipt_binding=self.binding()))
        self.equal('API_RETURNED_FALSE',journal.firstFailure['code']); self.equal('WRITE_FAILED',journal.secondary[-1]['code'])
        self.equal(row,journal.records[0]['observation']); self.equal(None,journal.records[0]['writeClaim'])
        self.equal(1,len(f.writes))
    def test_short_ack_keeps_row(self):
        f=Fake(); f.ack_changes['writtenBytes']=99; journal=ObservationJournal(f.writer); row=self.row()
        self.equal(False,journal.record_partial(row,100,receipt_binding=self.binding()))
        self.equal(None,journal.records[0]['writeClaim']); self.equal('WRITE_UNCONFIRMED',journal.firstFailure['code'])
        self.equal(1,len(f.writes))
    def test_fsync_unknown_keeps_row(self):
        f=Fake(); f.ack_changes['fsyncConfirmed']=None; journal=ObservationJournal(f.writer)
        self.equal(False,journal.record_partial(self.row(),100,receipt_binding=self.binding()))
        self.equal(1,len(journal.records)); self.equal(None,journal.records[0]['writeClaim'])
    def test_returned_none_is_failure_not_stage_mode(self):
        calls=[]
        def writer(row): calls.append(row); return None
        journal=ObservationJournal(writer)
        self.equal(False,journal.record_partial(self.row(),100,receipt_binding=self.binding()))
        self.equal('WRITE_UNCONFIRMED',journal.firstFailure['code']); self.equal(1,len(calls))
        self.equal(None,journal.records[0]['writeClaim'])
    def test_legacy_valid_mock_ack_kept_without_proof(self):
        f=Fake(); journal=ObservationJournal(f.writer)
        self.equal(True,journal.record_partial(self.row(),100,receipt_binding=self.binding()))
        self.equal(100,journal.records[0]['writeClaim']['writtenBytes'])
        self.equal(False,journal.records[0]['durabilityProven']); self.equal(1,len(f.writes))
    def test_invalid_complete_row_not_staged(self):
        row=self.row(); row['complete']=True; journal=ObservationJournal(None)
        self.equal(False,journal.record_partial(row,None)); self.equal([],journal.records)
    def test_forged_api_proof_not_staged(self):
        row=self.row(); row['apiExecutionVerified']=True; journal=ObservationJournal(None)
        self.equal(False,journal.record_partial(row,None)); self.equal([],journal.records)
    def test_forged_native_proof_not_staged(self):
        row=self.row(); row['nativeExecutionProven']=True; journal=ObservationJournal(None)
        self.equal(False,journal.record_partial(row,None)); self.equal([],journal.records)
    def test_invalid_binding_not_staged(self):
        journal=ObservationJournal(None)
        self.equal(False,journal.record_partial(self.row(),None,receipt_binding={'runId':'wrong'}))
        self.equal([],journal.records)
    def test_existing_first_unchanged(self):
        journal=ObservationJournal(None); first={'phase':'ABI','code':'FIRST','exceptionType':'SensorError'}
        journal.failure(first); self.equal(False,journal.record_partial(self.row(),None))
        self.equal(first,journal.firstFailure); self.equal('RECORD_AFTER_FAILURE',journal.secondary[0]['code'])
        self.equal([],journal.records)
    def test_preowner_byte_error_still_secondary(self):
        journal=ObservationJournal(None)
        journal.record_preowner_failure(context(),'ABI',SensorError('WINDOWS_X64_ABI'),0)
        self.equal('WINDOWS_X64_ABI',journal.firstFailure['code'])
        self.equal('WRITE_UNCONFIRMED',journal.secondary[0]['code']); self.equal([],journal.records)
    def test_preowner_staged_without_duplicate(self):
        journal=ObservationJournal(None)
        self.equal(False,journal.record_preowner_failure(context(),'ABI',SensorError('WINDOWS_X64_ABI'),None))
        self.equal([],journal.secondary); self.equal(1,len(journal.records))
        self.equal([journal.firstFailure],journal.records[0]['observation']['errors'])
        self.equal(None,journal.records[0]['writeClaim'])
    def test_stage_copies_observation(self):
        journal,row,_=self.staged(); original=copy_value(journal.records[0]['observation'])
        row['rawObservation']['events'].clear()
        self.equal(original,journal.records[0]['observation'])
    def test_snapshot_contains_staging_no_disk_claim(self):
        journal,_,_=self.staged(); caller,storage,files,_=self.caller(journal)
        from w_sensor0_caller import save_receipt
        result=save_receipt(caller,storage); self.equal(True,result['storedClaimOnly'])
        snapshot=self.written(files)
        self.equal(None,snapshot['records'][0]['writeClaim']); self.equal(None,snapshot['records'][0]['expectedBytes'])
        self.equal(False,result['durabilityProven']); self.equal(False,snapshot['complete'])
    def test_snapshot_keeps_failed_writer_raw(self):
        row=self.row(True); f=Fake(); f.writer_error=OSError(); journal=ObservationJournal(f.writer)
        journal.record_partial(row,100,receipt_binding=self.binding()); caller,storage,files,_=self.caller(journal)
        from w_sensor0_caller import save_receipt
        self.equal(True,save_receipt(caller,storage)['storedClaimOnly']); snapshot=self.written(files)
        self.equal('API_RETURNED_FALSE',snapshot['firstFailure']['code'])
        self.equal('WRITE_FAILED',snapshot['secondary'][-1]['code'])
        self.equal(row['rawObservation'],snapshot['records'][0]['observation']['rawObservation'])
    def test_accept_failure_late_secondary_not_rewritten(self):
        journal,_,_=self.staged(self.row(True)); caller,storage,files,_=self.caller(journal)
        storage['accept']=lambda *args:False
        before=copy_value(journal.secondary)
        from w_sensor0_caller import save_receipt
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly'])
        self.equal('API_RETURNED_FALSE',journal.firstFailure['code'])
        self.equal('RECEIPT_ACCEPT',journal.secondary[-1]['phase'])
        self.equal(before,self.written(files)['secondary'])
    def test_storage_write_failure_preserves_staging(self):
        journal,row,_=self.staged(self.row(True)); caller,storage,_,_=self.caller(journal)
        def failure(*args): raise OSError()
        storage['write']=failure
        from w_sensor0_caller import save_receipt
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly'])
        self.equal('API_RETURNED_FALSE',journal.firstFailure['code']); self.equal('RECEIPT_WRITE',journal.secondary[-1]['phase'])
        self.equal(row,journal.records[0]['observation'])
    def test_final_save_retry_has_no_io(self):
        journal,_,_=self.staged(); caller,storage,_,events=self.caller(journal)
        from w_sensor0_caller import save_receipt
        save_receipt(caller,storage); before=list(events)
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal(before,events)
    def test_owner_record_ticket_retry_unchanged(self):
        f=Fake(); owner=f.owner(); owner._journal=ObservationJournal(None)
        ticket,view=owner.capture('PREPARE',now_unix_ms=100_010)
        summary=owner.record(ticket,view,context(),now_unix_ms=100_011,expected_bytes=None)
        self.equal(None,summary['firstFailure']); self.equal(None,summary['records'][0]['writeClaim'])
        summary=owner.record(ticket,view,context(),now_unix_ms=100_012,expected_bytes=None)
        self.equal('RECEIPT_REPLAY_DENIED',summary['firstFailure']['code']); self.equal(1,len(summary['records']))
        self.equal(10,len(f.calls))
    def test_none_byte_is_not_legacy_writer_fallback(self):
        f=Fake(); journal=ObservationJournal(f.writer)
        self.equal(False,journal.record_partial(self.row(),None)); self.equal([],f.writes); self.equal([],journal.records)
    def test_preowner_retry_unchanged(self):
        f=Fake(); clock=f.clock; journal=ObservationJournal(None); calls=[]
        def failure(mark): calls.append(1); mark('ABI'); raise SensorError('WINDOWS_X64_ABI')
        result=call_preowner(journal,failure,context(),context(),clock,clock,now_unix_ms=100_010,expected_bytes=None)
        self.equal('WINDOWS_X64_ABI',result['error'].code)
        result=call_preowner(journal,failure,context(),context(),clock,clock,now_unix_ms=100_011,expected_bytes=None)
        self.equal('CAPTURE_RETRY_DENIED',result['error'].code); self.equal([1],calls)
        self.equal(1,len(journal.records)); self.equal(1,len(journal.secondary))
    def test_bad_writer_rejected_not_fallback(self):
        try: ObservationJournal(False)
        except SensorError as error: self.equal('WRITER',error.code); return
        raise AssertionError('잘못된 writer를 staging으로 취급하면 안 됩니다.')
    def test_import_absence_and_proof_false(self):
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native','w_sensor0_filesystem'):
            self.equal(False,name in sys.modules)
        journal,_,_=self.staged(); row=journal.records[0]['observation']
        for key in ('apiExecutionVerified','nativeExecutionProven','sourceAttested','runtimeImageAttested'):
            self.equal(False,row.get(key,False))
        self.equal(None,row['threadCount']); self.equal(False,row['complete']); self.equal('NOT_ADMITTED',row['admission'])


if __name__=='__main__':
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
