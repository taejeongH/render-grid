"""미실행 TEST-only ctypes adapter. 입구·생성자·dispatch 모두 G2 P1 gate로 차단한다."""
from g2_lifecycle_contract import execution_gate
from g2_job_list_contract import CREATE_FLAGS, JOB_LIST_ATTRIBUTE, EXPECTED_ABI, require, create_suspended, descriptor
from g2_safety_contract import guarded_native


def deny_native():
    if execution_gate()['status'] == 'BLOCKED':
        raise RuntimeError('G2 native 생성은 아직 BLOCKED입니다.')


def try_create(job, request, budget):
    blocked = execution_gate()
    if blocked['status'] == 'BLOCKED':
        return blocked
    # 실제 Job 생성·제한 설정은 호출자 책임. 이 adapter는 자기 것으로 확인된 Job만 빌려 쓴다.
    # 별도 wrapper로도 외부 source 증거 없이 native 생성 후보에 진입하지 않는다.
    raise RuntimeError('검증된 caller source checkpoint 없는 직접 생성은 금지합니다.')


class NativeJobList:
    def __init__(self, job, budget, source_guard):
        deny_native()
        require(callable(source_guard), 'SOURCE_GUARD_REQUIRED')
        self.source_guard = source_guard
        source_guard()
        self.budget = budget
        budget.normal('NATIVE_BIND', 'before')
        # gate 이후에만 ctypes/Windows module/ABI에 접근하도록 둔다. 이번에는 import조차 하지 않는다.
        import ctypes as C
        import sysconfig
        require(sysconfig.get_platform() == 'win-amd64', 'WINDOWS_AMD64_RUNTIME_REQUIRED')
        require(type(job) is int and 0 < job < 2**64-1, 'BORROWED_JOB_HANDLE_REQUIRED')
        self.C, self.job = C, job
        self.storage = self.jobs = self.startup = self.command = self.info = None
        self.initialized = False
        self.updated = False
        self.validated_request = None
        self.last_create = 'NOT_ATTEMPTED'
        DWORD, BOOL, HANDLE, SIZE_T = C.c_uint32, C.c_int32, C.c_void_p, C.c_size_t

        class StartupInfo(C.Structure):
            _fields_ = [('cb', DWORD), ('reserved', C.c_wchar_p), ('desktop', C.c_wchar_p), ('title', C.c_wchar_p)]
            _fields_ += [(key, DWORD) for key in ('x', 'y', 'xsize', 'ysize', 'xchars', 'ychars', 'fill', 'flags')]
            _fields_ += [('show', C.c_uint16), ('reserved_count', C.c_uint16), ('reserved_bytes', C.c_void_p),
                        ('stdin', HANDLE), ('stdout', HANDLE), ('stderr', HANDLE)]

        class StartupInfoEx(C.Structure):
            _fields_ = [('startup', StartupInfo), ('attributes', C.c_void_p)]

        class ProcessInfo(C.Structure):
            _fields_ = [('process', HANDLE), ('thread', HANDLE), ('pid', DWORD), ('tid', DWORD)]

        self.StartupInfoEx, self.ProcessInfo = StartupInfoEx, ProcessInfo
        self.abi = {'pointer': C.sizeof(HANDLE), 'size_t': C.sizeof(SIZE_T), 'wchar': C.sizeof(C.c_wchar),
                    'startup': C.sizeof(StartupInfo), 'startup_ex': C.sizeof(StartupInfoEx),
                    'attribute_offset': StartupInfoEx.attributes.offset, 'process_info': C.sizeof(ProcessInfo)}
        require(self.abi == EXPECTED_ABI, 'WINDOWS_X64_ABI_REQUIRED')
        # WINFUNCTYPE는 WINAPI/stdcall을 표현하며 Windows x64 호출 규약을 따른다.
        signatures = {
            'InitializeProcThreadAttributeList': (BOOL, [C.c_void_p, DWORD, DWORD, C.POINTER(SIZE_T)]),
            'UpdateProcThreadAttribute': (BOOL, [C.c_void_p, DWORD, SIZE_T, C.c_void_p, SIZE_T, C.c_void_p, C.POINTER(SIZE_T)]),
            'DeleteProcThreadAttributeList': (None, [C.c_void_p]),
            'CreateProcessW': (BOOL, [C.c_wchar_p, C.POINTER(C.c_wchar), C.c_void_p, C.c_void_p, BOOL, DWORD,
                                     C.c_void_p, C.c_wchar_p, C.POINTER(StartupInfoEx), C.POINTER(ProcessInfo)]),
            'IsProcessInJob': (BOOL, [HANDLE, HANDLE, C.POINTER(BOOL)]),
        }
        self.kernel = C.WinDLL('kernel32', use_last_error=True)
        self.functions = {name: C.WINFUNCTYPE(result, *args, use_last_error=True)((name, self.kernel))
                          for name, (result, args) in signatures.items()}
        budget.observe_normal('NATIVE_BIND', 'after')

    def invoke(self, name, *args):
        deny_native()
        require(name in self.functions, 'NATIVE_EXPORT_NOT_ALLOWED')
        if name == 'CreateProcessW':
            self.source_guard()
        def operation():
            self.C.set_last_error(0)
            if name == 'CreateProcessW':
                self.last_create = 'UNKNOWN_NATIVE_BOUNDARY'
            value = self.functions[name](*args)
            error = self.C.get_last_error()
            return value, error
        # 반환 후 budget 관측은 ownership 기록을 가리지 않는다. factory가 기록 후 post-check로 중단한다.
        return guarded_native(self.budget, name, operation, cleanup=name == 'DeleteProcThreadAttributeList')

    def precheck(self, request):
        deny_native()
        self.budget.normal('NATIVE_PRECHECK', 'before')
        import sys
        canonical = descriptor(request['image'], request['helper'], request['root'], request['runId'],
                               request['sourceCommit'], request['pythonSha256'], request['helperSha256'],
                               request['expectedBuild'], request['affinity'])
        require(request == canonical, 'DESCRIPTOR_MUTATED')
        require(sys.platform == 'win32' and sys.getwindowsversion().build == request['expectedBuild'], 'WINDOWS_BUILD_MISMATCH')
        # 기존 G1 read-only class9 조회로 정확 제한을 Create보다 앞서 재확인한다.
        from g1_empty_job import read_limits
        class QueryAdapter:
            def call(_, name, *args):
                # G1 helper가 요구하는 한 가지 Query만 허용한다. legacy usage/Assign는 없다.
                require(name == 'QueryInformationJobObject', 'ONLY_CLASS9_QUERY_ALLOWED')
                require(args[1] == 9, 'ONLY_CLASS9_QUERY_ALLOWED')
                return self.query_class9(*args)
        limits = read_limits(QueryAdapter(), self.job)
        require(not limits['queryFailure'] and limits['returnLengthBytes'] == limits['expectedBytes'], 'LIMIT_QUERY_UNCONFIRMED')
        require(limits['flags'] == request['limits']['flags'] == 0x2218 and limits['activeProcessLimit'] == 1
                and limits['jobMemoryLimitBytes'] == 512*1024**2 and limits['peakJobCommitBytes'] <= 512*1024**2
                and limits['affinityMask'] == request['affinity'], 'JOB_LIMITS_MISMATCH')
        require(request['flags'] == CREATE_FLAGS and request['inheritHandles'] is False
                and request['jobHandleCount'] == 1 and request['attribute'] == JOB_LIST_ATTRIBUTE
                and request['startupCb'] == 112, 'REQUEST_MISMATCH')
        self.validated_request = canonical
        self.budget.observe_normal('NATIVE_PRECHECK', 'after')
        return self.abi

    def query_class9(self, *args):
        deny_native()
        C = self.C
        function = C.WINFUNCTYPE(C.c_int32, C.c_void_p, C.c_int32, C.c_void_p, C.c_uint32,
                                C.POINTER(C.c_uint32), use_last_error=True)(('QueryInformationJobObject', self.kernel))
        def operation():
            C.set_last_error(0)
            value = function(*args)
            error = C.get_last_error()
            return value, error
        value, error = guarded_native(self.budget, 'QueryInformationJobObject_CLASS9', operation)
        if not value:
            raise C.WinError(error)
        return value

    def size_query(self):
        C = self.C
        size = C.c_size_t(0)
        value, error = self.invoke('InitializeProcThreadAttributeList', None, 1, 0, C.byref(size))
        return {'ok': bool(value), 'error': error, 'bytes': size.value}

    def allocate(self, size):
        deny_native()
        C = self.C
        # 8바이트 정렬 backing storage와 Job HANDLE 배열을 Delete 반환까지 강하게 보유한다.
        self.storage = (C.c_uint64*((size+7)//8))()
        self.jobs = (C.c_void_p*1)(self.job)
        require(C.addressof(self.storage)%8 == 0 and C.addressof(self.jobs)%8 == 0, 'STORAGE_ALIGNMENT')
        return True

    def initialize(self, size):
        C = self.C
        require(not self.initialized and self.storage is not None, 'ATTRIBUTE_INITIALIZATION_STATE')
        length = C.c_size_t(size)
        value, error = self.invoke('InitializeProcThreadAttributeList', C.byref(self.storage), 1, 0, C.byref(length))
        if value:
            self.initialized = True
        return {'ok': bool(value), 'error': None if value else error, 'bytes': length.value}

    def update(self):
        C = self.C
        require(self.initialized and not self.updated, 'ATTRIBUTE_UPDATE_STATE')
        value, error = self.invoke('UpdateProcThreadAttribute', C.byref(self.storage), 0, JOB_LIST_ATTRIBUTE,
                                   C.byref(self.jobs), C.sizeof(self.jobs), None, None)
        self.updated = bool(value)
        return {'ok': bool(value), 'error': None if value else error}

    def create(self, request):
        C = self.C
        require(self.initialized and self.updated and request == self.validated_request
                and self.last_create == 'NOT_ATTEMPTED', 'CREATE_STATE_OR_RETRY_DENIED')
        self.startup = self.StartupInfoEx()
        self.startup.startup.cb = C.sizeof(self.startup)
        self.startup.attributes = C.addressof(self.storage)
        self.command = C.create_unicode_buffer(request['command'])
        self.info = self.ProcessInfo()
        value, error = self.invoke('CreateProcessW', request['image'], self.command, None, None, False, CREATE_FLAGS,
                                   None, request['root'], C.byref(self.startup), C.byref(self.info))
        self.last_create = 'SUCCESS_RETURN_OBSERVED' if value else 'RETURNED_FALSE'
        return {'ok': bool(value), 'error': None if value else error,
                'handlesComplete': bool(value and self.info.process and self.info.thread and self.info.pid and self.info.tid)}

    def membership(self):
        C = self.C
        member = C.c_int32()
        value, error = self.invoke('IsProcessInJob', self.info.process, self.job, C.byref(member))
        require(bool(value), 'MEMBERSHIP_API_FAILED')
        return bool(member.value)

    def delete(self):
        require(self.initialized, 'DELETE_WITHOUT_INITIALIZE_DENIED')
        self.invoke('DeleteProcThreadAttributeList', self.C.byref(self.storage))
        self.initialized = False
        self.updated = False

    def release_storage(self):
        deny_native()
        require(not self.initialized, 'ATTRIBUTE_STORAGE_STILL_LIVE')
        self.startup = self.command = self.jobs = self.storage = None
        # process/thread/Job handle은 이 메서드에서 닫지 않는다. caller가 같은 handle로 정리해야 한다.
