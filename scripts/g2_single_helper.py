"""G2 생성 소유권 P1로 실행 BLOCKED. CLI 승인 플래그로 해제할 수 없다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ctypes as C
from ctypes import wintypes as W
import hashlib
import json
import ntpath
from pathlib import Path
import time

from g2_lifecycle_contract import execution_gate

from g1_empty_job import (API_NAMES, ARTIFACT, HOST, FLAGS, MEMORY, ROOT_RESERVE, Artifacts, G1Api,
                          G1Failure, ExtendedLimit, abi_layout, check_time, digest, failure_record, note_failure,
                          preflight, read_limits, read_accounting, read_pids, take_snapshot, verify_limits)

G1_RECEIPT_SHA = 'ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e'
G1_SUMMARY_SHA = 'bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0'
CREATION_FLAGS = 0x08000004
EXTRA_API = ('CreateProcessW', 'AssignProcessToJobObject', 'ResumeThread', 'IsProcessInJob',
             'GetProcessId', 'GetProcessTimes', 'WaitForSingleObject', 'GetExitCodeProcess',
             'QueryFullProcessImageNameW', 'TerminateProcess')


class StartupInfo(C.Structure):
    _fields_ = [('cb', W.DWORD), ('reserved', W.LPWSTR), ('desktop', W.LPWSTR), ('title', W.LPWSTR)]
    _fields_ += [(name, W.DWORD) for name in ('x', 'y', 'xsize', 'ysize', 'xchars', 'ychars', 'fill', 'flags')]
    _fields_ += [('show', W.WORD), ('reserved_count', W.WORD), ('reserved_bytes', C.c_void_p),
                 ('stdin', W.HANDLE), ('stdout', W.HANDLE), ('stderr', W.HANDLE)]


class ProcessInfo(C.Structure):
    _fields_ = [('process', W.HANDLE), ('thread', W.HANDLE), ('pid', W.DWORD), ('tid', W.DWORD)]


class G2Api(G1Api):
    def __init__(self, started):
        super().__init__(started)
        self.creation_succeeded = self.creation_failed = False
        kernel = C.WinDLL('kernel32', use_last_error=True)
        signatures = {
            'CreateProcessW': ([W.LPCWSTR, W.LPWSTR, C.c_void_p, C.c_void_p, W.BOOL, W.DWORD,
                               C.c_void_p, W.LPCWSTR, C.POINTER(StartupInfo), C.POINTER(ProcessInfo)], W.BOOL),
            'AssignProcessToJobObject': ([W.HANDLE, W.HANDLE], W.BOOL),
            'ResumeThread': ([W.HANDLE], W.DWORD),
            'IsProcessInJob': ([W.HANDLE, W.HANDLE, C.POINTER(W.BOOL)], W.BOOL),
            'GetProcessId': ([W.HANDLE], W.DWORD),
            'GetProcessTimes': ([W.HANDLE]+[C.POINTER(C.c_uint64)]*4, W.BOOL),
            'WaitForSingleObject': ([W.HANDLE, W.DWORD], W.DWORD),
            'GetExitCodeProcess': ([W.HANDLE, C.POINTER(W.DWORD)], W.BOOL),
            'QueryFullProcessImageNameW': ([W.HANDLE, W.DWORD, W.LPWSTR, C.POINTER(W.DWORD)], W.BOOL),
            'TerminateProcess': ([W.HANDLE, W.UINT], W.BOOL),
        }
        if set(signatures) != set(EXTRA_API): raise G1Failure('BIND', 'G2_EXPORT_MISMATCH', 'FAIL')
        for name, (arguments, result) in signatures.items():
            function = getattr(kernel, name)
            function.argtypes, function.restype = arguments, result
            self.functions[name] = function

    def call(self, name, *args, closing=False):
        if name == 'CreateProcessW':
            raise G1Failure('CREATE_GATE', 'G2_CREATE_OWNERSHIP_P1_UNRESOLVED')
        if name == 'AssignProcessToJobObject':
            raise G1Failure('LEGACY_ASSIGN_GATE', 'G2_POST_CREATION_ASSIGN_DISABLED')
        if name not in API_NAMES+EXTRA_API: raise G1Failure('API', 'G2_EXPORT_DENIED', 'FAIL')
        if not closing: check_time(self.started)
        if len(self.calls) >= 4096 and not closing: raise G1Failure('API', 'G2_CALL_BUDGET')
        began = time.monotonic()
        value = self.functions[name](*args)
        if name == 'CreateProcessW':
            self.creation_succeeded, self.creation_failed = bool(value), not bool(value)
        failed = value == 0xffffffff if name in ('WaitForSingleObject', 'ResumeThread') else not value
        error = C.get_last_error() if failed else None
        row = {'api': name, 'beganMonotonic': began, 'finishedMonotonic': time.monotonic(),
               'success': not bool(failed), 'winerror': error}
        if name in ('WaitForSingleObject', 'ResumeThread'): row['rawReturn'] = value
        if name == 'QueryInformationJobObject': row['queryClass'] = args[1]
        self.calls.append(row)
        if failed: raise G1Failure('API_'+name, 'G2_WINAPI_FAILURE', winerror=error) from C.WinError(error)
        if name == 'WaitForSingleObject' and value not in (0, 258):
            raise G1Failure('WAIT', 'UNEXPECTED_WAIT_VALUE', 'FAIL')
        return value


class G2Artifacts(Artifacts):
    def __init__(self, parent, run, started):
        if not parent.is_absolute() or parent.resolve(strict=True) != parent or parent.is_symlink() or parent.is_junction():
            raise G1Failure('ROOT', 'G2_PARENT_MISMATCH')
        self.parent, self.run, self.started = parent, run, started
        self.root = parent/('g2-single-'+run)
        self.root.mkdir(exist_ok=False)
        self.marker = self.root/'.g2-owned'
        with self.marker.open('xb') as stream: stream.write(run.encode('ascii'))
        self.peak_bytes = ROOT_RESERVE+self.marker.stat().st_size

    def owned_bytes(self):
        self.verify()
        # helper의 원자 rename과 stat 경합을 피한다. 알려진 helper 파일은 실제 최대치보다 크게 예약한다.
        size = ROOT_RESERVE+self.root.stat().st_size+16384
        helper_names = {'helper-ready.json','helper-result.json','helper-failure.json',
                        'helper-ready.json.tmp','helper-result.json.tmp'}
        for path in self.root.iterdir():
            if path.name in helper_names: continue
            if not path.is_file() or path.is_symlink() or path.is_junction():
                raise G1Failure('ROOT','G2_UNEXPECTED_ENTRY','FAIL')
            size += path.stat().st_size
        self.peak_bytes=max(self.peak_bytes,size)
        return size

    def verify_helper_files_after_exit(self):
        self.verify()
        rows=[]
        for path in self.root.iterdir():
            if path.name.startswith('helper-'):
                if (path.name not in {'helper-ready.json','helper-result.json','helper-failure.json',
                                      'helper-ready.json.tmp','helper-result.json.tmp'}
                        or path.is_symlink() or path.is_junction() or not path.is_file() or path.stat().st_size>4096):
                    raise G1Failure('HELPER_ARTIFACT','HELPER_FILE_BOUNDARY','FAIL')
                rows.append({'name':path.name,'bytes':path.stat().st_size})
        return rows

    def write(self, name, data):
        if name not in ('prepared.json', 'empty.json', 'suspended.json', 'running.json', 'finished.json',
                        'after-handles.json', 'release.json', 'receipt.json'):
            raise G1Failure('WRITE', 'G2_ARTIFACT_DENIED', 'FAIL')
        check_time(self.started, cleanup=name == 'receipt.json')
        raw = (json.dumps(data, indent=2)+'\n').encode('utf-8')
        if len(raw) > ARTIFACT or self.owned_bytes()+len(raw) > HOST: raise G1Failure('WRITE', 'G2_HOST_LIMIT')
        target, staged = self.root/name, self.root/(name+'.tmp')
        if target.exists(): raise G1Failure('WRITE', 'G2_OVERWRITE_DENIED', 'FAIL')
        with staged.open('xb') as stream: stream.write(raw)
        if staged.read_bytes() != raw: raise G1Failure('WRITE', 'G2_STAGE_MISMATCH', 'FAIL')
        staged.replace(target)
        if target.read_bytes() != raw: raise G1Failure('WRITE', 'G2_READBACK_MISMATCH', 'FAIL')
        self.owned_bytes()
        check_time(self.started, cleanup=name == 'receipt.json')
        return hashlib.sha256(raw).hexdigest()


def same_image(left, right):
    # 임의 관측 경로를 resolve/open하지 않는다. 문자열 비교만 수행한다.
    return ntpath.normcase(ntpath.normpath(left)) == ntpath.normcase(ntpath.normpath(right))


def observer(api, job, process, pid, image, expected_creation=None, allow_exited=False, row=None):
    member = W.BOOL()
    api.call('IsProcessInJob', process, job, C.byref(member))
    if row is None: row = {}
    row.update({'pid': pid, 'inOwnedJob': bool(member.value), 'exitTimeValid': False, 'exitFileTime': None})
    # 종료 뒤 소속이 해제돼도 CreateProcess에서 계속 소유한 같은 handle만 예외적으로 관측한다.
    if not member.value and not (allow_exited and expected_creation is not None
                                and api.call('WaitForSingleObject', process, 0) == 0):
        raise G1Failure('IDENTITY', 'NOT_IN_OWN_JOB', 'FAIL')
    if api.call('GetProcessId', process) != pid: raise G1Failure('IDENTITY', 'HANDLE_PID_MISMATCH', 'FAIL')
    creation, exited, kernel, user = (C.c_uint64() for _ in range(4))
    api.call('GetProcessTimes', process, C.byref(creation), C.byref(exited), C.byref(kernel), C.byref(user))
    row['creationFileTime'] = creation.value
    size = W.DWORD(32768); buffer = C.create_unicode_buffer(size.value)
    api.call('QueryFullProcessImageNameW', process, 0, buffer, C.byref(size))
    row['imageMatchesExpected'] = same_image(buffer.value, str(image))
    row['imageRole'] = 'FIXED_PYTHON_HELPER' if row['imageMatchesExpected'] else 'UNKNOWN'
    if not row['imageMatchesExpected'] or expected_creation is not None and creation.value != expected_creation:
        raise G1Failure('IDENTITY', 'IMAGE_OR_CREATION_MISMATCH', 'FAIL')
    row['waitBefore'] = api.call('WaitForSingleObject', process, 0)
    code = W.DWORD(); api.call('GetExitCodeProcess', process, C.byref(code)); row['exitCode'] = code.value
    row['waitAfter'] = api.call('WaitForSingleObject', process, 0)
    if row['waitBefore'] == row['waitAfter'] == 0:
        api.call('GetProcessTimes', process, C.byref(creation), C.byref(exited), C.byref(kernel), C.byref(user))
        row['exitTimeValid'], row['exitFileTime'] = True, exited.value
    return row


def child_snapshot(api, job, info, image, creation, phase, affinity, exited=False):
    row = {'phase': phase, 'atomicSnapshot': False}
    try:
        row['limitsBefore'] = read_limits(api, job); verify_limits(row['limitsBefore'], affinity)
        row['accountingBefore'] = read_accounting(api, job)
        verify_accounting(row['accountingBefore'],phase,exited)
        row['pidList'] = read_pids(api, job)
        listing = row['pidList']
        if not listing['complete'] or not listing['processQueriesAllowed']:
            raise G1Failure(phase, 'PID_RETURN_UNCONFIRMED')
        permitted = ([], [info.pid]) if exited else ([info.pid],)
        if listing['rawPids'] not in permitted: raise G1Failure(phase, 'UNEXPECTED_JOB_MEMBER_LIST', 'FAIL')
        # 목록이 기대1개인 경우에만 이미 소유한 handle을 관측한다. PID 재open은 없다.
        row['actor'] = {}
        observer(api, job, info.process, info.pid, image, creation, exited, row['actor'])
        row['accountingAfter'] = read_accounting(api, job)
        verify_accounting(row['accountingAfter'],phase,exited)
        row['limitsAfter'] = read_limits(api, job); verify_limits(row['limitsAfter'], affinity)
        expected_wait = 0 if exited else 258
        if row['actor']['waitBefore'] != expected_wait or row['actor']['waitAfter'] != expected_wait:
            raise G1Failure(phase, 'EXIT_RACE_OR_EARLY_EXIT')
        return row, None
    except BaseException as failure:
        row['failure'] = failure_record(phase, failure)
        return row, failure


def verify_accounting(row, phase, exited):
    if row['queryFailure'] or row['returnLengthBytes']!=48:
        raise G1Failure(phase,'ACCOUNTING_UNKNOWN')
    if row['totalProcesses']!=1 or row['activeProcesses']>1 or row['totalTerminatedProcesses']!=0:
        raise G1Failure(phase,'ACCOUNTING_ANOMALY','FAIL')
    if not exited and row['activeProcesses']!=1:
        raise G1Failure(phase,'LIVE_ACCOUNTING_UNCONFIRMED')


def quote(value):
    text = str(value)
    if not text or any(c in text for c in ('"', '\x00', '\r', '\n')) or text.endswith('\\'):
        raise G1Failure('COMMAND', 'UNSUPPORTED_FIXED_ARGUMENT', 'FAIL')
    return '"'+text+'"'


def record_snapshot(result, store, filename, observed, failure):
    result['snapshots'].append(observed)
    if failure is not None:
        result.setdefault('firstAnomaly', observed); note_failure(result, observed['phase'], failure)
    try: store.write(filename, observed)
    except BaseException as secondary:
        result.setdefault('secondaryErrors', []).append(failure_record('SNAPSHOT_WRITE', secondary))
        note_failure(result, 'SNAPSHOT_WRITE', secondary)
        if failure is None: failure = secondary
    if failure is not None: raise failure


def baseline(folder):
    name = 'g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-'
    receipt = folder/('docs/verification/'+name+'receipt.json')
    summary = folder/('docs/verification/'+name+'summary.json')
    if digest(receipt) != G1_RECEIPT_SHA or digest(summary) != G1_SUMMARY_SHA:
        raise G1Failure('BASELINE', 'FIXED_G1_EVIDENCE_MISMATCH', 'FAIL')
    r, s = json.loads(receipt.read_text(encoding='utf-8')), json.loads(summary.read_text(encoding='utf-8'))
    if r['status'] != 'PASS_JOB_BASELINE_ONLY' or s['actualProcessExitCode'] != 0 or not r['cleanup']['jobHandleClosed']:
        raise G1Failure('BASELINE', 'G1_NOT_CONFIRMED', 'FAIL')
    return {'receiptSha256': G1_RECEIPT_SHA, 'summarySha256': G1_SUMMARY_SHA}


def execute(args, started):
    # native 생성 전 소유권이 보장되지 않아 CLI 승인 플래그와 무관하게 차단한다.
    blocked = execution_gate()
    if blocked['status'] == 'BLOCKED':
        print(json.dumps(blocked))
        return blocked['exitCode']
    result = {'schemaVersion': 1, 'scope': 'G2_SINGLE_PYTHON_HELPER_ONLY', 'status': 'INCONCLUSIVE',
              'runId': args.run_id, 'sourceCommit': args.source_commit, 'snapshots': [], 'errors': [],
              'created': False, 'creationAttempted': False, 'assigned': False, 'resumed': False, 'controllerOutsideThisJob': True,
              'payloadReadBytes': 0, 'javaRuns': 0, 'junitRuns': 0,
              'limits':{'jobActiveProcesses':1,'jobCommitBytes':MEMORY,'cpuCores':1,'hostBytes':HOST,
                        'payloadReadBytes':0,'javaHeapBytesUnused':128*1024**2,'secondsCooperative':120,
                        'cleanupReserveSeconds':20,'handshakeSeconds':5},
              'sourceBinding':'CONTROLLER_DECLARED_WITH_ACTUAL_TOOL_HASHES_NO_GIT_SUBPROCESS',
              'cleanup': {'ownedHelperExitConfirmed':False}, 'nativeHardTimeoutGuaranteed': False}
    api = store = job = None
    info = ProcessInfo(); created = False
    thread_open = process_open = False
    try:
        if sys.platform != 'win32' or sys.version_info < (3, 12) or sys.getwindowsversion().build != args.expected_windows_build:
            raise G1Failure('PREFLIGHT', 'G2_PLATFORM_MISMATCH')
        result['abi'] = abi_layout()
        result['processAbi'] = {'startupBytes': C.sizeof(StartupInfo), 'processBytes': C.sizeof(ProcessInfo),
                                'processPidOffset': ProcessInfo.pid.offset, 'stdinOffset': StartupInfo.stdin.offset}
        if not result['abi']['matches'] or result['processAbi'] != {'startupBytes':104,'processBytes':24,'processPidOffset':16,'stdinOffset':80}:
            raise G1Failure('ABI', 'G2_LAYOUT_MISMATCH')
        folder = Path(__file__).resolve().parents[1]
        helper = Path(__file__).with_name('g2_marker_helper.py').resolve(strict=True)
        image = Path(sys.executable).resolve(strict=True)
        if digest(image) != args.expected_python_sha256: raise G1Failure('PREFLIGHT', 'G2_IMAGE_HASH_MISMATCH')
        result['runtime']={'pythonVersion':list(sys.version_info[:3]),'pythonImageSha256':args.expected_python_sha256,
                           'expectedWindowsBuild':args.expected_windows_build}
        result['baseline'] = baseline(folder)
        result['hashes'] = {p.name:digest(p) for p in (Path(__file__), helper, Path(__file__).with_name('g1_empty_job.py'),
                                                     Path(__file__).with_name('windows_job_model.py'))}
        store = G2Artifacts(args.parent, args.run_id, started)
        api = G2Api(started)
        affinity, result['environment'] = preflight(api, args.parent)
        e = result['environment']
        if not affinity or e['filesystem'] != 'NTFS' or e['availableMemoryBytes'] < 1024**3 or e['availableDiskBytes'] < 128*1024**2:
            raise G1Failure('PREFLIGHT', 'G2_CAPACITY_MISMATCH')
        store.write('prepared.json', result)
        job = api.call('CreateJobObjectW', None, None)
        # G1의 ctypes 정의를 재사용하지만 G1 execute/기존 helper의3GiB 설정은 호출하지 않는다.
        limit = ExtendedLimit(); limit.basic.flags, limit.basic.active, limit.basic.affinity = FLAGS, 1, affinity
        limit.job_memory = MEMORY
        api.call('SetInformationJobObject', job, 9, C.byref(limit), C.sizeof(limit))
        verify_limits(read_limits(api, job), affinity)
        empty, failure = take_snapshot(api, job, 'FRESH_EMPTY', affinity)
        record_snapshot(result,store,'empty.json',empty,failure)
        arguments = [str(image), '-I', '-S', '-B', str(helper), '--root', str(store.root), '--run-id', args.run_id,
                     '--source-commit', args.source_commit, '--helper-sha256', digest(helper),
                     '--python-sha256', args.expected_python_sha256]
        command = C.create_unicode_buffer(' '.join(quote(arg) for arg in arguments))
        result['commandBinding'] = {'commandSha256':hashlib.sha256(command.value.encode('utf-8')).hexdigest(),
                                    'role':'FIXED_ISOLATED_PYTHON_HELPER','marker':args.run_id,
                                    'osCommandLineReadback':False,'helperSha256':digest(helper)}
        startup = StartupInfo(); startup.cb = C.sizeof(startup)
        result['creationAttempted'] = True
        api.call('CreateProcessW', str(image), command, None, None, False, CREATION_FLAGS, None, str(store.root), C.byref(startup), C.byref(info))
        created = thread_open = process_open = True; result['created'] = True; result['pid'] = info.pid
        api.call('AssignProcessToJobObject', job, info.process); result['assigned'] = True
        result['initialActor'] = {}
        actor = observer(api, job, info.process, info.pid, image, row=result['initialActor'])
        creation = actor['creationFileTime']
        for phase, filename in (('SUSPENDED','suspended.json'),('POST_RESUME','running.json')):
            if phase == 'POST_RESUME':
                previous = api.call('ResumeThread', info.thread)
                result['resumePreviousCount'] = previous
                if previous != 1: raise G1Failure('RESUME','UNEXPECTED_SUSPEND_COUNT','FAIL')
                result['resumed'] = True
            observed, failure = child_snapshot(api, job, info, image, creation, phase, affinity)
            record_snapshot(result,store,filename,observed,failure)
        deadline = min(started+100, time.monotonic()+5)
        ready_path = store.root/'helper-ready.json'
        while not ready_path.exists():
            check_time(started)
            if time.monotonic() >= deadline or api.call('WaitForSingleObject',info.process,0) == 0:
                raise G1Failure('READY','HELPER_DID_NOT_REACH_READY')
            time.sleep(.01)
        if ready_path.stat().st_size > 4096: raise G1Failure('READY','READY_LENGTH','FAIL')
        ready = json.loads(ready_path.read_text(encoding='utf-8'))
        binding = {'runId':args.run_id,'sourceCommit':args.source_commit,'pid':info.pid,
                   'helperSha256':digest(helper),'pythonSha256':args.expected_python_sha256}
        if any(ready.get(k) != v for k,v in binding.items()) or ready.get('phase') != 'READY':
            raise G1Failure('READY','MARKER_BINDING_MISMATCH','FAIL')
        result['ready'] = ready
        store.write('release.json', binding)
        deadline = min(started+100, time.monotonic()+5)
        while api.call('WaitForSingleObject',info.process,0) != 0:
            if time.monotonic() >= deadline: raise G1Failure('EXIT','EXIT_HANDSHAKE_TIMEOUT')
            time.sleep(.01)
        final, failure = child_snapshot(api, job, info, image, creation, 'EXIT_WITH_HANDLE', affinity, True)
        record_snapshot(result,store,'finished.json',final,failure)
        if final['actor']['exitCode'] != 0: raise G1Failure('EXIT','HELPER_EXIT_FAILED','FAIL')
        outcome = store.root/'helper-result.json'
        if outcome.stat().st_size > 4096: raise G1Failure('EXIT','HELPER_RESULT_LENGTH','FAIL')
        message = json.loads(outcome.read_text(encoding='utf-8'))
        if any(message.get(k) != v for k,v in binding.items()) or message.get('phase') != 'RELEASED':
            raise G1Failure('EXIT','HELPER_RESULT_MISMATCH','FAIL')
        result['helperResult'] = message
        result['status'] = 'PASS_G2_HELPER_LIFECYCLE_ONLY'
    except BaseException as failure: note_failure(result, 'EXECUTION', failure)
    finally:
        if api is not None and api.creation_succeeded:
            # wrapper 반환 뒤 Python 기록이 중단돼도 native 성공으로 확정한 소유 handle은 회수한다.
            created = thread_open = process_open = True
            result['created'] = True
        if result['creationAttempted']:
            result['createOutcome'] = ('SUCCESS_CONFIRMED' if created else
                'RETURNED_FAILURE' if api is not None and api.creation_failed else 'UNKNOWN_NATIVE_BOUNDARY')
            if result['createOutcome'] == 'UNKNOWN_NATIVE_BOUNDARY':
                result['cleanup']['creationOutcomeUnknown'] = True
                note_failure(result,'CREATE',G1Failure('CREATE','UNKNOWN_CREATE_OUTCOME_NO_UNVERIFIED_HANDLE_CONTROL','FAIL'))
        # 기존 PID로 재open하지 않는다. CreateProcess 성공으로 소유한 handle만 마지막 사용 후 닫는다.
        if api is not None and created and process_open:
            try:
                if api.call('WaitForSingleObject',info.process,0,closing=True) != 0:
                    if result['status']=='PASS_G2_HELPER_LIFECYCLE_ONLY':
                        note_failure(result,'CLEANUP',G1Failure('CLEANUP','UNEXPECTED_LIVE_HELPER','FAIL'))
                    api.call('TerminateProcess',info.process,137,closing=True)
                    result['cleanup']['forcedOwnHelperTermination'] = True
                    deadline = min(started+120,time.monotonic()+5)
                    while api.call('WaitForSingleObject',info.process,0,closing=True) != 0:
                        if time.monotonic() >= deadline: raise G1Failure('CLEANUP','OWN_EXIT_UNCONFIRMED','FAIL')
                        time.sleep(.01)
                result['cleanup']['ownedHelperExitConfirmed']=True
                final_code=W.DWORD()
                api.call('GetExitCodeProcess',info.process,C.byref(final_code),closing=True)
                result['cleanup']['ownedHelperExitCode']=final_code.value
            except BaseException as failure:
                result['cleanup']['processFailure'] = failure_record('CLEANUP',failure); note_failure(result,'CLEANUP',failure)
                result['status']='FAIL'
        for role, handle, opened in (('thread',info.thread,thread_open),('process',info.process,process_open)):
            if api is not None and opened:
                try:
                    api.call('CloseHandle',handle,closing=True); result['cleanup'][role+'HandleClosed']=True
                except BaseException as failure:
                    result['cleanup'][role+'Failure']=failure_record('CLOSE_'+role,failure); note_failure(result,'CLOSE_'+role,failure)
                    result['status']='FAIL'
        if api is not None and job is not None:
            if store is not None and result['cleanup']['ownedHelperExitConfirmed']:
                try: result['helperFilesAfterExit']=store.verify_helper_files_after_exit()
                except BaseException as failure: note_failure(result,'HELPER_ARTIFACT',failure);result['status']='FAIL'
            if store is not None and (store.root/'helper-failure.json').is_file():
                try:
                    path=store.root/'helper-failure.json'
                    if path.stat().st_size>4096: raise G1Failure('HELPER_FAILURE','METADATA_SIZE','FAIL')
                    result['helperFailure']=json.loads(path.read_text(encoding='utf-8'))
                    note_failure(result,'HELPER_FAILURE',G1Failure('HELPER_FAILURE','HELPER_REPORTED_FAILURE','FAIL'))
                except BaseException as failure:
                    result.setdefault('secondaryErrors',[]).append(failure_record('HELPER_FAILURE_READ',failure))
                    note_failure(result,'HELPER_FAILURE_READ',failure);result['status']='FAIL'
            # 핸들 해제 후 집계가 즉시0인지 추측하지 않는다. 딱1회 기록하고 불명확하면 nonzero다.
            if result['status']=='PASS_G2_HELPER_LIFECYCLE_ONLY':
                try:
                    after={'accounting':read_accounting(api,job)}
                    result['afterHandles']=after
                    verify_accounting(after['accounting'],'AFTER_HANDLES',True)
                    if after['accounting']['activeProcesses']!=0:
                        raise G1Failure('AFTER_HANDLES','FINAL_ACCOUNTING_UNCONFIRMED')
                    after['pidList']=read_pids(api,job)
                    if not after['pidList']['complete'] or after['pidList']['rawPids']:
                        raise G1Failure('AFTER_HANDLES','FINAL_PID_UNCONFIRMED')
                    after['limits']=read_limits(api,job);verify_limits(after['limits'],affinity)
                    store.write('after-handles.json',after)
                except BaseException as failure: note_failure(result,'AFTER_HANDLES',failure)
            try: api.call('CloseHandle',job,closing=True); result['cleanup']['jobHandleClosed']=True
            except BaseException as failure: note_failure(result,'JOB_CLOSE',failure); result['status']='FAIL'
        result['apiCalls']=api.calls if api is not None else []
    sha=None;result['elapsedSecondsThroughCleanup']=time.monotonic()-started
    result['receiptAuthoritativeOnlyWithMatchingSuccessfulSummary']=True
    if store is not None:
        try: sha=store.write('receipt.json',result)
        except BaseException as failure: note_failure(result,'RECEIPT',failure);result['status']='FAIL'
    if time.monotonic()-started>=120: result['status']='FAIL';sha=None
    code=0 if result['status']=='PASS_G2_HELPER_LIFECYCLE_ONLY' and sha else (4 if result['status']=='INCONCLUSIVE' else 1)
    print(json.dumps({'runId':args.run_id,'status':result['status'],'exitCode':code,'receiptSha256':sha,
                      'receiptFinalized':sha is not None,'firstFailure':result.get('firstFailure'),'cleanup':result['cleanup']}))
    return code


def main():
    started=time.monotonic();parser=argparse.ArgumentParser()
    parser.add_argument('--execute-g2',action='store_true')
    parser.add_argument('--accept-cooperative-timeout-risk',action='store_true')
    parser.add_argument('--parent',type=Path,required=True)
    parser.add_argument('--run-id',required=True);parser.add_argument('--source-commit',required=True)
    parser.add_argument('--expected-python-sha256',required=True);parser.add_argument('--expected-windows-build',type=int,required=True)
    args=parser.parse_args()
    if not args.execute_g2 or not args.accept_cooperative_timeout_risk:
        print(json.dumps({'status':'BLOCKED','exitCode':4,'reason':'G2_SEPARATE_APPROVAL_REQUIRED'}));return 4
    if (len(args.run_id)!=32 or len(args.source_commit)!=40 or len(args.expected_python_sha256)!=64
            or any(c not in '0123456789abcdef' for c in args.run_id+args.source_commit+args.expected_python_sha256)):
        print(json.dumps({'status':'BLOCKED','exitCode':4,'reason':'G2_IDENTIFIERS_INVALID'}));return 4
    return execute(args,started)


if __name__=='__main__':
    try:code=main()
    except BaseException as failure:
        raise SystemExit(json.dumps({'status':'FAIL','exitCode':1,'failureType':type(failure).__name__,'receiptFinalized':False}))
    raise SystemExit(code)
