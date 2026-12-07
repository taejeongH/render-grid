"""Job 진단의 순수 decoder·상태 규칙이다. OS/API/Job/파일 접근을 포함하지 않는다."""
from copy import deepcopy
import struct


def decode_pid_list(raw, return_length, success, winerror=None, *, pointer_bytes=8, dword_bytes=4, pid_offset=8):
    """Windows x64의 유한한 반환 데이터만 해석하며 불명확한 버퍼는 조회 허가로 쓰지 않는다."""
    valid_raw = isinstance(raw, bytes)
    data = raw if valid_raw else b''
    header_present = len(data) >= 8
    assigned, listed = struct.unpack_from('<II', data) if header_present else (None, None)
    valid_length = (isinstance(return_length, int) and not isinstance(return_length, bool)
                    and 0 <= return_length <= 0xffffffff)
    sizes_are_integers = all(type(value) is int and value >= 0 for value in (pointer_bytes, dword_bytes, pid_offset))
    layout = sizes_are_integers and pointer_bytes == 8 and dword_bytes == 4 and pid_offset == 8
    required = pid_offset + listed * pointer_bytes if header_present and sizes_are_integers else None
    bounded = bool(valid_raw and layout and header_present and valid_length
                   and 8 <= return_length <= len(data) <= 65536 and required <= return_length)
    # 큰 listed 값의 배열/format을 만들기 전에 길이를 검사한다. Python 정수는 wrap하지 않는다.
    pids = list(struct.unpack_from('<' + 'Q' * listed, data, 8)) if bounded else []
    complete = bool(isinstance(success, bool) and success and bounded and assigned == listed)
    result = {'success': bool(success) if isinstance(success, bool) else False, 'winerror': winerror,
              'bufferBytes': len(data), 'rawHeaderHex': data[:8].hex(), 'returnLengthBytes': return_length,
              'pidOffsetBytes': pid_offset, 'pointerBytes': pointer_bytes,
              'numberOfAssignedProcesses': assigned, 'numberOfProcessIdsInList': listed,
              'requiredBytes': required, 'bounded': bounded, 'complete': complete, 'rawPids': pids,
              'duplicatePids': len(pids) != len(set(pids)), 'zeroPid': 0 in pids,
              'invalidDwordPids': [pid for pid in pids if not 0 < pid <= 0xffffffff]}
    result['processQueriesAllowed'] = process_queries_allowed(result)
    return result


def process_queries_allowed(listing):
    """구조적으로 온전한 목록만 후속 읽기 전용 관측에 쓴다. 실행/상한 승인은 별개다."""
    pids = listing.get('rawPids')
    if not isinstance(pids, list) or not all(type(pid) is int and 0 < pid <= 0xffffffff for pid in pids):
        return False
    return bool(listing.get('success') is True and listing.get('bounded') is True and listing.get('complete') is True
                and listing.get('numberOfAssignedProcesses') == listing.get('numberOfProcessIdsInList') == len(pids)
                and len(pids) == len(set(pids)) and not listing.get('duplicatePids')
                and not listing.get('zeroPid') and not listing.get('invalidDwordPids'))


def with_trigger_usage(observation, usage):
    result = deepcopy(observation)
    if usage is not None:
        result['triggerUsage'] = {key: deepcopy(usage[key]) for key in ('pids', 'peakCommitBytes', 'workingSetBytes')}
    return result


def observation_is_acceptable(observation):
    listing = observation.get('pidList', {})
    limits = observation.get('limitsAfter', {})
    accounting = observation.get('accountingAfter', {})
    return bool(not observation.get('errors') and not observation.get('diagnosticFailure')
                and not observation.get('notQueried') and process_queries_allowed(listing)
                and limits.get('layoutMatches') and accounting.get('layoutMatches')
                and len(listing.get('rawPids', [])) <= 1 and accounting.get('activeProcesses', 2) <= 1)


def failure_state(state, phase, failure_type, channel='primary'):
    """입력을 바꾸지 않고 실패와 최초 원인을 보존한 다음 상태를 반환한다."""
    result = deepcopy(state)
    result['status'] = 'FAIL'
    error = {'phase': phase, 'failureType': failure_type}
    if channel == 'primary': result.setdefault('primaryFailure', error)
    elif channel == 'secondary': result.setdefault('secondaryDiagnosticErrors', []).append(error)
    elif channel == 'write': result.setdefault('diagnosticWriteErrors', []).append(error)
    elif channel == 'cleanup':
        result.setdefault('primaryFailure', error)
        result.setdefault('cleanupFailures', []).append(error)
    else: raise ValueError('정의하지 않은 진단 오류 채널입니다.')
    return result


def anomaly_state(state, observation):
    result = deepcopy(state)
    result.setdefault('firstJobAnomaly', deepcopy(observation))
    return result


def observation_state(state, phase, observation, anomaly=False):
    result = deepcopy(state)
    observed = deepcopy(observation)
    observed['phase'] = phase
    if anomaly: result = anomaly_state(result, observed)
    if len(result.setdefault('jobDiagnostics', [])) < 12: result['jobDiagnostics'].append(observed)
    else: result['diagnosticSnapshotsDropped'] = result.get('diagnosticSnapshotsDropped', 0) + 1
    return result, observed


def capture_diagnostic(state, phase, observe, writer, anomaly=False):
    """IO는 주입된 경계에만 둔다. 반환 state를 적용한 뒤 원래 writer 예외를 다시 던질 수 있다."""
    try: observed = observe()
    except (KeyboardInterrupt, SystemExit): raise
    except Exception as failure:
        observed = {'diagnosticFailure': {'failureType': type(failure).__name__,
                                         'winerror': getattr(failure, 'winerror', None)}}
    result, observed = observation_state(state, phase, observed, anomaly)
    payload = {'runId': result['runId'], 'firstJobAnomaly': result.get('firstJobAnomaly'),
               'snapshots': result['jobDiagnostics']}
    try: writer(deepcopy(payload))
    except BaseException as failure:
        return {'state': failure_state(result, phase, type(failure).__name__, 'write'),
                'observation': observed, 'failure': failure}
    return {'state': result, 'observation': observed, 'failure': None}


def run_cleanup_preserving(result, phase, action):
    """가짜 action으로 시험 가능한 coordinator다. 정리 실패도 최초 원인을 덮지 않고 재전파한다."""
    try: return action()
    except BaseException as failure:
        result.update(failure_state(result, phase, type(failure).__name__, 'cleanup'))
        raise
