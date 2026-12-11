"""미연결 TEST-only 자기 센서. 명시 fake table만 실행 가능하고 native bind는 닫혀 있다."""
from controller_os_observation import APIS, ORDER, SOURCES, SensorError, check, api_value, copy_value


def bind_windows():
    # 별도 승인·검증 전 어떤 인자/환경 변수로도 native DLL 경계를 열지 않는다.
    raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')
    # 아래 후보 binding은 미실행 source다. fake 테스트는 이 함수도 호출하지 않는다.
    import ctypes as C
    DWORD, BOOL, HANDLE, SIZE_T = C.c_uint32, C.c_int32, C.c_void_p, C.c_size_t

    class FileTime(C.Structure):
        _fields_ = [('low', DWORD), ('high', DWORD)]

    class Memory(C.Structure):
        _fields_ = [('cb', DWORD), ('faults', DWORD)]
        _fields_ += [(key, SIZE_T) for key in ('peakWorkingSet', 'workingSet', 'peakPaged', 'paged',
                                              'peakNonPaged', 'nonPaged', 'pagefile', 'peakPagefile', 'private')]

    check(C.sizeof(HANDLE) == C.sizeof(SIZE_T) == 8 and C.sizeof(DWORD) == C.sizeof(BOOL) == 4
          and C.sizeof(FileTime) == 8 and C.sizeof(Memory) == 80
          and Memory.private.offset == 72, 'WINDOWS_X64_ABI')
    # System32 검색만 요청하는 후보다. loaded image/DLL attestation은 별도 미해결이다.
    kernel = C.WinDLL('kernel32.dll', use_last_error=True, winmode=0x00000800)
    signatures = {'GetCurrentProcess': (HANDLE, []), 'GetCurrentProcessId': (DWORD, []),
                  'GetProcessTimes': (BOOL, [HANDLE] + [C.POINTER(FileTime)] * 4),
                  'K32GetProcessMemoryInfo': (BOOL, [HANDLE, C.POINTER(Memory), DWORD]),
                  'GetProcessHandleCount': (BOOL, [HANDLE, C.POINTER(DWORD)])}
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
    return {'GetCurrentProcess': lambda: simple('GetCurrentProcess'),
            'GetCurrentProcessId': lambda: simple('GetCurrentProcessId'), 'GetProcessTimes': times,
            'K32GetProcessMemoryInfo': memory, 'GetProcessHandleCount': handles}


class SelfWindowsAdapter:
    def __init__(self, api_table, clock_ns, *, fake_only=False):
        check(fake_only is True, 'EXPLICIT_FAKE_GATE_REQUIRED')
        check(type(api_table) is dict and set(api_table) == set(APIS)
              and all(callable(item) for item in api_table.values()) and callable(clock_ns), 'FAKE_TABLE')
        self.apis, self.clock = dict(api_table), clock_ns

    def collect(self):
        raw = {'bindingMode': 'FAKE_BINDING', 'clockBeforeNs': None, 'clockAfterNs': None,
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