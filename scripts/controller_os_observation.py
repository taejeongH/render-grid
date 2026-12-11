"""OS 보고값의 순수 변환 경계. fake 출처를 OS 신뢰·완전 snapshot으로 승격하지 않는다."""
MAX = 2**63 - 1
U32 = 2**32 - 1
U64 = 2**64 - 1
APIS = ('GetCurrentProcess', 'GetCurrentProcessId', 'GetProcessTimes',
        'K32GetProcessMemoryInfo', 'GetProcessHandleCount')
ORDER = ('SELF_HANDLE', 'PID_BEFORE', 'TIMES_BEFORE', 'MEMORY', 'HANDLES', 'PID_AFTER', 'TIMES_AFTER')
SOURCES = dict(zip(ORDER, (APIS[0], APIS[1], APIS[2], APIS[3], APIS[4], APIS[1], APIS[2])))
UNITS = {'memory': 'bytes', 'cpu': 'nanoseconds', 'identity': 'FILETIME_100ns', 'elapsed': 'nanoseconds'}


class SensorError(Exception):
    def __init__(self, code):
        super().__init__('자기 프로세스 관측을 확인하지 못했습니다.')
        self.code = code


def check(value, code):
    if not value:
        raise SensorError(code)


def uint(value, maximum):
    return type(value) is int and 0 <= value <= maximum


def copy_value(value):
    if type(value) is dict:
        return {key: copy_value(item) for key, item in value.items()}
    if type(value) in (tuple, list):
        return [copy_value(item) for item in value]
    return value


def ticks(parts):
    check(type(parts) in (tuple, list) and len(parts) == 2
          and all(uint(part, U32) for part in parts), 'FILETIME_PARTS')
    return (parts[0] << 32) | parts[1]


def cpu_ns(parts):
    value = ticks(parts)
    check(value <= MAX // 100, 'CPU_CONVERSION_OVERFLOW')
    return value * 100


def api_value(api, row):
    check(api in APIS and type(row) is dict and set(row) == {'returnValue', 'lastError', 'data'}, 'API_ROW')
    result, error, data = row['returnValue'], row['lastError'], row['data']
    check(uint(error, U32), 'LAST_ERROR_INVALID')
    if api == 'GetCurrentProcess':
        check(uint(result, U64) and result > 0, 'SELF_HANDLE_INVALID')
    elif api == 'GetCurrentProcessId':
        check(uint(result, U32) and result > 0, 'SELF_PID_INVALID')
    else:
        check(type(result) is int and -(2**31) <= result < 2**31, 'BOOL_INVALID')
        check(result != 0, 'API_RETURNED_FALSE')
    # 성공에서 남은 lastError는 보존하되 API 실패로 오인하지 않는다.
    check(type(data) is dict, 'API_DATA')
    if api in ('GetCurrentProcess', 'GetCurrentProcessId'):
        check(not data, 'API_DATA')
        return result
    if api == 'GetProcessTimes':
        check(set(data) == {'creation', 'kernel', 'user'}, 'TIMES_FIELDS')
        creation = ticks(data['creation'])
        check(0 < creation <= MAX, 'CREATION_IDENTITY_RANGE')
        return {'startIdentity': creation, 'kernelCpuNs': cpu_ns(data['kernel']), 'userCpuNs': cpu_ns(data['user'])}
    if api == 'K32GetProcessMemoryInfo':
        check(set(data) == {'cb', 'privateUsage', 'workingSetSize', 'peakPagefileUsage', 'peakWorkingSetSize'}, 'MEMORY_FIELDS')
        check(type(data['cb']) is int and data['cb'] == 80, 'MEMORY_ABI_SIZE')
        check(all(uint(data[key], MAX) for key in data if key != 'cb'), 'MEMORY_RANGE')
        return {'committedBytes': data['privateUsage'], 'workingSetBytes': data['workingSetSize'],
                'osReportedPeakCommitBytes': data['peakPagefileUsage'],
                'osReportedPeakWorkingSetBytes': data['peakWorkingSetSize']}
    check(set(data) == {'count'} and uint(data['count'], U32), 'HANDLE_COUNT')
    return data['count']


def observation(raw, expected, started_ns, phase, previous=None):
    """API 기록을 변환하되 mandatory threadCount 부재로 항상 NOT_ADMITTED다."""
    result = {'origin': 'OS_REPORTED_UNATTESTED', 'bindingMode': 'FAKE_BINDING',
              'assurance': 'UNATTESTED', 'complete': False, 'admission': 'NOT_ADMITTED',
              'atomic': False, 'units': dict(UNITS), 'values': {}, 'apiEvents': [], 'errors': [],
              'unavailable': ['threadCount', 'fileLedger', 'globalFileReservation', 'metadataReadMeasurement'],
              'threadCount': None, 'fileLedger': None, 'trustedSensorProven': False,
              'osResourceCapProven': False, 'actualLifetimePeakProven': False,
              'sourceAttested': False, 'runtimeImageAttested': False,
              'handleOwnership': 'BORROWED_SELF_PSEUDO_NO_CLOSE'}
    try:
        check(type(expected) is dict and set(expected) == {'pid', 'startIdentity', 'runId'}, 'EXPECTED_IDENTITY')
        check(uint(expected['pid'], U32) and expected['pid'] > 0
              and uint(expected['startIdentity'], MAX) and expected['startIdentity'] > 0, 'EXPECTED_IDENTITY')
        check(type(expected['runId']) is str and len(expected['runId']) == 32
              and all(char in '0123456789abcdef' for char in expected['runId']), 'RUN_ID')
        check(type(raw) is dict and set(raw) == {'bindingMode', 'clockBeforeNs', 'clockAfterNs', 'events', 'failure', 'secondaryErrors'}, 'RAW_FIELDS')
        check(raw['bindingMode'] == 'FAKE_BINDING', 'BINDING_MODE_NOT_APPROVED')
        # 수집 중 최초 오류는 clock/변환 오류보다 먼저 남긴다. 후속 오류로 덮지 않는다.
        check(type(raw['secondaryErrors']) is list, 'SECONDARY_FIELDS')
        for failure in ([raw['failure']] if raw['failure'] is not None else []) + raw['secondaryErrors']:
            check(type(failure) is dict and set(failure) == {'phase', 'code', 'exceptionType'}
                  and type(failure['phase']) is str and type(failure['code']) is str
                  and (failure['exceptionType'] is None or type(failure['exceptionType']) is str), 'FAILURE_FIELDS')
            result['errors'].append(copy_value(failure))
        check(phase in ('PREPARE', 'ACTIVE', 'DRAINING', 'CLEANUP', 'CLOSED'), 'PHASE')
        check(uint(started_ns, MAX) and uint(raw['clockBeforeNs'], MAX) and uint(raw['clockAfterNs'], MAX)
              and started_ns <= raw['clockBeforeNs'] <= raw['clockAfterNs'], 'CLOCK_WINDOW')
        elapsed = raw['clockAfterNs'] - started_ns
        check(elapsed < (120_000_000_000 if phase in ('CLEANUP', 'CLOSED') else 100_000_000_000), 'PERIOD_EXPIRED')
        result['window'] = {'beforeNs': raw['clockBeforeNs'], 'afterNs': raw['clockAfterNs'],
                            'elapsedNs': elapsed, 'phase': phase, 'clockDomain': 'CALLER_SHARED_MONOTONIC_NS'}
        check(type(raw['events']) is list and len(raw['events']) <= len(ORDER), 'EVENT_COUNT')
        values = {}
        for index, event in enumerate(raw['events']):
            check(type(event) is dict and set(event) == {'phase', 'api', 'result'}, 'EVENT_FIELDS')
            check(event['phase'] == ORDER[index] and event['api'] == SOURCES[ORDER[index]], 'API_ORDER')
            result['apiEvents'].append(copy_value(event))
            values[event['phase']] = api_value(event['api'], event['result'])
        check(len(values) == len(ORDER), 'PARTIAL_API_SAMPLE')
        check(values['PID_BEFORE'] == values['PID_AFTER'] == expected['pid'], 'PID_IDENTITY_CHANGED')
        before, after = values['TIMES_BEFORE'], values['TIMES_AFTER']
        check(before['startIdentity'] == after['startIdentity'] == expected['startIdentity'], 'START_IDENTITY_CHANGED')
        check(after['kernelCpuNs'] >= before['kernelCpuNs'] and after['userCpuNs'] >= before['userCpuNs'], 'CPU_REGRESSION')
        result['identityBefore'] = {'pid': values['PID_BEFORE'], **before}
        result['identityAfter'] = {'pid': values['PID_AFTER'], **after}
        result['values'] = {**expected, **after, **values['MEMORY'], 'handleCount': values['HANDLES'], 'elapsedNs': elapsed}
        if previous is not None:
            check(type(previous) is dict and previous.get('errors') == [] and previous.get('values'), 'PREVIOUS_UNCONFIRMED')
            old = previous['values']
            check(all(old[key] == result['values'][key] for key in ('pid', 'startIdentity', 'runId')), 'PREVIOUS_IDENTITY_CHANGED')
            check(elapsed > old['elapsedNs'], 'SAMPLE_UNORDERED')
            check(after['kernelCpuNs'] >= old['kernelCpuNs'] and after['userCpuNs'] >= old['userCpuNs'], 'CPU_REGRESSION')
            phases = ('PREPARE', 'ACTIVE', 'DRAINING', 'CLEANUP', 'CLOSED')
            check(previous['window']['phase'] != 'CLOSED'
                  and phases.index(phase) >= phases.index(previous['window']['phase']), 'PHASE_REGRESSION')
    except SensorError as error:
        result['errors'].append({'phase': 'CONVERSION', 'code': error.code, 'exceptionType': None})
    except BaseException as error:
        result['errors'].append({'phase': 'CONVERSION', 'code': 'OBSERVATION_UNKNOWN', 'exceptionType': type(error).__name__})
    return result


class ObservationJournal:
    """fake writer 수락과 API 관측은 영속 receipt·신뢰 증명과 별개다."""
    def __init__(self, writer):
        check(callable(writer), 'WRITER')
        self.writer, self.firstFailure, self.secondary, self.records = writer, None, [], []

    def failure(self, row):
        if self.firstFailure is None:
            self.firstFailure = copy_value(row)
        else:
            self.secondary.append(copy_value(row))

    def record(self, row):
        if self.firstFailure is not None:
            self.failure({'code': 'RECORD_AFTER_FAILURE', 'exceptionType': None})
            return False
        if type(row) is not dict or row.get('admission') != 'NOT_ADMITTED' or row.get('complete') is not False:
            self.failure({'code': 'OBSERVATION_ADMISSION_INVALID', 'exceptionType': None})
            return False
        if (row.get('origin') != 'OS_REPORTED_UNATTESTED' or row.get('bindingMode') != 'FAKE_BINDING'
                or row.get('assurance') != 'UNATTESTED' or row.get('trustedSensorProven') is not False
                or row.get('osResourceCapProven') is not False or row.get('threadCount') is not None
                or type(row.get('errors')) is not list):
            self.failure({'code': 'OBSERVATION_ADMISSION_INVALID', 'exceptionType': None})
            return False
        for error in row.get('errors', []):
            self.failure(error)
        try:
            check(self.writer(copy_value(row)) is True, 'WRITE_UNCONFIRMED')
            self.records.append(copy_value(row))
        except SensorError as error:
            self.failure({'code': error.code, 'exceptionType': None})
        except BaseException as error:
            self.failure({'code': 'WRITE_FAILED', 'exceptionType': type(error).__name__})
        return self.firstFailure is None