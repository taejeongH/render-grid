"""기존 Fake/Journal과 메모리 함수 주입만 사용한다. 실제 filesystem/native 호출은 없다."""
import sys
# 이 단일 테스트 interpreter에서는 JSON의 선택적 C 가속기 import도 차단한다.
sys.modules['_json'] = None
import json
from w_sensor0_caller import prepare_caller, save_receipt
from controller_self_windows import call_preowner
from test_w_sensor0_provenance import Fake, context


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def setup(self, fault=None, cap=16000):
        f=Fake(); root=object(); clock=f.clock; ctx=context()
        caller=prepare_caller(ctx, ctx, clock, clock, f.writer, now_unix_ms=100_010,
                              receipt_root=root, reserved_bytes=cap)
        def builder(mark): mark('DLL_LOAD'); raise OSError('공개하지 않을 fake 오류')
        call_preowner(caller['journal'], builder, ctx, ctx, clock, clock, now_unix_ms=100_010, expected_bytes=100)
        files={}; events=[]; owned={}
        def check_root(token,run):
            events.append('root')
            return token is root and run==ctx['runId'] and fault!='root' and not(fault=='root_changed' and len(events)>2)
        def create_new(token,name):
            events.append('create')
            if fault=='collision' or name in files: raise FileExistsError()
            files[name]=b''; handle=object(); owned[handle]=name; return handle
        def write(handle,payload):
            events.append('write')
            if fault=='write': raise OSError()
            files[owned[handle]]=payload
            return len(payload)-1 if fault=='short' else len(payload)
        def stage(name, handle):
            events.append(name)
            if fault==name or (name=='close' and fault=='write_close'): raise OSError()
            if name=='close': owned.pop(handle)
            return None if fault==name+'_unknown' else True
        def publish(token,temporary,final):
            events.append('publish')
            if fault=='publish': raise OSError()
            if fault=='final_collision': files[final]=b'old'
            if final in files: raise FileExistsError()
            files[final]=files.pop(temporary); return True
        def accept(token,name,size):
            events.append('accept'); return fault!='accept' and len(files[name])==size
        storage={'injected_only':True,'check_root':check_root,'create_new':create_new,'write':write,
                 'flush':lambda handle:stage('flush',handle),'fsync':lambda handle:stage('fsync',handle),
                 'close':lambda handle:stage('close',handle),'publish_new':publish,'accept':accept}
        if fault=='write_close':
            def failed_write(handle,payload): events.append('write'); raise OSError()
            storage['write']=failed_write
        return caller,storage,files,events,f
    def failed(self,fault):
        caller,storage,files,events,f=self.setup(fault)
        first=dict(caller['journal'].firstFailure); result=save_receipt(caller,storage)
        self.equal(False,result['storedClaimOnly']); self.equal(first,caller['journal'].firstFailure)
        self.equal(True,len(caller['journal'].secondary)>0); self.equal([],f.calls)
        self.equal(True,events.count('close')<=1)
        return caller,files,events
    def test_normal_custody_unproven(self):
        caller,storage,files,events,f=self.setup(); result=save_receipt(caller,storage)
        self.equal(True,result['storedClaimOnly']); self.equal(False,result['durabilityProven'])
        self.equal(False,result['rootOwnershipVerified']); self.equal(False,result['globalReservationVerified'])
        self.equal(1,len(files)); self.equal(1,events.count('close')); self.equal('accept',events[-1])
        row=json.loads(next(iter(files.values())).decode('utf-8'))
        self.equal(caller['journal'].firstFailure,row['firstFailure']); self.equal([],row['secondary'])
        self.equal(False,row['complete']); self.equal('NOT_ADMITTED',row['admission'])
        self.equal(None,row['threadCount']); self.equal([],f.calls)
        for key in ('apiExecutionVerified','nativeExecutionProven','sourceAttested','runtimeImageAttested'):
            self.equal(False,row[key])
    def test_create_collision(self): self.failed('collision')
    def test_root_rejected(self): self.failed('root')
    def test_root_change(self): self.failed('root_changed')
    def test_short_write(self): self.failed('short')
    def test_write_exception(self): self.failed('write')
    def test_flush_failure(self): self.failed('flush')
    def test_fsync_unknown(self): self.failed('fsync_unknown')
    def test_close_failure(self): self.failed('close')
    def test_publish_failure(self): self.failed('publish')
    def test_final_collision(self):
        _,files,_=self.failed('final_collision'); self.equal(b'old',files['a'*32+'.receipt.json'])
    def test_handoff_rejected(self): self.failed('accept')
    def test_write_then_close_errors(self):
        caller,_,_=self.failed('write_close')
        self.equal(['RECEIPT_WRITE','RECEIPT_CLOSE'],[row['phase'] for row in caller['journal'].secondary])
    def test_retry_no_io(self):
        caller,storage,files,events,_=self.setup(); save_receipt(caller,storage); before=list(events)
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal(before,events)
        self.equal('RECEIPT_REPLAY_DENIED',caller['journal'].secondary[-1]['code'])
    def test_budget_before_create(self):
        caller,storage,_,events,_=self.setup(cap=10); result=save_receipt(caller,storage)
        self.equal(False,result['storedClaimOnly']); self.equal([],events)
    def test_changed_context_path_traversal(self):
        caller,storage,_,events,_=self.setup(); caller['context']['runId']='../escape'
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal([],events)
    def test_missing_injection_gate(self):
        caller,storage,_,events,_=self.setup(); storage['injected_only']=False
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal([],events)
    def test_serialization_failure(self):
        caller,storage,_,events,_=self.setup(); caller['journal'].records.append(object())
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal([],events)
    def test_prepare_invalid_root_and_clock(self):
        f=Fake(); ctx=context(); clock=f.clock
        for root,other in (('../bad',clock),(object(),lambda:0)):
            try: prepare_caller(ctx,ctx,clock,other,f.writer,now_unix_ms=100_010,receipt_root=root,reserved_bytes=1000)
            except Exception: continue
            raise AssertionError('준비 단계가 거부해야 합니다.')
    def test_import_absence(self):
        self.equal(None,sys.modules['_json'])
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native'):
            self.equal(False,name in sys.modules)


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
