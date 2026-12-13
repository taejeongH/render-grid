"""기존 Fake/메모리 receipt fixture로 단일 handoff 조정만 검사한다. native/실제 파일 I/O는 없다."""
import sys
sys.modules['_json']=None
import json
from controller_os_observation import ObservationJournal, SensorError
from controller_self_windows import call_preowner
from w_sensor0_caller import prepare_caller, consume_handoff
from test_w_sensor0_provenance import Fake, context
from test_w_sensor0_receipt import Tests as ReceiptFixture


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def fixture(self, pre_error=None, legacy=False, fault=None):
        base,storage,files,events,f=ReceiptFixture().setup(fault)
        f.writes.clear(); f.clock_values=[10_000_000_000+100*i for i in range(64)]
        clock=f.clock; ctx=context()
        caller=prepare_caller(ctx,ctx,clock,clock,f.writer if legacy else None,now_unix_ms=100_010,
                              receipt_root=base['root'],reserved_bytes=16000)
        def builder(mark):
            mark('OWNER_FACTORY')
            if pre_error is not None: raise pre_error
            owner=f.owner(); owner._journal=caller['journal']; owner._sensor.clock=clock; return owner
        handoff=call_preowner(caller['journal'],builder,ctx,ctx,clock,clock,now_unix_ms=100_010,
                             expected_bytes=100 if legacy else None)
        return caller,handoff,storage,files,events,f,clock
    def run_case(self, fixture, **changes):
        caller,handoff,storage,_,_,_,clock=fixture
        args={'now_unix_ms':lambda:100_010,'expected_bytes':None if caller['journal'].writer is None else 100}
        args.update(changes)
        result=consume_handoff(caller,handoff,storage,context(),clock,clock,**args)
        self.equal(False,result['canProceed']); self.equal(True,result['stop']); self.equal(False,result['complete'])
        self.equal('NOT_ADMITTED',result['admission']); self.equal(False,result['postSnapshotErrorsPersisted'])
        for key in ('durabilityProven','nativeExecutionProven','apiExecutionVerified','sourceAttested','runtimeImageAttested'):
            self.equal(False,result[key])
        return result
    def snapshot(self, files): return json.loads(next(iter(files.values())).decode('utf-8'))
    def test_normal_staging_and_receipt_claim(self):
        fx=self.fixture(); result=self.run_case(fx)
        self.equal(True,result['narrowSuccess']); self.equal(True,result['observationStaged'])
        self.equal(True,result['receipt']['storedClaimOnly']); self.equal(None,result['firstFailure'])
        self.equal(None,self.snapshot(fx[3])['records'][0]['writeClaim']); self.equal(10,len(fx[5].calls))
        self.equal([],fx[5].writes); self.equal(True,fx[0]['journal'] is fx[1]['owner']._journal)
    def test_preowner_failure_is_diagnostic_not_success(self):
        error=OSError('비공개 pre-owner 오류'); fx=self.fixture(error); result=self.run_case(fx)
        self.equal(False,result['narrowSuccess']); self.equal(True,result['error'] is error)
        self.equal('PREOWNER',result['failureStage']); self.equal(True,result['receipt']['storedClaimOnly'])
        self.equal([],fx[5].calls); self.equal(1,len(fx[0]['journal'].records)); self.equal([],result['secondary'])
    def test_malformed_handoff_combinations(self):
        for field,value in (('complete',True),('admission','PASS'),('error',OSError()),('ownerReturned',False),('extra',1)):
            fx=self.fixture(); fx[1][field]=value; result=self.run_case(fx)
            self.equal(False,result['narrowSuccess']); self.equal('INVOCATION_OWNER_MISMATCH',result['firstFailure']['code'])
            self.equal([],fx[5].calls); self.equal([],fx[4])
        fx=self.fixture(); fx=list(fx); fx[1]=[]; self.equal(False,self.run_case(fx)['narrowSuccess'])
    def test_journal_context_replacement_rejected(self):
        for target in ('handoff_journal','owner_journal','owner_context'):
            fx=self.fixture(); foreign=ObservationJournal(None)
            if target=='handoff_journal': fx[1]['journal']=foreign
            elif target=='owner_journal': fx[1]['owner']._journal=foreign
            else: fx[1]['owner']._context['sourceCommit']='d'*40
            result=self.run_case(fx)
            self.equal('INVOCATION_OWNER_MISMATCH',result['firstFailure']['code'])
            self.equal([],fx[5].calls); self.equal([],fx[4]); self.equal(None,foreign.firstFailure)
    def test_expected_context_mismatch(self):
        fx=self.fixture(); expected=context(); expected['sourceCommit']='d'*40
        result=consume_handoff(fx[0],fx[1],fx[2],expected,fx[6],fx[6],now_unix_ms=lambda:100_010)
        self.equal('CONTEXT_MISMATCH',result['firstFailure']['code']); self.equal([],fx[5].calls); self.equal([],fx[4])
    def test_unconfirmed_preowner_origin(self):
        fx=self.fixture(); fx[0]['journal']._preowner_attempted=False; result=self.run_case(fx)
        self.equal('INVOCATION_OWNER_MISMATCH',result['firstFailure']['code']); self.equal([],fx[5].calls)
    def test_used_owner_rejected(self):
        for attribute,value,code in (('_attempted',True,'CAPTURE_RETRY_DENIED'),
                ('_redeemed',True,'RECEIPT_REPLAY_DENIED'),('_ticket',object(),'RECEIPT_REPLAY_DENIED'),
                ('_issued_view',{},'RECEIPT_REPLAY_DENIED'),('_capture',{},'RECEIPT_REPLAY_DENIED')):
            fx=self.fixture(); setattr(fx[1]['owner'],attribute,value); result=self.run_case(fx)
            self.equal(code,result['firstFailure']['code']); self.equal([],fx[5].calls)
    def test_non_mock_owner_rejected_before_capture(self):
        fx=self.fixture(); fx[1]['owner']._binding_kind='OS_REPORTED_UNATTESTED'; result=self.run_case(fx)
        self.equal('WINDOWS_SENSOR_BIND_BLOCKED',result['firstFailure']['code']); self.equal([],fx[5].calls)
    def test_capture_error_private_original_retained(self):
        fx=self.fixture(); error=OSError('비공개 capture 오류')
        def failure(*args,**kwargs): raise error
        fx[1]['owner'].capture=failure; result=self.run_case(fx)
        self.equal(True,result['error'] is error); self.equal('CAPTURE',result['failureStage'])
        self.equal(True,result['receipt']['storedClaimOnly']); self.equal(False,result['narrowSuccess'])
        self.equal([],fx[5].calls)
    def test_interrupt_is_not_success(self):
        fx=self.fixture(); error=KeyboardInterrupt()
        def failure(*args,**kwargs): raise error
        fx[1]['owner'].capture=failure; result=self.run_case(fx)
        self.equal(True,result['error'] is error); self.equal('KeyboardInterrupt',result['firstFailure']['exceptionType'])
        self.equal(False,result['narrowSuccess'])
    def test_record_error_is_not_success(self):
        fx=self.fixture(); error=OSError('비공개 record 오류')
        def failure(*args,**kwargs): raise error
        fx[1]['owner'].record=failure; result=self.run_case(fx)
        self.equal(True,result['error'] is error); self.equal('RECORD',result['failureStage'])
        self.equal(False,result['observationStaged']); self.equal(False,result['narrowSuccess']); self.equal(10,len(fx[5].calls))
    def test_forged_record_summary_rejected(self):
        fx=self.fixture(); fx[1]['owner'].record=lambda *args,**kwargs:{'firstFailure':None}
        result=self.run_case(fx)
        self.equal('INVOCATION_OWNER_MISMATCH',result['firstFailure']['code']); self.equal(False,result['narrowSuccess'])
    def test_api_error_staged_but_not_success(self):
        fx=self.fixture(); fx[5].failure_api='K32GetProcessMemoryInfo'; result=self.run_case(fx)
        self.equal('API_RETURNED_FALSE',result['firstFailure']['code']); self.equal('RECORD',result['failureStage'])
        self.equal(True,result['observationStaged']); self.equal(True,result['receipt']['storedClaimOnly'])
        self.equal(False,result['narrowSuccess'])
    def test_writer_error_keeps_observation(self):
        fx=self.fixture(legacy=True); fx[5].writer_error=OSError(); result=self.run_case(fx)
        self.equal('WRITE_FAILED',result['firstFailure']['code']); self.equal('RECORD',result['failureStage'])
        self.equal(True,result['observationStaged']); self.equal(None,self.snapshot(fx[3])['records'][0]['writeClaim'])
        self.equal(False,result['narrowSuccess'])
    def test_storage_failures_keep_staging(self):
        for fault in ('write','fsync','publish'):
            fx=self.fixture(fault=fault); result=self.run_case(fx)
            self.equal(False,result['receipt']['storedClaimOnly']); self.equal('RECEIPT',result['failureStage'])
            self.equal(True,result['observationStaged']); self.equal(False,result['narrowSuccess'])
    def test_accept_failure_after_snapshot(self):
        fx=self.fixture(fault='accept'); result=self.run_case(fx)
        self.equal('RECEIPT_ACCEPT',result['firstFailure']['phase']); self.equal(False,result['narrowSuccess'])
        self.equal(None,self.snapshot(fx[3])['firstFailure']); self.equal(True,result['receiptCallJournalChanged'])
    def test_preowner_then_accept_preserves_error_order(self):
        error=OSError(); fx=self.fixture(error,fault='accept'); result=self.run_case(fx)
        self.equal(True,result['error'] is error); self.equal('OSError',result['firstFailure']['exceptionType'])
        self.equal('RECEIPT_ACCEPT',result['secondary'][-1]['phase']); self.equal([],self.snapshot(fx[3])['secondary'])
        self.equal(result['secondary'],result['receiptCallSecondary']); self.equal(False,result['narrowSuccess'])
    def test_replay_same_journal_even_new_caller_dict(self):
        fx=self.fixture(); self.equal(True,self.run_case(fx)['narrowSuccess'])
        events=list(fx[4]); calls=list(fx[5].calls); copied=dict(fx[0]); copied['receiptAttempted']=False
        result=consume_handoff(copied,fx[1],fx[2],context(),fx[6],fx[6],now_unix_ms=lambda:100_010)
        self.equal(False,result['narrowSuccess']); self.equal('CAPTURE_RETRY_DENIED',result['firstFailure']['code'])
        self.equal(events,fx[4]); self.equal(calls,fx[5].calls)
    def test_root_rejected_or_lost(self):
        fx=self.fixture(fault='root'); result=self.run_case(fx)
        self.equal('ROOT',result['failureStage']); self.equal(None,result['receipt']); self.equal([],fx[5].calls)
        fx=self.fixture(); original=fx[2]['check_root']; counts=[0]
        def changed(token,run):
            counts[0]+=1; return original(token,run) if counts[0]==1 else False
        fx[2]['check_root']=changed; result=self.run_case(fx)
        self.equal('RECEIPT_ROOT',result['firstFailure']['phase']); self.equal({},fx[3])
        self.equal(False,result['narrowSuccess'])
    def test_initial_time_or_clock_error_stops_capture(self):
        fx=self.fixture(); fx[5].clock_values=[111_000_000_000]; result=self.run_case(fx)
        self.equal('PERIOD_EXPIRED',result['firstFailure']['code']); self.equal([],fx[5].calls); self.equal([],fx[4])
        fx=self.fixture(); error=OSError(); fx[5].clock_values=[error]; result=self.run_case(fx)
        self.equal(True,result['error'] is error); self.equal(None,result['receipt']); self.equal([],fx[5].calls)
    def test_clock_domain_mismatch_stops_capture(self):
        fx=self.fixture(); result=consume_handoff(fx[0],fx[1],fx[2],context(),fx[6],lambda:0,now_unix_ms=lambda:100_010)
        self.equal('CLOCK_CALLABLE_MISMATCH',result['firstFailure']['code']); self.equal([],fx[5].calls)
    def test_expired_capture_context_only_diagnostic(self):
        fx=self.fixture(); values=iter((100_010,130_000)); result=self.run_case(fx,now_unix_ms=lambda:next(values))
        self.equal('SOURCE_FRESHNESS',result['firstFailure']['code']); self.equal('CAPTURE',result['failureStage'])
        self.equal([],fx[5].calls); self.equal(True,result['receipt']['storedClaimOnly']); self.equal(False,result['narrowSuccess'])
    def test_after_receipt_deadline_does_not_rewrite_file(self):
        fx=self.fixture(); fx[5].clock_values=[10_000_000_000+100*i for i in range(7)]+[131_000_000_000]
        result=self.run_case(fx)
        self.equal('PERIOD_EXPIRED',result['firstFailure']['code']); self.equal('RECEIPT',result['failureStage'])
        self.equal(True,result['receipt']['storedClaimOnly']); self.equal(False,result['narrowSuccess'])
        self.equal(None,self.snapshot(fx[3])['firstFailure']); self.equal(True,result['receiptCallJournalChanged'])
    def test_prepare_boundary_not_claimed_covered(self):
        try: consume_handoff({},None,None,context(),lambda:0,lambda:0,now_unix_ms=lambda:100_010)
        except SensorError as error: self.equal('WRITER',error.code); return
        raise AssertionError('Journal이 없는 caller는 거부해야 합니다.')
    def test_import_absence(self):
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native','w_sensor0_filesystem'):
            self.equal(False,name in sys.modules)

    def test_root_precheck_journal_swap_stops_before_capture(self):
        fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
        def swap(*args): fx[0]['journal']=foreign; return True
        fx[2]['check_root']=swap; result=self.run_case(fx)
        self.equal('INVOCATION_OWNER_MISMATCH',original.firstFailure['code'])
        self.equal(False,result['narrowSuccess']); self.equal(None,result['receipt'])
        self.equal([],fx[5].calls); self.equal([],fx[4]); self.equal(False,fx[0]['receiptAttempted'])
        self.equal(True,fx[0]['journal'] is foreign); self.equal(None,foreign.firstFailure)

    def test_save_callbacks_journal_swap_stops_remaining_storage(self):
        for name in ('check_root','create_new','write','flush','fsync','close','publish_new','accept'):
            fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
            callback=fx[2][name]; calls=[0]
            def swap(*args):
                calls[0]+=1; value=callback(*args)
                if name!='check_root' or calls[0]==2: fx[0]['journal']=foreign
                return value
            fx[2][name]=swap; result=self.run_case(fx)
            self.equal(False,result['narrowSuccess']); self.equal(True,result['stop'])
            self.equal(False,result['receipt']['storedClaimOnly'])
            self.equal('INVOCATION_OWNER_MISMATCH',original.firstFailure['code'])
            self.equal(1,len(original.records)); self.equal(None,original.records[0]['writeClaim'])
            self.equal(None,foreign.firstFailure); self.equal([],foreign.records)
            self.equal(True,fx[0]['journal'] is foreign); self.equal(True,fx[0]['receiptAttempted'])
            self.equal(1,len([row for row in [original.firstFailure]+original.secondary
                              if row['code']=='INVOCATION_OWNER_MISMATCH']))
            if name in ('check_root','create_new','write','flush','fsync','close'):
                self.equal(False,'publish' in fx[4]); self.equal(False,'accept' in fx[4])
            if name=='publish_new': self.equal(False,'accept' in fx[4])
            self.equal(0 if name=='check_root' else 1,fx[4].count('close'))
            if name=='accept': self.equal(1,len(self.snapshot(fx[3])['records']))

    def test_capture_record_callbacks_journal_swap_keep_original_staging(self):
        for name in ('capture','record'):
            fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
            callback=getattr(fx[1]['owner'],name); at_swap=[]; callback_calls=[]
            def swap(*args,**kwargs):
                callback_calls.append(name); value=callback(*args,**kwargs)
                at_swap.append(list(fx[4])); fx[0]['journal']=foreign; return value
            setattr(fx[1]['owner'],name,swap); result=self.run_case(fx)
            self.equal(False,result['narrowSuccess']); self.equal(None,result['receipt'])
            self.equal('INVOCATION_OWNER_MISMATCH',original.firstFailure['code'])
            self.equal(1 if name=='record' else 0,len(original.records))
            # 교체 전 root 사전검사는 허용하며 교체 후에는 storage 이벤트가 추가되면 안 된다.
            self.equal([['root']],at_swap); self.equal(at_swap[0],fx[4]); self.equal([name],callback_calls)
            self.equal([],original.secondary); self.equal(False,fx[0]['receiptAttempted'])
            self.equal(True,fx[1]['owner']._attempted); self.equal(name=='record',fx[1]['owner']._redeemed)
            self.equal(10,len(fx[5].calls)); self.equal(True,fx[0]['journal'] is foreign)
            self.equal(None,foreign.firstFailure); self.equal([],foreign.secondary); self.equal([],foreign.records)

    def test_clock_swap_immediately_before_save_prevents_storage(self):
        fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None); calls=[0]
        def clock():
            calls[0]+=1
            if calls[0]==7: fx[0]['journal']=foreign
            return 10_000_000_000+calls[0]*100
        fx[1]['owner']._sensor.clock=clock
        result=consume_handoff(fx[0],fx[1],fx[2],context(),clock,clock,now_unix_ms=lambda:100_010)
        self.equal(False,result['narrowSuccess']); self.equal(None,result['receipt'])
        self.equal('INVOCATION_OWNER_MISMATCH',original.firstFailure['code'])
        self.equal(1,len(original.records)); self.equal(False,fx[0]['receiptAttempted'])
        self.equal(['root'],fx[4])

    def test_swap_and_writer_exception_preserve_original_error_then_identity(self):
        fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
        def failed(*args): fx[0]['journal']=foreign; raise OSError('비공개 저장 실패')
        fx[2]['write']=failed; result=self.run_case(fx)
        self.equal('WRITE_FAILED',original.firstFailure['code'])
        self.equal('OSError',original.firstFailure['exceptionType'])
        self.equal('INVOCATION_OWNER_MISMATCH',original.secondary[-1]['code'])
        self.equal(1,len(original.records)); self.equal(1,fx[4].count('close'))
        self.equal(False,result['narrowSuccess']); self.equal(None,foreign.firstFailure)

    def test_preowner_failure_then_swap_preserves_first_and_replay(self):
        error=OSError('비공개 최초 오류'); fx=self.fixture(error)
        original=fx[0]['journal']; first=dict(original.firstFailure); foreign=ObservationJournal(None)
        def swap(*args): fx[0]['journal']=foreign; return True
        fx[2]['check_root']=swap; result=self.run_case(fx)
        self.equal(first,original.firstFailure); self.equal(True,result['error'] is error)
        self.equal('INVOCATION_OWNER_MISMATCH',original.secondary[-1]['code'])
        self.equal(1,len(original.records)); self.equal(None,foreign.firstFailure)
        copied=dict(fx[0]); copied['journal']=original
        result=consume_handoff(copied,fx[1],fx[2],context(),fx[6],fx[6],now_unix_ms=lambda:100_010)
        self.equal(False,result['narrowSuccess']); self.equal([],fx[4]); self.equal([],fx[5].calls)

    def test_foreign_journal_accept_true_cannot_claim_success(self):
        fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
        foreign.records.append({'別': '다른 Journal 내용'})
        def accept(*args): fx[0]['journal']=foreign; return True
        fx[2]['accept']=accept; result=self.run_case(fx)
        self.equal(False,result['receipt']['storedClaimOnly']); self.equal(False,result['narrowSuccess'])
        self.equal(1,len(original.records)); self.equal([{'別':'다른 Journal 내용'}],foreign.records)
        self.equal(None,foreign.firstFailure); self.equal(1,len(self.snapshot(fx[3])['records']))

    def test_swap_cleanup_error_is_secondary_without_double_close(self):
        fx=self.fixture(); original=fx[0]['journal']; foreign=ObservationJournal(None)
        create=fx[2]['create_new']; closed=[]
        def swap(*args):
            handle=create(*args); fx[0]['journal']=foreign; return handle
        def close(handle): closed.append(handle); raise OSError('비공개 정리 실패')
        fx[2]['create_new']=swap; fx[2]['close']=close; result=self.run_case(fx)
        self.equal('INVOCATION_OWNER_MISMATCH',original.firstFailure['code'])
        self.equal('WRITE_FAILED',original.secondary[-1]['code']); self.equal(1,len(closed))
        self.equal(False,result['narrowSuccess']); self.equal(False,result['receipt']['storedClaimOnly'])
        self.equal(1,len(fx[3])); self.equal(None,foreign.firstFailure)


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
