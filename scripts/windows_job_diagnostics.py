"""승인된 후속 실행에서만 호출할 자기 Windows Job의 읽기 전용 진단이다."""
import ctypes as C
from ctypes import wintypes as W
from pathlib import Path
import struct
import time

from windows_e2e_scope import BasicLimits, ExtendedLimits


class PidListLayout(C.Structure):
    _fields_ = [('assigned', C.c_uint32), ('listed', C.c_uint32), ('pids', C.c_size_t * 1)]


class BasicAccounting(C.Structure):
    _fields_ = [(name, C.c_int64) for name in ('user', 'kernel', 'period_user', 'period_kernel')]
    _fields_ += [(name, C.c_uint32) for name in ('faults', 'total', 'active', 'terminated')]


def error_summary(failure):
    # 원인 메시지/경로/명령 인자는 공개하지 않는다.
    return {'failureType': type(failure).__name__, 'winerror': getattr(failure, 'winerror', None)}


def query_pid_list(scope):
    """고정 버퍼를 한 번 조회한다. 불완전/잘못된 반환은 추측하거나 재조회하지 않는다."""
    size = 65536
    buffer = C.create_string_buffer(size)
    returned_bytes = W.DWORD()
    success = scope.kernel.QueryInformationJobObject(scope.job, 3, buffer, size, C.byref(returned_bytes))
    winerror = C.get_last_error() if not success else None
    assigned, listed = struct.unpack_from('<II', buffer.raw)
    offset = PidListLayout.pids.offset
    width = C.sizeof(C.c_size_t)
    required = offset + listed * width
    bounded = (offset == 8 and width == 8 and C.sizeof(W.DWORD) == 4
               and 8 <= returned_bytes.value <= size and required <= returned_bytes.value)
    # 실패 버퍼의 값도 raw header로 남기지만 안전한 PID로 사용하지 않는다.
    raw_pids = list(struct.unpack_from('<' + 'Q' * listed, buffer.raw, offset)) if bounded else []
    complete = bool(success and bounded and assigned == listed)
    return {'success': bool(success), 'winerror': winerror, 'bufferBytes': size,
            'rawHeaderHex': buffer.raw[:8].hex(),
            'returnLengthBytes': returned_bytes.value, 'pidOffsetBytes': offset, 'pointerBytes': width,
            'numberOfAssignedProcesses': assigned, 'numberOfProcessIdsInList': listed,
            'requiredBytes': required, 'bounded': bounded, 'complete': complete,
            'rawPids': raw_pids, 'duplicatePids': len(raw_pids) != len(set(raw_pids)), 'zeroPid': 0 in raw_pids,
            'invalidDwordPids': [pid for pid in raw_pids if not 0 < pid <= 0xffffffff]}


def query_accounting(scope):
    value = BasicAccounting()
    length = W.DWORD()
    scope.check(scope.kernel.QueryInformationJobObject(scope.job, 1, C.byref(value), C.sizeof(value), C.byref(length)))
    return {'returnLengthBytes': length.value, 'layoutBytes': C.sizeof(value),
            'layoutMatches': length.value == C.sizeof(value), 'totalProcesses': value.total,
            'activeProcesses': value.active, 'totalTerminatedProcesses': value.terminated}


def query_limits(scope):
    value = ExtendedLimits()
    length = W.DWORD()
    scope.check(scope.kernel.QueryInformationJobObject(scope.job, 9, C.byref(value), C.sizeof(value), C.byref(length)))
    return {'returnLengthBytes': length.value, 'layoutBytes': C.sizeof(value),
            'layoutMatches': length.value == C.sizeof(value), 'flags': value.basic.flags,
            'activeProcessLimit': value.basic.active, 'affinityMask': value.basic.affinity,
            'jobMemoryLimitBytes': value.job_memory, 'peakJobCommitBytes': value.peak_job}


def _membership(scope, handle):
    member = W.BOOL()
    scope.check(scope.kernel.IsProcessInJob(handle, scope.job, C.byref(member)))
    return bool(member.value)


def _process(scope, pid, expected, executable_paths):
    record = {'pid': pid, 'readOnlyAccess': 'QUERY_LIMITED_INFORMATION|SYNCHRONIZE', 'errors': []}
    record['beganMonotonic'] = time.monotonic()
    if not isinstance(pid, int) or isinstance(pid, bool) or not 0 < pid <= 0xffffffff:
        record['status'] = 'INVALID_PID_NOT_OPENED'
        return record
    # 생존 여부/소속 확인만 가능한 권한이며 VM_READ/TERMINATE/SET 권한은 요청하지 않는다.
    handle = scope.kernel.OpenProcess(0x1000 | 0x100000, False, pid)
    if not handle:
        record.update({'status': 'OPEN_FAILED_OR_EXIT_RACE', 'winerror': C.get_last_error()})
        return record
    try:
        member = _membership(scope, handle)
        record['inOwnedJobBefore'] = member
        if not member:
            record['status'] = 'NOT_MEMBER_NOW_OR_PID_REUSED'
            return record
        creation, exit_time, kernel, user = (C.c_uint64() for _ in range(4))
        scope.check(scope.kernel.GetProcessTimes(handle, C.byref(creation), C.byref(exit_time), C.byref(kernel), C.byref(user)))
        record['creationFileTime'] = creation.value
        record['exitFileTime'] = exit_time.value
        owned = next((item for item in expected if item['pid'] == pid), None)
        record['expectedActor'] = owned['actor'] if owned else 'UNTRACKED_OWNED_JOB_MEMBER'
        record['matchesExpectedCreation'] = creation.value == owned['creationFileTime'] if owned else None
        size = W.DWORD(32768)
        image = C.create_unicode_buffer(size.value)
        scope.check(scope.kernel.QueryFullProcessImageNameW(handle, 0, image, C.byref(size)))
        # 실제 경로는 저장하지 않고 명시 JDK의 고정 역할과 일치하는지만 공개한다.
        resolved_image = Path(image.value).resolve()
        record['imageRole'] = next((role for role, path in executable_paths.items() if resolved_image == path), 'OTHER_IN_OWNED_JOB')
        record['matchesExpectedImage'] = resolved_image == Path(owned['image']).resolve() if owned else None
        wait = scope.kernel.WaitForSingleObject(handle, 0)
        if wait not in (0, 258): raise C.WinError(C.get_last_error())
        record['signaledExit'] = wait == 0
        code = W.DWORD()
        scope.check(scope.kernel.GetExitCodeProcess(handle, C.byref(code)))
        record['exitCode'] = code.value
        record['inOwnedJobAfter'] = _membership(scope, handle)
        record['status'] = 'OBSERVED_SAME_HANDLE'
    except Exception as failure:
        record['status'] = 'QUERY_FAILED_OR_EXIT_RACE'
        record['errors'].append(error_summary(failure))
    finally:
        if not scope.kernel.CloseHandle(handle):
            record['errors'].append({'failureType': 'CloseHandleFailed', 'winerror': C.get_last_error()})
        record['finishedMonotonic'] = time.monotonic()
    return record


def snapshot(scope, expected, executable_paths, trigger_usage=None):
    """비원자적인 전후 관측을 분리한다. 새 Job/프로세스 생성이나 상한 변경은 하지 않는다."""
    started = time.monotonic()
    scope.kernel.IsProcessInJob.argtypes = [W.HANDLE, W.HANDLE, C.POINTER(W.BOOL)]
    scope.kernel.IsProcessInJob.restype = W.BOOL
    result = {'startedMonotonic': started, 'atomicSnapshot': False, 'errors': [],
              'trackedActors': [{key: item[key] for key in ('actor', 'pid', 'creationFileTime')} for item in expected],
              'layouts': {'pointerBytes': C.sizeof(C.c_void_p), 'dwordBytes': C.sizeof(W.DWORD),
                          'pidOffsetBytes': PidListLayout.pids.offset, 'pidStructureBytes': C.sizeof(PidListLayout),
                          'basicLimitsBytes': C.sizeof(BasicLimits), 'extendedLimitsBytes': C.sizeof(ExtendedLimits),
                          'accountingBytes': C.sizeof(BasicAccounting)}, 'processes': [], 'queryTimings': {}}
    if trigger_usage is not None:
        result['triggerUsage'] = {key: trigger_usage[key] for key in ('pids', 'peakCommitBytes', 'workingSetBytes')}

    def query(name, action):
        began = time.monotonic()
        try: result[name] = action()
        except Exception as failure: result['errors'].append({'phase': name, **error_summary(failure)})
        finally: result['queryTimings'][name] = {'beganMonotonic': began, 'finishedMonotonic': time.monotonic()}

    query('limitsBefore', lambda: query_limits(scope))
    query('accountingBefore', lambda: query_accounting(scope))
    query('pidList', lambda: query_pid_list(scope))
    listing = result.get('pidList', {})
    if (listing.get('complete') and not listing.get('duplicatePids')
            and not listing.get('zeroPid') and not listing.get('invalidDwordPids')):
        pids = list(dict.fromkeys(listing['rawPids'] + (trigger_usage['pids'] if trigger_usage else [])
                                 + [item['pid'] for item in expected]))
        for index, pid in enumerate(pids):
            if index >= 64 or time.monotonic() - started > 5:
                result['unobservedPids'] = pids[index:]
                result['errors'].append({'phase': 'PROCESS_OBSERVATIONS', 'failureType': 'DiagnosticBudgetReached'})
                break
            try: result['processes'].append(_process(scope, pid, expected, executable_paths))
            except Exception as failure:
                result['processes'].append({'pid': pid, 'status': 'OBSERVATION_FAILED', **error_summary(failure)})
    query('accountingAfter', lambda: query_accounting(scope))
    query('limitsAfter', lambda: query_limits(scope))
    result['elapsedSeconds'] = time.monotonic() - started
    return result
