"""별도 실행 승인 뒤에만 쓰는 자식0개 G1 진입점이다. import는 Job을 만들지 않는다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ctypes as C
from ctypes import wintypes as W
import hashlib
import json
from pathlib import Path
import time

from windows_job_model import decode_pid_list

API_NAMES = ('CreateJobObjectW', 'SetInformationJobObject', 'QueryInformationJobObject', 'CloseHandle',
             'GetCurrentProcess', 'GetProcessAffinityMask', 'GetVolumeInformationW',
             'GlobalMemoryStatusEx', 'GetDiskFreeSpaceExW')
FLAGS = 0x2218
MEMORY = 512 * 1024**2
HOST = 16 * 1024**2
ARTIFACT = 2 * 1024**2
ROOT_RESERVE = 65536


class BasicLimit(C.Structure):
    _fields_ = [('process_time', C.c_int64), ('job_time', C.c_int64), ('flags', W.DWORD),
                ('min_ws', C.c_size_t), ('max_ws', C.c_size_t), ('active', W.DWORD),
                ('affinity', C.c_size_t), ('priority', W.DWORD), ('scheduling', W.DWORD)]


class IoCounters(C.Structure):
    _fields_ = [(name, C.c_uint64) for name in ('read_ops', 'write_ops', 'other_ops', 'read_bytes', 'write_bytes', 'other_bytes')]


class ExtendedLimit(C.Structure):
    _fields_ = [('basic', BasicLimit), ('io', IoCounters), ('process_memory', C.c_size_t),
                ('job_memory', C.c_size_t), ('peak_process', C.c_size_t), ('peak_job', C.c_size_t)]


class Accounting(C.Structure):
    _fields_ = [(name, C.c_int64) for name in ('user', 'kernel', 'period_user', 'period_kernel')]
    _fields_ += [(name, W.DWORD) for name in ('faults', 'total', 'active', 'terminated')]


class PidLayout(C.Structure):
    _fields_ = [('assigned', W.DWORD), ('listed', W.DWORD), ('pids', C.c_size_t * 1)]


class MemoryStatus(C.Structure):
    _fields_ = [('length', W.DWORD), ('load', W.DWORD)] + [(name, C.c_uint64) for name in
        ('total', 'available', 'page_total', 'page_available', 'virtual_total', 'virtual_available', 'extended')]


class G1Failure(Exception):
    def __init__(self, phase, reason, verdict='INCONCLUSIVE', winerror=None):
        super().__init__('G1 기준선의 소유권·자료·예산 조건을 확인하지 못했습니다.')
        self.phase, self.reason, self.verdict, self.winerror = phase, reason, verdict, winerror


def failure_record(phase, failure):
    return {'phase': getattr(failure, 'phase', phase), 'reason': getattr(failure, 'reason', 'UNEXPECTED_EXCEPTION'),
            'failureType': type(failure).__name__, 'winerror': getattr(failure, 'winerror', None),
            'verdict': getattr(failure, 'verdict', 'FAIL')}


def note_failure(result, phase, failure):
    error = failure_record(phase, failure)
    result.setdefault('firstFailure', error)
    result.setdefault('errors', []).append(error)
    if error['verdict'] == 'FAIL' or result.get('status') == 'FAIL': result['status'] = 'FAIL'
    else: result['status'] = 'INCONCLUSIVE'


def check_time(started, cleanup=False):
    if time.monotonic() - started >= (120 if cleanup else 100):
        raise G1Failure('TIME', 'COOPERATIVE_BUDGET_REACHED')


def digest(path):
    # 도구/명시 Python 실행 이미지 metadata만 읽는다. 큰 파일을 hash하러 진행하지 않는다.
    if not path.is_file() or path.stat().st_size > 4 * 1024**2:
        raise G1Failure('HASH', 'METADATA_FILE_LIMIT')
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Artifacts:
    """새 UUID root 안에만 기록한다. root 밖의 파일을 정리하거나 덮어쓰지 않는다."""
    def __init__(self, parent, run, started):
        if not parent.is_absolute() or parent.resolve(strict=True) != parent or parent.is_symlink() or parent.is_junction():
            raise G1Failure('ROOT', 'NONCANONICAL_PARENT')
        self.parent, self.run, self.started = parent, run, started
        self.root = parent / ('g1-empty-' + run)
        self.root.mkdir(exist_ok=False)
        self.marker = self.root / '.g1-owned'
        with self.marker.open('xb') as stream: stream.write(run.encode('ascii'))
        self.peak_bytes = ROOT_RESERVE + self.marker.stat().st_size

    def verify(self):
        if (self.root.is_symlink() or self.root.is_junction() or self.root.resolve(strict=True) != self.root
                or self.root.parent != self.parent or self.marker.read_text(encoding='ascii') != self.run):
            raise G1Failure('ROOT', 'OWNER_MARKER_MISMATCH', 'FAIL')

    def owned_bytes(self):
        self.verify()
        size = ROOT_RESERVE + self.root.stat().st_size
        for path in self.root.iterdir():
            if not path.is_file() or path.is_symlink() or path.is_junction():
                raise G1Failure('ROOT', 'UNEXPECTED_ENTRY', 'FAIL')
            size += path.stat().st_size
        self.peak_bytes = max(self.peak_bytes, size)
        return size

    def write(self, name, data):
        check_time(self.started, cleanup=name == 'receipt.json')
        if name not in ('prepared.json', 'snapshot-a.json', 'snapshot-b.json', 'receipt.json'):
            raise G1Failure('WRITE', 'UNAPPROVED_ARTIFACT', 'FAIL')
        payload = (json.dumps(data, indent=2, ensure_ascii=True) + '\n').encode('utf-8')
        # 기존 파일·staged·final·root 예약을 동시에 세며 조용히 잘라 기록하지 않는다.
        if len(payload) > ARTIFACT or self.owned_bytes() + len(payload) > HOST:
            raise G1Failure('WRITE', 'RAW_NOT_PERSISTED_BUDGET')
        target, staged = self.root/name, self.root/(name+'.tmp')
        if target.exists():
            raise G1Failure('WRITE', 'ARTIFACT_ALREADY_EXISTS', 'FAIL')
        with staged.open('xb') as stream: stream.write(payload)
        if staged.read_bytes() != payload: raise G1Failure('WRITE', 'STAGED_READBACK_MISMATCH', 'FAIL')
        staged.replace(target)
        if target.read_bytes() != payload: raise G1Failure('WRITE', 'FINAL_READBACK_MISMATCH', 'FAIL')
        self.owned_bytes()
        check_time(self.started, cleanup=name == 'receipt.json')
        return hashlib.sha256(payload).hexdigest()


def abi_layout():
    actual = {'pointer': C.sizeof(C.c_void_p), 'dword': C.sizeof(W.DWORD), 'basic': C.sizeof(BasicLimit),
              'extended': C.sizeof(ExtendedLimit), 'accounting': C.sizeof(Accounting),
              'pid': C.sizeof(PidLayout), 'pidOffset': PidLayout.pids.offset,
              'flagsOffset': BasicLimit.flags.offset, 'activeOffset': BasicLimit.active.offset,
              'affinityOffset': BasicLimit.affinity.offset, 'memoryStatus': C.sizeof(MemoryStatus)}
    expected = {'pointer': 8, 'dword': 4, 'basic': 64, 'extended': 144, 'accounting': 48,
                'pid': 16, 'pidOffset': 8, 'flagsOffset': 16, 'activeOffset': 40, 'affinityOffset': 48, 'memoryStatus': 64}
    return {'actual': actual, 'expected': expected, 'matches': actual == expected}


class G1Api:
    """고정9개 export만 바인딩한다. 프로세스 생성/상세 조회 API는 제공하지 않는다."""
    def __init__(self, started):
        self.started, self.calls = started, []
        try: kernel = C.WinDLL('kernel32', use_last_error=True)
        except OSError as failure:
            raise G1Failure('BIND', 'KERNEL32_UNAVAILABLE', winerror=getattr(failure, 'winerror', None)) from failure
        signatures = {
            'CreateJobObjectW': ([C.c_void_p, W.LPCWSTR], W.HANDLE),
            'SetInformationJobObject': ([W.HANDLE, C.c_int, C.c_void_p, W.DWORD], W.BOOL),
            'QueryInformationJobObject': ([W.HANDLE, C.c_int, C.c_void_p, W.DWORD, C.POINTER(W.DWORD)], W.BOOL),
            'CloseHandle': ([W.HANDLE], W.BOOL),
            'GetCurrentProcess': ([], W.HANDLE),
            'GetProcessAffinityMask': ([W.HANDLE, C.POINTER(C.c_size_t), C.POINTER(C.c_size_t)], W.BOOL),
            'GetVolumeInformationW': ([W.LPCWSTR, W.LPWSTR, W.DWORD, C.c_void_p, C.c_void_p, C.c_void_p, W.LPWSTR, W.DWORD], W.BOOL),
            'GlobalMemoryStatusEx': ([C.POINTER(MemoryStatus)], W.BOOL),
            'GetDiskFreeSpaceExW': ([W.LPCWSTR, C.POINTER(C.c_uint64), C.POINTER(C.c_uint64), C.POINTER(C.c_uint64)], W.BOOL),
        }
        if set(signatures) != set(API_NAMES): raise G1Failure('BIND', 'EXPORT_ALLOWLIST_MISMATCH', 'FAIL')
        self.functions = {}
        for name, (arguments, returned) in signatures.items():
            try: function = getattr(kernel, name)
            except AttributeError as failure: raise G1Failure('BIND', 'EXPORT_UNAVAILABLE') from failure
            function.argtypes, function.restype = arguments, returned
            self.functions[name] = function

    def call(self, name, *args, closing=False):
        if name not in API_NAMES: raise G1Failure('API', 'UNAPPROVED_EXPORT', 'FAIL')
        # 정리는 시간이 지나도 딱 한 번 시도한다. 지연/초과는 성공으로 숨기지 않는다.
        if not closing: check_time(self.started)
        began = time.monotonic()
        value = self.functions[name](*args)
        error = C.get_last_error() if not value else None
        self.calls.append({'api': name, 'beganMonotonic': began, 'finishedMonotonic': time.monotonic(),
                           'success': bool(value), 'winerror': error})
        if not value:
            raise G1Failure('API_'+name, 'WINAPI_RETURNED_FAILURE', winerror=error) from C.WinError(error)
        return value


def preflight(api, parent):
    filesystem = C.create_unicode_buffer(64)
    api.call('GetVolumeInformationW', parent.anchor, None, 0, None, None, None, filesystem, len(filesystem))
    memory = MemoryStatus(); memory.length = C.sizeof(memory)
    api.call('GlobalMemoryStatusEx', C.byref(memory))
    available, total, free = C.c_uint64(), C.c_uint64(), C.c_uint64()
    api.call('GetDiskFreeSpaceExW', str(parent), C.byref(available), C.byref(total), C.byref(free))
    current = api.call('GetCurrentProcess')
    mask, system = C.c_size_t(), C.c_size_t()
    api.call('GetProcessAffinityMask', current, C.byref(mask), C.byref(system))
    return mask.value & -mask.value, {'filesystem': filesystem.value, 'availableMemoryBytes': memory.available,
                                    'availableDiskBytes': available.value}


def query(api, job, kind, value):
    returned = W.DWORD()
    try:
        api.call('QueryInformationJobObject', job, kind, C.byref(value), C.sizeof(value), C.byref(returned))
        failure = None
    except G1Failure as caught: failure = failure_record('QUERY', caught)
    return returned.value, failure


def read_limits(api, job):
    value = ExtendedLimit()
    length, failure = query(api, job, 9, value)
    return {'returnLengthBytes': length, 'expectedBytes': C.sizeof(value), 'flags': value.basic.flags,
            'queryFailure': failure,
            'activeProcessLimit': value.basic.active, 'affinityMask': value.basic.affinity,
            'jobMemoryLimitBytes': value.job_memory, 'peakJobCommitBytes': value.peak_job}


def verify_limits(value, affinity):
    if value['queryFailure']:
        raise G1Failure('LIMIT', 'QUERY_FAILED', winerror=value['queryFailure']['winerror'])
    if value['returnLengthBytes'] != value['expectedBytes']:
        raise G1Failure('LIMIT', 'RETURN_LENGTH_MISMATCH')
    if (value['flags'] != FLAGS or value['activeProcessLimit'] != 1 or value['affinityMask'] != affinity
            or value['jobMemoryLimitBytes'] != MEMORY or value['peakJobCommitBytes'] > MEMORY):
        raise G1Failure('LIMIT', 'LIMIT_MISMATCH', 'FAIL')


def read_accounting(api, job):
    value = Accounting()
    length, failure = query(api, job, 1, value)
    return {'returnLengthBytes': length, 'expectedBytes': C.sizeof(value),
            'queryFailure': failure,
            'totalProcesses': value.total, 'activeProcesses': value.active, 'totalTerminatedProcesses': value.terminated}


def read_pids(api, job):
    buffer = C.create_string_buffer(65536)
    returned = W.DWORD()
    try:
        success = api.call('QueryInformationJobObject', job, 3, buffer, len(buffer), C.byref(returned))
        failure = None
    except G1Failure as caught:
        success, failure = False, failure_record('PID_QUERY', caught)
    row = decode_pid_list(buffer.raw, returned.value, bool(success),
                          failure['winerror'] if failure else None, pointer_bytes=C.sizeof(C.c_size_t),
                          dword_bytes=C.sizeof(W.DWORD), pid_offset=PidLayout.pids.offset)
    row['queryFailure'] = failure
    return row


def take_snapshot(api, job, phase, affinity):
    observed = {'phase': phase, 'atomicSnapshot': False, 'beganMonotonic': time.monotonic()}
    try:
        for name in ('limitsBefore', 'accountingBefore', 'pidList', 'accountingAfter', 'limitsAfter'):
            if name.startswith('limits'):
                observed[name] = read_limits(api, job)
                verify_limits(observed[name], affinity)
            elif name.startswith('accounting'):
                observed[name] = read_accounting(api, job)
                row = observed[name]
                if row['queryFailure']: raise G1Failure(phase, 'ACCOUNTING_QUERY_FAILED', winerror=row['queryFailure']['winerror'])
                if row['returnLengthBytes'] != row['expectedBytes']: raise G1Failure(phase, 'ACCOUNTING_LENGTH')
                if any(row[key] != 0 for key in ('totalProcesses', 'activeProcesses', 'totalTerminatedProcesses')):
                    raise G1Failure(phase, 'NONEMPTY_NEW_JOB_ACCOUNTING', 'FAIL')
            else:
                observed[name] = read_pids(api, job)
                row = observed[name]
                if not row['complete'] or not row['processQueriesAllowed']:
                    raise G1Failure(phase, 'PID_QUERY_OR_RETURN_UNCONFIRMED', winerror=row['winerror'])
                if row['rawPids']: raise G1Failure(phase, 'NONEMPTY_NEW_JOB_PID_LIST', 'FAIL')
        failure = None
    except BaseException as caught: failure = caught
    observed['finishedMonotonic'] = time.monotonic()
    if failure is not None: observed['failure'] = failure_record(phase, failure)
    return observed, failure


def execute(args, started):
    result = {'schemaVersion': 1, 'scope': 'G1_EMPTY_JOB_ONLY', 'status': 'INCONCLUSIVE',
              'runId': args.run_id, 'sourceCommit': args.source_commit, 'snapshots': [], 'errors': [],
              'controllerOutsideThisJob': True, 'childProcessesCreated': 0, 'payloadReadBytes': 0,
              'javaRuns': 0, 'junitRuns': 0, 'gradleRuns': 0, 'processDetailQueries': 0,
              'sourceBinding': 'CONTROLLER_DECLARED_COMMIT_WITH_ACTUAL_TOOL_HASHES_NO_GIT_SUBPROCESS',
              'limits': {'jobActiveProcesses': 1, 'jobCommitBytes': MEMORY, 'cpuCores': 1,
                         'javaHeapBytesUnused': 128*1024**2, 'hostBytes': HOST, 'logicalPayloadReadBytes': HOST,
                         'totalSecondsCooperative': 120, 'cleanupReserveSeconds': 20, 'handshakeSecondsUnused': 5},
              'hostBytesDefinition': 'LOGICAL_FILE_LENGTHS_PLUS_ROOT_STAT_AND_64KiB_RESERVE_NOT_PHYSICAL_ALLOCATION',
              'nativeHardTimeoutGuaranteed': False, 'cleanup': {'jobCreated': False, 'jobHandleClosed': False}}
    store = api = job = None
    try:
        if (sys.platform != 'win32' or sys.version_info < (3, 12)
                or sys.getwindowsversion().build != args.expected_windows_build):
            raise G1Failure('PREFLIGHT', 'UNAPPROVED_WINDOWS_RUNTIME')
        result['abi'] = abi_layout()
        if not result['abi']['matches']: raise G1Failure('ABI', 'UNSUPPORTED_X64_LAYOUT')
        result['python'] = {'version': list(sys.version_info[:3]), 'implementation': sys.implementation.name,
                            'executableSha256': digest(Path(sys.executable))}
        if result['python']['executableSha256'] != args.expected_python_sha256:
            raise G1Failure('PREFLIGHT', 'PYTHON_IMAGE_HASH_MISMATCH')
        parent = args.parent
        if not parent.is_absolute() or parent.resolve(strict=True) != parent:
            raise G1Failure('ROOT', 'PARENT_MISMATCH')
        store = Artifacts(parent, args.run_id, started)
        result['toolHashes'] = {path.name: digest(path) for path in (Path(__file__), Path(__file__).with_name('windows_job_model.py'))}
        api = G1Api(started)
        affinity, result['environment'] = preflight(api, parent)
        result['selectedAffinityMask'] = affinity
        if (result['environment']['filesystem'] != 'NTFS' or result['environment']['availableMemoryBytes'] < 1024**3
                or result['environment']['availableDiskBytes'] < 128*1024**2 or not affinity):
            raise G1Failure('PREFLIGHT', 'ENVIRONMENT_OR_CAPACITY_MISMATCH')
        store.write('prepared.json', result)
        # 무설정 Job을 만든 뒤 첫 Set은 정확한 승인 한도다. 어떤 자식도 생성/할당하지 않는다.
        job = api.call('CreateJobObjectW', None, None)
        result['cleanup']['jobCreated'] = True
        limits = ExtendedLimit()
        limits.basic.flags, limits.basic.active, limits.basic.affinity = FLAGS, 1, affinity
        limits.job_memory = MEMORY
        api.call('SetInformationJobObject', job, 9, C.byref(limits), C.sizeof(limits))
        result['limitsRequery'] = read_limits(api, job)
        verify_limits(result['limitsRequery'], affinity)
        for phase, filename in (('SNAPSHOT_A', 'snapshot-a.json'), ('SNAPSHOT_B', 'snapshot-b.json')):
            observed, failure = take_snapshot(api, job, phase, affinity)
            result['snapshots'].append(observed)
            if failure is not None:
                result.setdefault('firstAnomaly', observed)
                note_failure(result, phase, failure)
            try: store.write(filename, observed)
            except BaseException as write_failure:
                note_failure(result, phase+'_WRITE', write_failure)
                if failure is None: failure = write_failure
            if failure is not None: raise failure
        result['status'] = 'PASS_JOB_BASELINE_ONLY'
    except BaseException as failure: note_failure(result, 'EXECUTION', failure)
    finally:
        result['cleanup']['beganMonotonic'] = time.monotonic()
        if job is not None:
            try:
                api.call('CloseHandle', job, closing=True)
                result['cleanup']['jobHandleClosed'] = True
            except BaseException as failure:
                result['cleanup']['closeFailure'] = failure_record('JOB_CLOSE', failure)
                note_failure(result, 'JOB_CLOSE', G1Failure('JOB_CLOSE', 'CLOSE_UNCONFIRMED', 'FAIL', getattr(failure, 'winerror', None)))
        result['cleanup']['finishedMonotonic'] = time.monotonic()
        result['apiCalls'] = api.calls if api is not None else []
    # close 이후에만 완료 receipt를 쓴다. 성공에 대한 파일·stdout 결합 증거를 요구한다.
    receipt_sha = None
    result['elapsedSecondsThroughCleanup'] = time.monotonic()-started
    result['receiptAuthoritativeOnlyWithMatchingSuccessfulSummary'] = True
    if store is None:
        result['receiptNotAttempted'] = 'OWNED_ROOT_UNAVAILABLE'
    else:
        try:
            check_time(started, cleanup=True)
            result['peakObservedOwnedLogicalBytes'] = store.peak_bytes
            receipt_sha = store.write('receipt.json', result)
            check_time(started, cleanup=True)
        except BaseException as failure:
            receipt_sha = None
            note_failure(result, 'RECEIPT', failure)
            result['status'] = 'FAIL'
    code = 0 if result['status'] == 'PASS_JOB_BASELINE_ONLY' and receipt_sha else (4 if result['status'] == 'INCONCLUSIVE' else 1)
    print(json.dumps({'runId': args.run_id, 'status': result['status'], 'exitCode': code,
                      'receiptFinalized': receipt_sha is not None, 'receiptSha256': receipt_sha,
                      'firstFailure': result.get('firstFailure'), 'cleanup': result['cleanup'],
                      'abi': result.get('abi'), 'python': result.get('python'),
                      'g1Only': True, 'elapsedSeconds': time.monotonic()-started}))
    return code


def main():
    started = time.monotonic()
    parser = argparse.ArgumentParser(description='별도 승인된 자식0개 G1만 실행한다. 기본값은 BLOCKED다.')
    parser.add_argument('--execute-g1', action='store_true')
    parser.add_argument('--accept-cooperative-timeout-risk', action='store_true')
    parser.add_argument('--parent', type=Path, required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--expected-windows-build', type=int, required=True)
    parser.add_argument('--expected-python-sha256', required=True)
    args = parser.parse_args()
    if not args.execute_g1 or not args.accept_cooperative_timeout_risk:
        print(json.dumps({'status': 'BLOCKED', 'exitCode': 4, 'reason': 'EXPLICIT_G1_AND_NATIVE_RISK_APPROVAL_REQUIRED'}))
        return 4
    if (len(args.run_id) != 32 or len(args.source_commit) != 40 or len(args.expected_python_sha256) != 64
            or any(ch not in '0123456789abcdef' for ch in args.run_id+args.source_commit+args.expected_python_sha256)):
        print(json.dumps({'status': 'BLOCKED', 'exitCode': 4, 'reason': 'INVALID_PINNED_IDENTIFIERS'}))
        return 4
    return execute(args, started)


if __name__ == '__main__':
    try: code = main()
    except BaseException as failure:
        raise SystemExit(json.dumps({'status': 'FAIL', 'exitCode': 1, 'failureType': type(failure).__name__,
                                     'receiptFinalized': False}))
    raise SystemExit(code)
