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


def same_record(left, right):
    # bool과int의 Python 동등성처럼 값만 같은 변조도 발급 view 대조에서는 허용하지 않는다.
    if type(left) is not type(right):
        return False
    if type(left) is dict:
        return set(left) == set(right) and all(same_record(left[key], right[key]) for key in left)
    if type(left) in (list, tuple):
        return len(left) == len(right) and all(same_record(a, b) for a, b in zip(left, right))
    return type(left) in (str, int, float, bool, type(None)) and left == right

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


def _empty_observation(binding_mode):
    return {'origin': 'OS_REPORTED_UNATTESTED', 'bindingMode': binding_mode,
              'assurance': 'UNATTESTED', 'complete': False, 'admission': 'NOT_ADMITTED',
              'atomic': False, 'units': dict(UNITS), 'values': {}, 'apiEvents': [], 'errors': [],
              'unavailable': ['threadCount', 'fileLedger', 'globalFileReservation', 'metadataReadMeasurement'],
              'threadCount': None, 'fileLedger': None, 'trustedSensorProven': False,
              'osResourceCapProven': False, 'actualLifetimePeakProven': False,
              'sourceAttested': False, 'runtimeImageAttested': False,
              'handleOwnership': 'BORROWED_SELF_PSEUDO_NO_CLOSE'}


def observation(raw, expected, started_ns, phase, previous=None):
    return _observation(raw, expected, started_ns, phase, previous, 'FAKE_BINDING')


def _observation(raw, expected, started_ns, phase, previous, binding_mode):
    """API 기록을 변환하되 mandatory threadCount 부재로 항상 NOT_ADMITTED다."""
    result = _empty_observation(binding_mode)
    try:
        check(type(expected) is dict and set(expected) == {'pid', 'startIdentity', 'runId'}, 'EXPECTED_IDENTITY')
        check(uint(expected['pid'], U32) and expected['pid'] > 0
              and uint(expected['startIdentity'], MAX) and expected['startIdentity'] > 0, 'EXPECTED_IDENTITY')
        check(type(expected['runId']) is str and len(expected['runId']) == 32
              and all(char in '0123456789abcdef' for char in expected['runId']), 'RUN_ID')
        check(type(raw) is dict and set(raw) == {'bindingMode', 'clockBeforeNs', 'clockAfterNs', 'events', 'failure', 'secondaryErrors'}, 'RAW_FIELDS')
        check(raw['bindingMode'] == binding_mode, 'BINDING_MODE_NOT_APPROVED')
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


def seconds_ns(value):
    # 기존 budget의 초 단위 epoch를 같은 축의 정수ns로 양자화한다. 새 epoch를 만들지 않는다.
    check(type(value) in (int, float) and 0 <= value < float('inf') and value <= MAX / 1_000_000_000,
          'CLOCK_VALUE')
    result = int(value * 1_000_000_000)
    check(result <= MAX, 'CLOCK_VALUE')
    return result


def validate_context(context, expected_context, now_unix_ms):
    fields = {'runId', 'sourceCommit', 'clockId', 'startedSeconds', 'pythonImageSha256',
              'observedBeforeUnixMs', 'expiresUnixMs'}
    check(type(context) is dict and type(expected_context) is dict
          and set(context) == set(expected_context) == fields, 'CONTEXT_FIELDS')
    check(context == expected_context, 'CONTEXT_MISMATCH')
    for name, size in (('runId', 32), ('sourceCommit', 40), ('pythonImageSha256', 64)):
        check(type(context[name]) is str and len(context[name]) == size
              and all(char in '0123456789abcdef' for char in context[name]), 'CONTEXT_IDENTITY')
    check(type(context['clockId']) is str and 0 < len(context['clockId']) <= 64
          and all(char in 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-' for char in context['clockId']),
          'CLOCK_IDENTITY')
    seconds_ns(context['startedSeconds'])
    before, expires = context['observedBeforeUnixMs'], context['expiresUnixMs']
    check(all(uint(value, MAX) for value in (before, expires, now_unix_ms))
          and before <= now_unix_ms < expires and 0 < expires - before <= 30_000, 'SOURCE_FRESHNESS')


def prepared_observation(raw, baseline, context, expected_context, phase, *, now_unix_ms, previous=None):
    # OS provenance는 선언의 검증이다. fake 입력의 실제 OS 실행/attestation을 증명하지 않는다.
    mode = raw.get('bindingMode') if type(raw) is dict else None
    result = _empty_observation(mode)
    result['apiExecutionVerified'] = False
    result['rawObservation'] = copy_value(raw)
    try:
        validate_context(context, expected_context, now_unix_ms)
        check(mode in ('FAKE_BINDING', 'OS_REPORTED_UNATTESTED'), 'BINDING_MODE_NOT_APPROVED')
        check(type(baseline) is dict and set(baseline) == {'bindingMode', 'events', 'failure'}
              and baseline['bindingMode'] == mode, 'BASELINE_FIELDS')
        check(type(baseline['events']) is list and len(baseline['events']) <= 3, 'BASELINE_PARTIAL')
        result['baselineApiEvents'] = copy_value(baseline['events'])
        if baseline['failure'] is not None:
            failure = baseline['failure']
            check(type(failure) is dict and set(failure) == {'phase', 'code', 'exceptionType'}
                  and type(failure['phase']) is str and type(failure['code']) is str
                  and (failure['exceptionType'] is None or type(failure['exceptionType']) is str), 'FAILURE_FIELDS')
            result['errors'].append(copy_value(failure))
        check(len(baseline['events']) == 3 and baseline['failure'] is None, 'BASELINE_PARTIAL')
        values = []
        for index, event in enumerate(baseline['events']):
            check(type(event) is dict and set(event) == {'phase', 'api', 'result'}
                  and event['phase'] == ORDER[index] and event['api'] == SOURCES[ORDER[index]], 'BASELINE_ORDER')
            values.append(api_value(event['api'], event['result']))
        expected = {'pid': values[1], 'startIdentity': values[2]['startIdentity'], 'runId': context['runId']}
        result = _observation(raw, expected, seconds_ns(context['startedSeconds']), phase, previous, mode)
        result['apiExecutionVerified'] = False
        result['rawObservation'] = copy_value(raw)
        result['baselineApiEvents'] = copy_value(baseline['events'])
        result['sourceContext'] = copy_value(context)
        result['sourceFreshnessSeparateFromMonotonic'] = True
        if not result['errors']:
            check(api_value('GetCurrentProcess', raw['events'][0]['result']) == values[0], 'SELF_HANDLE_MISMATCH')
    except SensorError as error:
        result['errors'].append({'phase': 'PREPARATION', 'code': error.code, 'exceptionType': None})
    except BaseException as error:
        result['errors'].append({'phase': 'PREPARATION', 'code': 'OBSERVATION_UNKNOWN', 'exceptionType': type(error).__name__})
    return result

class ObservationJournal:
    """fake writer 수락과 API 관측은 영속 receipt·신뢰 증명과 별개다."""
    def __init__(self, writer):
        # 명시적인 None만 record_partial의 메모리 staging이다. 실패한 writer의 fallback은 없다.
        check(writer is None or callable(writer), 'WRITER')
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
                or row.get('apiExecutionVerified', False) is not False or row.get('sourceAttested', False) is not False
                or row.get('runtimeImageAttested', False) is not False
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

    def record_partial(self, row, expected_bytes, *, receipt_binding=None, _preowner_first=None):
        # bytes/flush/fsync는 fake writer의 주장만 대조하며 실제 파일/영속화를 수행하지 않는다.
        preowner = _preowner_first is not None and _preowner_first is self.firstFailure
        if self.firstFailure is not None and not preowner:
            self.failure({'code': 'RECORD_AFTER_FAILURE', 'exceptionType': None})
            return False
        try:
            check(type(row) is dict and row.get('origin') == 'OS_REPORTED_UNATTESTED'
                  and row.get('bindingMode') in ('FAKE_BINDING', 'OS_REPORTED_UNATTESTED')
                  and row.get('complete') is False and row.get('admission') == 'NOT_ADMITTED'
                  and row.get('assurance') == 'UNATTESTED' and row.get('trustedSensorProven') is False
                  and row.get('sourceAttested') is False and row.get('runtimeImageAttested') is False
                  and row.get('osResourceCapProven') is False and row.get('threadCount') is None
                  and row.get('apiExecutionVerified', False) is False
                  and row.get('nativeExecutionProven', False) is False
                  and type(row.get('errors')) is list, 'OBSERVATION_ADMISSION_INVALID')
            check((self.writer is None and expected_bytes is None)
                  or (type(expected_bytes) is int and 0 < expected_bytes <= 16*1024*1024), 'WRITE_UNCONFIRMED')
            if preowner:
                check(len(row['errors']) == 1 and row['errors'][0] == _preowner_first,
                      'OBSERVATION_ADMISSION_INVALID')
            for error in row['errors']:
                check(type(error) is dict and type(error.get('code')) is str, 'OBSERVATION_ADMISSION_INVALID')
                # 이미 보존한 pre-owner 오류는 row에 남기되 Journal에는 중복 등록하지 않는다.
                if not preowner:
                    self.failure(error)
            keys = {'accepted', 'writtenBytes', 'flushConfirmed', 'fsyncConfirmed'}
            if receipt_binding is not None:
                check(type(receipt_binding) is dict and set(receipt_binding) == {'runId', 'sourceCommit'}
                      and type(row.get('sourceContext')) is dict
                      and all(row['sourceContext'].get(key) == value for key, value in receipt_binding.items()),
                      'WRITE_UNCONFIRMED')
                keys |= set(receipt_binding)
            # 유효한 부분 관측은 writer의 실패/미확정 응답과 무관하게 보존한다.
            record = {'observation': copy_value(row), 'writeClaim': None,
                      'expectedBytes': expected_bytes, 'durabilityProven': False,
                      'reservationVerified': False, 'globalBudgetVerified': False,
                      'receiptBinding': copy_value(receipt_binding)}
            self.records.append(record)
            if self.writer is None:
                # True는 메모리 staging의 검사 결과일 뿐 파일 저장/인수 ack가 아니다.
                return self.firstFailure is None
            ack = self.writer(copy_value(row))
            check(type(ack) is dict and set(ack) == keys, 'WRITE_UNCONFIRMED')
            if receipt_binding is not None:
                check(all(ack[key] == value for key, value in receipt_binding.items()), 'WRITE_UNCONFIRMED')
            check(ack['accepted'] is True and type(ack['writtenBytes']) is int
                  and ack['writtenBytes'] == expected_bytes
                  and ack['flushConfirmed'] is True and ack['fsyncConfirmed'] is True, 'WRITE_UNCONFIRMED')
            record['writeClaim'] = copy_value(ack)
        except SensorError as error:
            self.failure({'code': error.code, 'exceptionType': None})
        except BaseException as error:
            self.failure({'code': 'WRITE_FAILED', 'exceptionType': type(error).__name__})
        return self.firstFailure is None

    def record_preowner_failure(self, context, phase, error, expected_bytes):
        # caller가 소유한 기존 Journal로 진단만 넘긴다. 실제 disk/flush/fsync는 수행하지 않는다.
        first = {'phase': phase, 'code': error.code if isinstance(error, SensorError) else 'OBSERVATION_UNKNOWN',
                 'exceptionType': type(error).__name__}
        if self.firstFailure is not None:
            self.failure(first)
            return False
        # 입력/byte/writer 검사보다 원래 오류를 먼저 보존한다.
        self.failure(first)
        first = self.firstFailure
        try:
            check(type(context) is dict, 'WRITE_UNCONFIRMED')
            for key, size in (('runId', 32), ('sourceCommit', 40)):
                value = context.get(key)
                check(type(value) is str and len(value) == size
                      and all(char in '0123456789abcdef' for char in value), 'WRITE_UNCONFIRMED')
            row = _empty_observation('OS_REPORTED_UNATTESTED')
            row['apiExecutionVerified'] = row['nativeExecutionProven'] = False
            row['sourceContext'] = copy_value(context)
            row['errors'] = [first]
            row['preOwnerFailure'] = {'phase': phase, 'ownerReturned': False,
                                     'nativeOutcomeVerified': False, 'callerPhaseReportOnly': True}
        except BaseException as secondary:
            self.failure({'code': 'WRITE_UNCONFIRMED', 'exceptionType': type(secondary).__name__})
            return False
        return self.record_partial(row, expected_bytes,
            receipt_binding={'runId': context['runId'], 'sourceCommit': context['sourceCommit']},
            _preowner_first=first)
