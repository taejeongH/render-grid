"""미연결 TEST-only 자기 센서. 명시 fake table만 실행 가능하고 native bind는 닫혀 있다."""
from controller_os_observation import APIS, ORDER, SOURCES, SensorError, check, api_value, copy_value, validate_context, prepared_observation, ObservationJournal, same_record


# 같은 선언을 순수 layout 검토와 미실행 ctypes 후보가 공유한다.
FILETIME_FIELDS = (('low', 'DWORD'), ('high', 'DWORD'))
MEMORY_FIELDS = (('cb', 'DWORD'), ('faults', 'DWORD')) + tuple(
    (key, 'SIZE_T') for key in ('peakWorkingSet', 'workingSet', 'peakPaged', 'paged',
                               'peakNonPaged', 'nonPaged', 'pagefile', 'peakPagefile', 'private'))
SIGNATURES = {'GetCurrentProcess': ('HANDLE', ()), 'GetCurrentProcessId': ('DWORD', ()),
              'GetProcessTimes': ('BOOL', ('HANDLE', 'FILETIME*', 'FILETIME*', 'FILETIME*', 'FILETIME*')),
              'K32GetProcessMemoryInfo': ('BOOL', ('HANDLE', 'MEMORY*', 'DWORD')),
              'GetProcessHandleCount': ('BOOL', ('HANDLE', 'DWORD*'))}


def static_abi(pointer_bytes=8):
    # 정수 정렬 계산일 뿐 실제 ctypes/Windows runtime layout 검증이 아니다.
    check(type(pointer_bytes) is int and pointer_bytes == 8, 'WINDOWS_X64_ABI')
    widths = {'DWORD': 4, 'SIZE_T': pointer_bytes}
    def layout(fields):
        offset, offsets = 0, {}
        alignment = max(widths[kind] for _, kind in fields)
        for name, kind in fields:
            size = widths[kind]
            offset = ((offset + size - 1) // size) * size
            offsets[name] = offset
            offset += size
        return {'size': ((offset + alignment - 1) // alignment) * alignment, 'offsets': offsets}
    return {'pointerBytes': 8, 'boolBytes': 4, 'filetime': layout(FILETIME_FIELDS),
            'memory': layout(MEMORY_FIELDS), 'runtimeVerified': False}


def prepare_w_sensor0(context, expected_context, clock, budget_clock, *, now_unix_ms, abi):
    # callable identity를 비교할 뿐 clock/API/binder를 호출하지 않는다.
    validate_context(context, expected_context, now_unix_ms)
    check(callable(clock) and clock is budget_clock, 'CLOCK_CALLABLE_MISMATCH')
    check(type(abi) is dict and abi == static_abi(), 'STATIC_ABI_MISMATCH')
    return {'executionGate': 'BLOCKED', 'context': copy_value(context), 'signatures': copy_value(SIGNATURES),
            'abi': copy_value(abi), 'baselineCalls': 3, 'windowCalls': 7, 'maxDirectCalls': 10,
            'nativeExecuted': False, 'clockCallableIdentityCompared': True,
            'sourceAttested': False, 'runtimeImageAttested': False}


def call_preowner(journal, create_owner, context, expected_context, clock, budget_clock,
                  *, now_unix_ms, expected_bytes):
    """기존 caller의 Journal을 owner 반환 전후에 인계하는 좁은 TEST-only 경계다."""
    check(type(journal) is ObservationJournal, 'WRITER')
    if getattr(journal, '_preowner_attempted', False):
        error = SensorError('CAPTURE_RETRY_DENIED')
        journal.failure({'phase': 'PREPARE', 'code': error.code, 'exceptionType': type(error).__name__})
        return {'owner': None, 'error': error, 'journal': journal, 'ownerReturned': False,
                'complete': False, 'admission': 'NOT_ADMITTED'}
    phase = 'PREPARE'
    phases = ('PREPARE', 'CTYPES_IMPORT', 'ABI', 'DLL_LOAD', 'EXPORT_BIND',
              'CALLBACK_TABLE', 'OWNER_FACTORY', 'OWNER_RETURN')
    def mark(next_phase):
        nonlocal phase
        check(next_phase in phases and phases.index(next_phase) >= phases.index(phase), 'PHASE')
        phase = next_phase
    try:
        journal._preowner_attempted = True
        check(journal.firstFailure is None, 'RECORD_AFTER_FAILURE')
        prepare_w_sensor0(context, expected_context, clock, budget_clock, now_unix_ms=now_unix_ms, abi=static_abi())
        check(callable(create_owner), 'WRITER')
        owner = create_owner(mark)
        mark('OWNER_RETURN')
        check(type(owner) is SensorInvocation and owner._journal is journal
              and same_record(owner._context, context), 'INVOCATION_OWNER_MISMATCH')
        return {'owner': owner, 'error': None, 'journal': journal, 'ownerReturned': True,
                'complete': False, 'admission': 'NOT_ADMITTED'}
    except BaseException as error:
        # 원형 exception object는 caller에만 넘긴다. 공개 receipt에는 type/code/phase만 쓴다.
        try:
            journal.record_preowner_failure(expected_context, phase, error, expected_bytes)
        except BaseException as secondary:
            if journal.firstFailure is None:
                journal.failure({'phase': phase, 'code': error.code if isinstance(error, SensorError) else 'OBSERVATION_UNKNOWN',
                                 'exceptionType': type(error).__name__})
            journal.failure({'code': 'WRITE_FAILED', 'exceptionType': type(secondary).__name__})
        return {'owner': None, 'error': error, 'journal': journal, 'ownerReturned': False,
                'complete': False, 'admission': 'NOT_ADMITTED'}
def bind_windows(*, clock=None, budget_clock=None, context=None, expected_context=None,
                 writer=None, now_unix_ms=None, journal=None, expected_bytes=None):
    # 별도 승인·검증 전 어떤 인자/환경 변수로도 native DLL 경계를 열지 않는다.
    raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')
    # caller가 binder 이전에 만든 Journal을 인수하며 새 writer/actor는 만들지 않는다.
    check(type(journal) is ObservationJournal, 'WRITER')
    def create_owner(mark):
        # 아래 후보 binding은 미실행 source다. fake 테스트는 이 함수도 호출하지 않는다.
        mark('PREPARE')
        check(type(journal) is ObservationJournal and journal.writer is writer
              and (writer is None or callable(writer)), 'WRITER')
        mark('CTYPES_IMPORT')
        import ctypes as C
        mark('ABI')
        DWORD, BOOL, HANDLE, SIZE_T = C.c_uint32, C.c_int32, C.c_void_p, C.c_size_t

        class FileTime(C.Structure):
            _fields_ = [(name, DWORD) for name, _ in FILETIME_FIELDS]

        class Memory(C.Structure):
            _fields_ = [(name, {'DWORD': DWORD, 'SIZE_T': SIZE_T}[kind]) for name, kind in MEMORY_FIELDS]

        check(C.sizeof(HANDLE) == C.sizeof(SIZE_T) == 8 and C.sizeof(DWORD) == C.sizeof(BOOL) == 4
              and C.sizeof(FileTime) == 8 and C.sizeof(Memory) == 80
              and Memory.private.offset == 72, 'WINDOWS_X64_ABI')
        # System32 검색만 요청하는 후보다. loaded image/DLL attestation은 별도 미해결이다.
        mark('DLL_LOAD')
        kernel = C.WinDLL('kernel32.dll', use_last_error=True, winmode=0x00000800)
        types = {'HANDLE': HANDLE, 'DWORD': DWORD, 'BOOL': BOOL, 'FILETIME*': C.POINTER(FileTime),
                 'MEMORY*': C.POINTER(Memory), 'DWORD*': C.POINTER(DWORD)}
        signatures = {name: (types[result], [types[kind] for kind in args])
                      for name, (result, args) in SIGNATURES.items()}
        mark('EXPORT_BIND')
        functions = {}
        for name, (restype, argtypes) in signatures.items():
            function = getattr(kernel, name)
            function.restype, function.argtypes = restype, argtypes
            functions[name] = function

        def call(name, *args):
            check(kernel is not None, 'KERNEL_BINDING_REQUIRED')
            C.set_last_error(0)
            value = functions[name](*args)
            return value, C.get_last_error()

        def simple(name):
            value, error = call(name)
            return {'returnValue': value, 'lastError': error, 'data': {}}

        def times(handle):
            creation, exit_time, user, kernel_time = FileTime(), FileTime(), FileTime(), FileTime()
            value, error = call('GetProcessTimes', handle, C.byref(creation), C.byref(exit_time),
                                C.byref(kernel_time), C.byref(user))
            # 실행 중 exit_time은 미정의이므로 읽거나 공개하지 않는다.
            data = {'creation': [creation.high, creation.low], 'kernel': [kernel_time.high, kernel_time.low],
                    'user': [user.high, user.low]} if value else {}
            return {'returnValue': value, 'lastError': error, 'data': data}

        def memory(handle):
            row = Memory(); row.cb = C.sizeof(row)
            value, error = call('K32GetProcessMemoryInfo', handle, C.byref(row), C.sizeof(row))
            data = {'cb': row.cb, 'privateUsage': row.private, 'workingSetSize': row.workingSet,
                    'peakPagefileUsage': row.peakPagefile, 'peakWorkingSetSize': row.peakWorkingSet} if value else {}
            return {'returnValue': value, 'lastError': error, 'data': data}

        def handles(handle):
            count = DWORD()
            value, error = call('GetProcessHandleCount', handle, C.byref(count))
            return {'returnValue': value, 'lastError': error, 'data': {'count': count.value} if value else {}}

        # kernel과 ctypes 소유 storage는 callback closure에 유지된다. close할 real handle은 생성하지 않는다.
        mark('CALLBACK_TABLE')
        table = {'GetCurrentProcess': lambda: simple('GetCurrentProcess'),
                 'GetCurrentProcessId': lambda: simple('GetCurrentProcessId'), 'GetProcessTimes': times,
                 'K32GetProcessMemoryInfo': memory, 'GetProcessHandleCount': handles}
        # 향후 승인된 binder도 raw dict를 실행 증거로 반환하지 않아야 한다. 이 mint 경계 역시 차단됐다.
        mark('OWNER_FACTORY')
        owner = SensorInvocation._from_native(table, clock=clock, budget_clock=budget_clock,
            context=context, expected_context=expected_context, writer=writer, now_unix_ms=now_unix_ms, journal=journal)
        # 이 사실 표시는 실제로 이 binder 후보를 통과한 owner에만 붙인다. attestation/proof가 아니다.
        mark('OWNER_RETURN')
        owner._binder_call_observed = True
        return owner
    return call_preowner(journal, create_owner, context, expected_context, clock, budget_clock,
                         now_unix_ms=now_unix_ms, expected_bytes=expected_bytes)


class SelfWindowsAdapter:
    def __init__(self, api_table, clock_ns, *, fake_only=False):
        check(fake_only is True, 'EXPLICIT_FAKE_GATE_REQUIRED')
        check(type(api_table) is dict and set(api_table) == set(APIS)
              and all(callable(item) for item in api_table.values()) and callable(clock_ns), 'FAKE_TABLE')
        self.apis, self.clock = dict(api_table), clock_ns
        self._binding_mode = 'FAKE_BINDING'

    def collect_baseline(self):
        # 호출자는 명시 fake gate를 거친다. sample까지 자동 실행하지 않는 별도3call이다.
        events, failure = [], None
        handle = None
        try:
            for phase in ('SELF_HANDLE', 'PID_BEFORE', 'TIMES_BEFORE'):
                api = SOURCES[phase]
                response = self.apis[api]() if api in ('GetCurrentProcess', 'GetCurrentProcessId') else self.apis[api](handle)
                events.append({'phase': phase, 'api': api, 'result': copy_value(response)})
                value = api_value(api, response)
                if phase == 'SELF_HANDLE':
                    handle = value
        except SensorError as error:
            failure = {'phase': phase, 'code': error.code, 'exceptionType': None}
        except BaseException as error:
            failure = {'phase': phase, 'code': 'API_OR_CLOCK_UNKNOWN', 'exceptionType': type(error).__name__}
        return {'bindingMode': self._binding_mode, 'events': events, 'failure': failure}

    def collect(self):
        raw = {'bindingMode': self._binding_mode, 'clockBeforeNs': None, 'clockAfterNs': None,
               'events': [], 'failure': None, 'secondaryErrors': []}
        phase = 'CLOCK_BEFORE'
        try:
            raw['clockBeforeNs'] = self.clock()
            check(type(raw['clockBeforeNs']) is int and 0 <= raw['clockBeforeNs'] <= 2**63-1, 'CLOCK_VALUE')
            handle = None
            for phase in ORDER:
                api = SOURCES[phase]
                response = self.apis[api]() if api in ('GetCurrentProcess', 'GetCurrentProcessId') else self.apis[api](handle)
                raw['events'].append({'phase': phase, 'api': api, 'result': copy_value(response)})
                converted = api_value(api, response)
                if phase == 'SELF_HANDLE':
                    handle = converted
        except SensorError as error:
            raw['failure'] = {'phase': phase, 'code': error.code, 'exceptionType': None}
        except BaseException as error:
            raw['failure'] = {'phase': phase, 'code': 'API_OR_CLOCK_UNKNOWN', 'exceptionType': type(error).__name__}
        finally:
            try:
                raw['clockAfterNs'] = self.clock()
            except BaseException as error:
                if raw['failure'] is None:
                    raw['failure'] = {'phase': 'CLOCK_AFTER', 'code': 'CLOCK_UNKNOWN', 'exceptionType': type(error).__name__}
                else:
                    raw['secondaryErrors'].append({'phase': 'CLOCK_AFTER', 'code': 'CLOCK_UNKNOWN', 'exceptionType': type(error).__name__})
                # 사후 clock 오류가 최초 API 오류를 덮지 않는다. None window도 pure 경계에서 거부한다.
        return raw


class SensorInvocation:
    """협조적 코드의 invocation 혼입 방지다. Python 변조 방지·OS attestation capability가 아니다."""
    @classmethod
    def _from_native(cls, table, *, clock=None, budget_clock=None, context=None,
                     expected_context=None, writer=None, now_unix_ms=None, journal=None):
        # native owner 생성도 별도 승인 전 어떤 인자/상태로도 활성화하지 않는다.
        raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')
        # 아래 owner 후보는 fake constructor를 호출하거나 fake 결과를 native로 재분류하지 않는다.
        prepare_w_sensor0(context, expected_context, clock, budget_clock, now_unix_ms=now_unix_ms, abi=static_abi())
        check(type(table) is dict and set(table) == set(APIS) and all(callable(item) for item in table.values()), 'FAKE_TABLE')
        owner = object.__new__(cls)
        source = object.__new__(SelfWindowsAdapter)
        source.apis, source.clock = dict(table), clock
        source._binding_mode = 'OS_REPORTED_UNATTESTED'
        owner._context = copy_value(context)
        check(type(journal) is ObservationJournal and journal.writer is writer
              and (writer is None or callable(writer)), 'WRITER')
        owner._sensor, owner._journal = source, journal
        owner._attempted = owner._redeemed = False
        owner._ticket = owner._issued_view = owner._capture = None
        owner._binding_kind, owner._binder_call_observed = 'OS_REPORTED_UNATTESTED', False
        return owner

    def __init__(self, api_table, clock, budget_clock, context, expected_context, writer,
                 *, now_unix_ms, fake_only=False):
        check(fake_only is True, 'EXPLICIT_FAKE_GATE_REQUIRED')
        prepare_w_sensor0(context, expected_context, clock, budget_clock, now_unix_ms=now_unix_ms, abi=static_abi())
        self._context = copy_value(context)
        self._sensor = SelfWindowsAdapter(api_table, clock, fake_only=True)
        self._journal = ObservationJournal(writer)
        self._attempted = self._redeemed = False
        self._ticket = self._issued_view = self._capture = None
        self._binding_kind, self._binder_call_observed = 'MOCK_ONLY', False

    def capture(self, phase, *, now_unix_ms):
        # 허용된 Mock invocation도 수집 시도는 한 번이다. baseline 실패 뒤 sample을 시작하지 않는다.
        check(self._binding_kind == 'MOCK_ONLY' or self._binder_call_observed is True, 'WINDOWS_SENSOR_BIND_BLOCKED')
        check(not self._attempted, 'CAPTURE_RETRY_DENIED')
        self._attempted = True
        validate_context(self._context, self._context, now_unix_ms)
        check(phase in ('PREPARE', 'ACTIVE', 'DRAINING', 'CLEANUP', 'CLOSED'), 'PHASE')
        baseline = self._sensor.collect_baseline()
        raw = {'bindingMode': self._sensor._binding_mode, 'clockBeforeNs': None, 'clockAfterNs': None,
               'events': [], 'failure': None, 'secondaryErrors': []}
        if baseline['failure'] is None:
            raw = self._sensor.collect()
        self._capture = {'context': copy_value(self._context), 'baseline': copy_value(baseline),
                         'raw': copy_value(raw), 'phase': phase, 'bindingKind': self._binding_kind}
        self._ticket = object()
        self._issued_view = copy_value(self._capture)
        return self._ticket, self._issued_view

    def record(self, ticket, view, expected_context, *, now_unix_ms, expected_bytes):
        try:
            check(not self._redeemed, 'RECEIPT_REPLAY_DENIED')
            # 다른 owner의 object를 추측 소비하거나 ticket만 바꾼 dict를 받아들이지 않는다.
            check(self._ticket is not None and ticket is self._ticket, 'INVOCATION_OWNER_MISMATCH')
            self._redeemed = True
            check(view is self._issued_view and same_record(view, self._capture), 'CAPTURE_VIEW_CHANGED')
            validate_context(self._context, expected_context, now_unix_ms)
            row = prepared_observation(self._capture['raw'], self._capture['baseline'],
                self._context, expected_context, self._capture['phase'], now_unix_ms=now_unix_ms)
            row['sourceContext'] = copy_value(self._context)
            row['invocationBinding'] = {'mockOnly': self._binding_kind == 'MOCK_ONLY', 'ownerScoped': True, 'oneShotInThisInterpreter': True,
                'nativeBinderInvoked': self._binder_call_observed, 'nativeExecutionProven': False,
                'runId': self._context['runId'], 'sourceCommit': self._context['sourceCommit']}
            binding = {'runId': self._context['runId'], 'sourceCommit': self._context['sourceCommit']}
            self._journal.record_partial(row, expected_bytes, receipt_binding=binding)
        except SensorError as error:
            self._journal.failure({'code': error.code, 'exceptionType': None})
        except BaseException as error:
            self._journal.failure({'code': 'OBSERVATION_UNKNOWN', 'exceptionType': type(error).__name__})
        return self.summary()

    def summary(self):
        # 진단 복사본을 바꿔도 내부 기록/실행 증거가 되지 않는다. opaque ticket은 직렬화하지 않는다.
        return copy_value({'records': self._journal.records, 'firstFailure': self._journal.firstFailure,
            'secondary': self._journal.secondary, 'bindingKind': self._binding_kind,
            'nativeBinderInvoked': self._binder_call_observed,
            'nativeExecutionProven': False, 'apiExecutionVerified': False, 'sourceAttested': False,
            'runtimeImageAttested': False, 'complete': False, 'admission': 'NOT_ADMITTED'})
