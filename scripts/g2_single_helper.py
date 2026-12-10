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
from g2_controller_contract import run_controller
from g2_job_list_contract import descriptor, require
from g2_job_list_native import NativeJobList, deny_native
from g2_safety_contract import CooperativeBudget, CustodyLease
from g2_source_contract import SOURCE_FILES, verify_source_evidence

from g1_empty_job import (API_NAMES, ARTIFACT, HOST, FLAGS, MEMORY, ROOT_RESERVE, Artifacts, G1Api,
                          G1Failure, ExtendedLimit, abi_layout, check_time, digest, failure_record,
                          preflight, read_limits, read_accounting, read_pids, take_snapshot, verify_limits)

G1_RECEIPT_SHA = 'ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e'
G1_SUMMARY_SHA = 'bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0'
EXTRA_API = ('ResumeThread', 'IsProcessInJob',
             'GetProcessId', 'GetProcessTimes', 'WaitForSingleObject', 'GetExitCodeProcess',
             'QueryFullProcessImageNameW', 'TerminateProcess')


class G2Api(G1Api):
    def __init__(self, started, budget):
        deny_native()
        self.budget = budget
        budget.normal('G2_API_BIND', 'before')
        super().__init__(started)
        self.last_job_handle = None
        kernel = C.WinDLL('kernel32', use_last_error=True)
        signatures = {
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
        budget.observe_normal('G2_API_BIND', 'after')

    def call(self, name, *args, closing=False):
        if name == 'CreateProcessW':
            raise G1Failure('CREATE_GATE', 'G2_CREATE_OWNERSHIP_P1_UNRESOLVED')
        if name == 'AssignProcessToJobObject':
            raise G1Failure('LEGACY_ASSIGN_GATE', 'G2_POST_CREATION_ASSIGN_DISABLED')
        deny_native()
        if name not in API_NAMES+EXTRA_API: raise G1Failure('API', 'G2_EXPORT_DENIED', 'FAIL')
        if closing:
            self.budget.cleanup(name, 'before')
        else:
            self.budget.normal(name, 'before')
        if len(self.calls) >= 4096 and not closing: raise G1Failure('API', 'G2_CALL_BUDGET')
        began = time.monotonic()
        value = self.functions[name](*args)
        error = C.get_last_error()
        if name == 'CreateJobObjectW' and value:
            self.last_job_handle = value
        failed = value == 0xffffffff if name in ('WaitForSingleObject', 'ResumeThread') else not value
        error = error if failed else None
        if closing:
            self.budget.cleanup(name, 'after')
        else:
            self.budget.observe_normal(name, 'after')
        row = {'api': name, 'beganMonotonic': began, 'finishedMonotonic': time.monotonic(),
               'success': not bool(failed), 'winerror': error}
        if name in ('WaitForSingleObject', 'ResumeThread'): row['rawReturn'] = value
        if name == 'QueryInformationJobObject': row['queryClass'] = args[1]
        self.calls.append(row)
        if failed: raise G1Failure('API_'+name, 'G2_WINAPI_FAILURE', winerror=error) from C.WinError(error)
        if name == 'WaitForSingleObject' and value not in (0, 258):
            raise G1Failure('WAIT', 'UNEXPECTED_WAIT_VALUE', 'FAIL')
        if not closing:
            self.budget.normal(name, 'after_record')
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


RETAINED_OWNERS = []


class G2ControllerOwner:
    """공유 수명 절차의 실제 IO 경계다. 어떤 메서드도 BLOCKED를 우회하지 않는다."""
    origin = 'NATIVE'

    def __init__(self, args, started):
        deny_native()
        self.args, self.started = args, started
        self.budget = CooperativeBudget(started, time.monotonic)
        self.api = self.store = self.job = self.creation_backend = None
        self.affinity = self.request = self.image = self.creation = None
        self.close_attempts = set()
        self.source_metadata_read_bytes = 0
        self.source_proof = None

    def source_checkpoint(self):
        deny_native()
        args = self.args
        checkout = Path(__file__).resolve().parents[1]
        require(args.parent.is_absolute() and args.parent.resolve(strict=True) == args.parent
                and args.source_preflight.is_absolute(), 'SOURCE_EVIDENCE_PARENT')
        expected_root = args.parent/('g2-preflight-'+args.run_id)
        require(args.source_preflight == expected_root/'source-preflight.json', 'SOURCE_EVIDENCE_LOCATION')
        def bounded(path):
            item = path
            while item != item.parent:
                require(not item.is_symlink() and not item.is_junction(), 'SOURCE_REPARSE_PATH')
                item = item.parent
            require(path.is_file() and 0 < path.stat().st_size <= 4*1024**2, 'SOURCE_METADATA_FILE')
            size = path.stat().st_size
            require(self.source_metadata_read_bytes+size+1 <= 16*1024**2, 'SOURCE_METADATA_READ_BUDGET')
            with path.open('rb') as stream:
                data = stream.read(size)
                extra = stream.read(1)
            self.source_metadata_read_bytes += len(data)+len(extra)
            require(len(data) == size and not extra and path.stat().st_size == size, 'SOURCE_METADATA_CHANGED')
            return data
        require(bounded(expected_root/'.g2-preflight-owned') == args.run_id.encode('ascii'), 'SOURCE_EVIDENCE_OWNER')
        proof = verify_source_evidence(bounded(args.source_preflight),
            expected_sha=args.expected_source_preflight_sha256, source=args.source_commit, run_id=args.run_id,
            checkout_token=hashlib.sha256(str(checkout).encode('utf-8')).hexdigest(),
            runtime_sha=hashlib.sha256(bounded(Path(sys.executable))).hexdigest(),
            windows_build=args.expected_windows_build, now_ms=time.time_ns()//1000000,
            read_source=lambda name: bounded(checkout/'scripts'/name),
            read_g1=lambda name: bounded(checkout/'docs'/'verification'/name))
        # 재검사 실패는 갱신/새 manifest 생성 없이 예외로 중단한다. 현재 byte 관측은 snapshot이다.
        require(time.time_ns()//1000000 < proof['expiresMs'], 'SOURCE_PREFLIGHT_EXPIRED_DURING_CHECK')
        self.source_proof = proof
        return proof

    def prepare(self, result):
        deny_native()
        args = self.args
        result['sourcePreflight'] = self.source_checkpoint()
        require(sys.platform == 'win32' and sys.version_info >= (3, 12)
                and sys.getwindowsversion().build == args.expected_windows_build, 'G2_PLATFORM_MISMATCH')
        result['runId'], result['sourceCommit'] = args.run_id, args.source_commit
        result['abi'] = abi_layout()
        require(result['abi']['matches'], 'G1_ABI_UNCONFIRMED')
        folder = Path(__file__).resolve().parents[1]
        self.helper = Path(__file__).with_name('g2_marker_helper.py').resolve(strict=True)
        self.image = Path(sys.executable).resolve(strict=True)
        require(digest(self.image) == args.expected_python_sha256, 'G2_IMAGE_HASH_MISMATCH')
        result['runtime'] = {'pythonVersion': list(sys.version_info[:3]), 'pythonImageSha256': args.expected_python_sha256,
                             'expectedWindowsBuild': args.expected_windows_build}
        result['baseline'] = baseline(folder)
        names = SOURCE_FILES
        # 승인된 고정 manifest를 기록한다. 이후 새 목록을 만들어 과거 증거로 소급하지 않는다.
        result['hashes'] = {name: self.source_proof['manifest'][name]['sha256'] for name in names}
        self.store = G2Artifacts(args.parent, args.run_id, self.started)
        self.api = G2Api(self.started, self.budget)
        self.affinity, result['environment'] = preflight(self.api, args.parent)
        environment = result['environment']
        require(environment['filesystem'] == 'NTFS' and environment['availableMemoryBytes'] >= 1024**3
                and environment['availableDiskBytes'] >= 128*1024**2, 'G2_CAPACITY_MISMATCH')
        self.request = descriptor(str(self.image), str(self.helper), str(self.store.root), args.run_id,
                                  args.source_commit, args.expected_python_sha256,
                                  self.source_proof['manifest']['g2_marker_helper.py']['sha256'],
                                  args.expected_windows_build, self.affinity)
        result['commandBinding'] = {'commandSha256': hashlib.sha256(self.request['command'].encode('utf-8')).hexdigest(),
                                    'osCommandLineReadback': False, 'helperSha256': digest(self.helper)}
        self.store.write('prepared.json', result)

    def setup_job(self):
        deny_native()
        self.source_checkpoint()
        self.job = self.api.call('CreateJobObjectW', None, None)
        limits = ExtendedLimit()
        limits.basic.flags, limits.basic.active, limits.basic.affinity = FLAGS, 1, self.affinity
        limits.job_memory = MEMORY
        self.api.call('SetInformationJobObject', self.job, 9, C.byref(limits), C.sizeof(limits))
        verify_limits(read_limits(self.api, self.job), self.affinity)

    def new_creation_backend(self):
        deny_native()
        require(self.creation_backend is None, 'SECOND_CREATION_DENIED')
        self.creation_backend = NativeJobList(self.job, self.budget, self.source_checkpoint)
        return self.creation_backend

    def custody(self):
        deny_native()
        backend = self.creation_backend
        info = backend.info if backend is not None else None
        outcome = backend.last_create if backend is not None else 'NOT_ATTEMPTED'
        complete = bool(outcome == 'SUCCESS_RETURN_OBSERVED' and info is not None
                        and info.process and info.thread and info.pid and info.tid)
        return {'confirmed': complete, 'pid': info.pid if complete else None, 'createOutcome': outcome,
                '_lease': CustodyLease(backend, info.process, info.thread, info.pid) if complete else None}

    def lease_current(self, lease):
        deny_native()
        return (self.lease_identity(lease) and not self.close_attempts.intersection({'thread', 'process'}))

    def lease_identity(self, lease):
        deny_native()
        backend = self.creation_backend
        return (isinstance(lease, CustodyLease) and lease.valid_values() and backend is lease.backend
                and backend.last_create == 'SUCCESS_RETURN_OBSERVED' and backend.info is not None
                and (backend.info.process, backend.info.thread, backend.info.pid) == (lease.process, lease.thread, lease.pid))

    def snapshot(self, phase):
        deny_native()
        if phase == 'FRESH_EMPTY':
            return take_snapshot(self.api, self.job, phase, self.affinity)
        if phase == 'AFTER_HANDLES':
            row = {'phase': phase, 'atomicSnapshot': False}
            try:
                row['accounting'] = read_accounting(self.api, self.job)
                verify_accounting(row['accounting'], phase, True)
                require(row['accounting']['activeProcesses'] == 0, 'AFTER_HANDLES_ACTIVE_UNKNOWN')
                row['pidList'] = read_pids(self.api, self.job)
                require(row['pidList']['complete'] and row['pidList']['processQueriesAllowed']
                        and not row['pidList']['rawPids'], 'AFTER_HANDLES_PID_UNKNOWN')
                row['limits'] = read_limits(self.api, self.job)
                verify_limits(row['limits'], self.affinity)
                return row, None
            except BaseException as error:
                return row, error
        row, error = child_snapshot(self.api, self.job, self.creation_backend.info, self.image,
                                    self.creation, phase, self.affinity, phase == 'EXIT_WITH_HANDLE')
        if error is None and self.creation is None:
            self.creation = row['actor']['creationFileTime']
        return row, error

    def write(self, filename, value):
        deny_native()
        return self.store.write(filename, value)

    def resume(self):
        deny_native()
        return self.api.call('ResumeThread', self.creation_backend.info.thread)

    def binding(self):
        deny_native()
        return {'runId': self.args.run_id, 'sourceCommit': self.args.source_commit, 'pid': self.creation_backend.info.pid,
                'helperSha256': self.request['helperSha256'], 'pythonSha256': self.args.expected_python_sha256}

    def read_message(self, name):
        deny_native()
        self.store.verify()
        path = self.store.root/name
        require(path.is_file() and not path.is_symlink() and not path.is_junction()
                and path.stat().st_size <= 4096, 'HELPER_MESSAGE_BOUNDARY')
        return json.loads(path.read_text(encoding='utf-8'))

    def ready(self):
        deny_native()
        deadline = min(self.started+100, time.monotonic()+5)
        while not (self.store.root/'helper-ready.json').exists():
            check_time(self.started)
            require(time.monotonic() < deadline and self.wait_now() == 258, 'READY_TIMEOUT_OR_EARLY_EXIT')
            time.sleep(.01)
        require(time.monotonic() < deadline, 'READY_DEADLINE')
        return self.read_message('helper-ready.json')

    def release(self):
        deny_native()
        self.store.write('release.json', self.binding())
        return True

    def wait_now(self, lease=None):
        deny_native()
        if lease is not None:
            require(self.lease_identity(lease), 'CLEANUP_LEASE_CHANGED')
        handle = lease.process if lease is not None else self.creation_backend.info.process
        return self.api.call('WaitForSingleObject', handle, 0, closing=lease is not None)

    def wait_exit(self, cleanup, lease=None):
        deny_native()
        deadline = min(self.started+(120 if cleanup else 100), time.monotonic()+5)
        while self.wait_now(lease) != 0:
            require(time.monotonic() < deadline, 'CLEANUP_EXIT_TIMEOUT' if cleanup else 'EXIT_HANDSHAKE_TIMEOUT')
            time.sleep(.01)
        # cleanup의 signaled 관측은 늦었어도 사실대로 보존한다. 초과는 budget에 남아 최종 FAIL이다.
        if not cleanup:
            require(time.monotonic() < deadline, 'EXIT_WAIT_DEADLINE')
        return True

    def helper_result(self):
        deny_native()
        return self.read_message('helper-result.json')

    def terminate(self, lease):
        deny_native()
        require(self.lease_identity(lease), 'CLEANUP_LEASE_CHANGED')
        require('terminate' not in self.close_attempts, 'TERMINATE_RETRY_DENIED')
        self.close_attempts.add('terminate')
        self.api.call('TerminateProcess', lease.process, 137, closing=True)

    def exit_code(self, lease):
        deny_native()
        require(self.lease_identity(lease), 'CLEANUP_LEASE_CHANGED')
        code = W.DWORD()
        self.api.call('GetExitCodeProcess', lease.process, C.byref(code), closing=True)
        return code.value

    def close_child_handle(self, role, lease):
        deny_native()
        require(self.lease_identity(lease), 'CLEANUP_LEASE_CHANGED')
        require(role in ('thread', 'process') and role not in self.close_attempts, 'HANDLE_CLOSE_RETRY_DENIED')
        self.close_attempts.add(role)
        self.api.call('CloseHandle', getattr(lease, role), closing=True)

    def has_creation_backend(self):
        deny_native()
        return self.creation_backend is not None

    def has_job(self):
        deny_native()
        if self.job is None and self.api is not None:
            self.job = self.api.last_job_handle
        return self.job is not None

    def pin_references(self):
        deny_native()
        # 참조 유지 자체가 native 정리 보증은 아니다. interpreter 종료까지 남는 pending 상태도 BLOCKED 사유다.
        if self not in RETAINED_OWNERS:
            require(not RETAINED_OWNERS, 'RETAINED_OWNER_BUDGET')
            RETAINED_OWNERS.append(self)
        return True

    def helper_files(self, result):
        deny_native()
        result['helperFilesAfterExit'] = self.store.verify_helper_files_after_exit()
        if (self.store.root/'helper-failure.json').exists():
            result['helperFailure'] = self.read_message('helper-failure.json')
            raise G1Failure('HELPER_FAILURE', 'HELPER_REPORTED_FAILURE', 'FAIL')

    def close_job(self):
        deny_native()
        require('job' not in self.close_attempts, 'JOB_CLOSE_RETRY_DENIED')
        self.close_attempts.add('job')
        self.api.call('CloseHandle', self.job, closing=True)

    def final_metadata(self, result):
        deny_native()
        result['sourcePreflightLastObservation'] = self.source_proof
        result['sourceMetadataReadBytes'] = self.source_metadata_read_bytes
        result['apiCalls'] = self.api.calls if self.api is not None else []
        result['elapsedSecondsThroughCleanup'] = time.monotonic()-self.started
        result['hostPeakLogicalBytesBeforeReceipt'] = self.store.peak_bytes if self.store is not None else None

    def write_receipt(self, result):
        deny_native()
        require(self.store is not None, 'RECEIPT_STORE_MISSING')
        return self.store.write('receipt.json', result)

    def check_final_deadline(self):
        deny_native()
        check_time(self.started, cleanup=True)


def execute(args, started):
    # native 생성 전 소유권이 보장되지 않아 CLI 승인 플래그와 무관하게 차단한다.
    blocked = execution_gate()
    if blocked['status'] == 'BLOCKED':
        print(json.dumps(blocked))
        return blocked['exitCode']
    result = run_controller(G2ControllerOwner(args, started))
    print(json.dumps(result))
    return result['exitCode']


def main():
    started=time.monotonic();parser=argparse.ArgumentParser()
    parser.add_argument('--execute-g2',action='store_true')
    parser.add_argument('--accept-cooperative-timeout-risk',action='store_true')
    parser.add_argument('--parent',type=Path,required=True)
    parser.add_argument('--run-id',required=True);parser.add_argument('--source-commit',required=True)
    parser.add_argument('--expected-python-sha256',required=True);parser.add_argument('--expected-windows-build',type=int,required=True)
    parser.add_argument('--source-preflight',type=Path,required=True)
    parser.add_argument('--expected-source-preflight-sha256',required=True)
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
