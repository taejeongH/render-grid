"""승인된 UUID 임시 root 한 곳에서만 실제 receipt I/O를 검사한다. 센서 실행은 없다."""
import sys
sys.modules['_json'] = None
import json
import os
from pathlib import Path
import time
from controller_self_windows import call_preowner
from test_w_sensor0_provenance import Fake, context
from w_sensor0_caller import prepare_caller, save_receipt
from w_sensor0_filesystem import ReceiptFilesystem


class Tests:
    def __init__(self, filesystem):
        self.fs=filesystem; self.number=0; self.cases=[]; self.extra_reads=0; self.extra_writes=0
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def setup(self, cap=16000):
        self.number+=1; f=Fake(); ctx=context(); ctx['runId']=format(self.number,'032x')
        clock=f.clock
        caller=prepare_caller(ctx,ctx,clock,clock,f.writer,now_unix_ms=100_010,
                              receipt_root=self.fs.token,reserved_bytes=cap)
        def builder(mark): mark('DLL_LOAD'); raise OSError('비공개 fake pre-owner 오류')
        call_preowner(caller['journal'],builder,ctx,ctx,clock,clock,now_unix_ms=100_010,expected_bytes=100)
        return caller,self.fs.storage(ctx['runId'],ctx['sourceCommit']),ctx
    def store(self, caller, storage, expected, label):
        first=dict(caller['journal'].firstFailure); result=save_receipt(caller,storage)
        self.equal(expected,result['storedClaimOnly']); self.equal(first,caller['journal'].firstFailure)
        self.equal(False,result['durabilityProven']); self.equal('NOT_ADMITTED',result['admission'])
        self.cases.append({'case':label,'storedClaimOnly':result['storedClaimOnly'],
            'firstFailure':caller['journal'].firstFailure,'secondary':caller['journal'].secondary,
            'filesAfter':self.fs.inventory()})
        return result
    def read_known(self, name, limit):
        self.fs.check_root(self.fs.token,'0'*32)
        path=self.fs.root/name
        self.equal(True,path in self.fs.files)
        with path.open('rb') as file: data=file.read(limit)
        self.extra_reads+=len(data)
        self.equal(True,self.extra_reads<16*1024*1024)
        return data
    def seed(self, storage, ctx, final):
        name=ctx['runId']+'.partial.json'; handle=storage['create_new'](self.fs.token,name)
        storage['write'](handle,b'old'); storage['flush'](handle); storage['fsync'](handle); storage['close'](handle)
        if final: storage['publish_new'](self.fs.token,name,ctx['runId']+'.receipt.json')
    def test_normal_utf8_readback(self):
        caller,storage,ctx=self.setup()
        # clock identity와 분리해 기존 Journal 진단 문자열의 UTF-8 roundtrip을 검사한다.
        caller['journal'].failure({'phase':'한글 진단 fixture','code':'WRITE_UNCONFIRMED','exceptionType':None})
        self.store(caller,storage,True,'normal')
        payload=self.read_known(ctx['runId']+'.receipt.json',16000)
        self.equal(True,'한글 진단 fixture'.encode('utf-8') in payload)
        row=json.loads(payload.decode('utf-8')); self.equal(ctx,row['context'])
        self.equal(caller['journal'].secondary,row['secondary'])
        self.equal(caller['journal'].firstFailure,row['firstFailure']); self.equal(False,row['complete'])
        self.equal(None,row['threadCount'])
        for key in ('apiExecutionVerified','nativeExecutionProven','sourceAttested','runtimeImageAttested'):
            self.equal(False,row[key])
    def test_existing_temporary_preserved(self):
        caller,storage,ctx=self.setup(); self.seed(storage,ctx,False)
        self.store(caller,storage,False,'temp_collision')
        self.equal(b'old',self.read_known(ctx['runId']+'.partial.json',4))
    def test_existing_final_preserved(self):
        caller,storage,ctx=self.setup(); self.seed(storage,ctx,True)
        self.store(caller,storage,False,'final_collision')
        self.equal(b'old',self.read_known(ctx['runId']+'.receipt.json',4))
        self.equal(True,(self.fs.root/(ctx['runId']+'.partial.json')).exists())
    def test_short_write(self):
        caller,storage,ctx=self.setup(); write=storage['write']
        storage['write']=lambda handle,payload:write(handle,payload[:-1])
        self.store(caller,storage,False,'injected_short_actual_write')
    def test_flush_unknown(self):
        caller,storage,_=self.setup(); storage['flush']=lambda handle:None
        self.store(caller,storage,False,'injected_flush_unknown')
    def test_fsync_exception(self):
        caller,storage,_=self.setup()
        def failure(handle): raise OSError('주입 fsync 실패')
        storage['fsync']=failure; self.store(caller,storage,False,'injected_fsync_failure')
    def test_close_report_failure_after_close(self):
        caller,storage,_=self.setup(); close=storage['close']
        def failure(handle): close(handle); raise OSError('실제 close 후 주입 보고 실패')
        storage['close']=failure; self.store(caller,storage,False,'injected_close_report_failure')
    def test_publish_exception(self):
        caller,storage,_=self.setup()
        def failure(*args): raise OSError('주입 publish 실패')
        storage['publish_new']=failure; self.store(caller,storage,False,'injected_publish_failure')
    def test_accept_content_mutation(self):
        caller,storage,ctx=self.setup(); accept=storage['accept']
        def changed(token,name,size):
            path=self.fs._path(ctx['runId'],name,'.receipt.json')
            with path.open('r+b') as file:
                self.extra_writes+=file.write(b'!'); file.flush(); os.fsync(file.fileno())
            return accept(token,name,size)
        storage['accept']=changed; self.store(caller,storage,False,'actual_owned_content_mutation')
    def test_receiver_rejects(self):
        caller,storage,_=self.setup(); storage['accept']=lambda *args:False
        self.store(caller,storage,False,'injected_receiver_rejects')
    def test_root_change_signal(self):
        caller,storage,_=self.setup(); original=storage['check_root']; count=[0]
        def changed(token,run):
            count[0]+=1
            return original(token,run) if count[0]==1 else False
        storage['check_root']=changed; self.store(caller,storage,False,'injected_root_identity_change')
    def test_permission_failure(self):
        caller,storage,_=self.setup()
        def failure(*args): raise PermissionError('주입 권한 실패. ACL 변경 없음')
        storage['create_new']=failure; self.store(caller,storage,False,'injected_permission_error')
    def test_budget_rejects_before_creation(self):
        caller,storage,_=self.setup(cap=10); before=len(self.fs.events)
        self.store(caller,storage,False,'insufficient_existing_reservation')
        self.equal(before,len(self.fs.events))
    def test_path_and_wrong_root_reject(self):
        caller,storage,ctx=self.setup(); before=len(self.fs.events)
        for token,name in ((self.fs.token,'../escape'),(object(),ctx['runId']+'.partial.json')):
            try: storage['create_new'](token,name)
            except Exception: continue
            raise AssertionError('root/path가 거부되어야 합니다.')
        self.equal(before,len(self.fs.events))
    def test_retry_has_no_io(self):
        caller,storage,_=self.setup(); self.store(caller,storage,True,'retry_baseline')
        count=len(self.fs.events)
        self.equal(False,save_receipt(caller,storage)['storedClaimOnly']); self.equal(count,len(self.fs.events))
    def test_no_native_import(self):
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native'):
            self.equal(False,name in sys.modules)


if __name__=='__main__':
    started=time.monotonic(); filesystem=None; suite=None; passed=failed=errors=0; cleanup={'removed':False}
    names=sorted(name for name in dir(Tests) if name.startswith('test_')); planned=len(names)+1
    try:
        filesystem=ReceiptFilesystem(Path(sys.argv[1])); suite=Tests(filesystem)
        initial=filesystem.inventory()
        if initial: raise AssertionError('새 root는 비어 있어야 합니다.')
        for name in names:
            try:
                if time.monotonic()-started>=100: raise TimeoutError('정상 작업 예산 만료')
                getattr(suite,name)(); passed+=1; print('PASS '+name)
            except BaseException as failure:
                failed+=int(isinstance(failure,AssertionError)); errors+=int(not isinstance(failure,AssertionError))
                print('FAIL '+name+' '+type(failure).__name__); break
    except BaseException as failure:
        errors+=1; print('FAIL setup '+type(failure).__name__)
    finally:
        details={'rootName':Path(sys.argv[1]).name,'rootCreated':filesystem is not None,'initialFiles':[],
                 'caseResults':suite.cases if suite else [],'durabilityProven':False,'actualNativeSensorCalls':0}
        if filesystem is not None:
            try:
                details['filesBeforeCleanup']=filesystem.inventory(); details['operations']=filesystem.events
                details['adapterWrittenBytes']=filesystem.written; details['adapterReadBytes']=filesystem.read
                details['testAdditionalReadBytes']=suite.extra_reads if suite else 0
                details['testAdditionalWriteBytes']=suite.extra_writes if suite else 0
                if failed or errors:
                    cleanup={'removed':False,'preservedOnUnexpectedFailure':True}
                else:
                    if time.monotonic()-started>=120: raise TimeoutError('정리 예산 만료')
                    count=len(filesystem.files); filesystem.cleanup()
                    cleanup={'removed':True,'knownFilesRemoved':count,'rootAbsent':not filesystem.root.exists()}
                    passed+=1; print('PASS owned_fixture_cleanup')
            except BaseException as failure:
                errors+=1; cleanup={'removed':False,'exceptionType':type(failure).__name__}
                print('FAIL owned_fixture_cleanup '+type(failure).__name__)
        details['cleanup']=cleanup; details['elapsedSeconds']=time.monotonic()-started
        print('FILESYSTEM_RESULT '+json.dumps(details,ensure_ascii=True,separators=(',',':')))
    not_run=max(0,planned-passed-failed-errors)
    print('SUMMARY planned='+str(planned)+' pass='+str(passed)+' fail='+str(failed)+' errors='+str(errors)
          +' skip=0 not_run='+str(not_run)+' '+('PASS_FILESYSTEM_NARROW_ONLY' if not failed and not errors else 'FAIL'))
    raise SystemExit(0 if not failed and not errors and passed==planned else 1)
