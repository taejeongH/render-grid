"""전용 검증에서 생성한 Windows 프로세스와 자식만 Job Object로 제한한다."""
import ctypes as C
from ctypes import wintypes as W
import os
from pathlib import Path
import subprocess
import time
from harness_initialization import initialization_safe, on_initialization_failure


class BasicLimits(C.Structure):
    _fields_ = [('process_time', C.c_int64), ('job_time', C.c_int64), ('flags', W.DWORD),
                ('min_ws', C.c_size_t), ('max_ws', C.c_size_t), ('active', W.DWORD),
                ('affinity', C.c_size_t), ('priority', W.DWORD), ('scheduling', W.DWORD)]


class IoCounters(C.Structure):
    _fields_ = [(name, C.c_uint64) for name in ('read_ops', 'write_ops', 'other_ops', 'read_bytes', 'write_bytes', 'other_bytes')]


class ExtendedLimits(C.Structure):
    _fields_ = [('basic', BasicLimits), ('io', IoCounters), ('process_memory', C.c_size_t),
                ('job_memory', C.c_size_t), ('peak_process', C.c_size_t), ('peak_job', C.c_size_t)]


class MemoryCounters(C.Structure):
    _fields_ = [('size', W.DWORD), ('faults', W.DWORD)] + [(name, C.c_size_t) for name in (
        'peak_working_set', 'working_set', 'peak_paged', 'paged', 'peak_nonpaged', 'nonpaged', 'pagefile', 'peak_pagefile', 'private')]


class WindowsScope:
    @initialization_safe
    def __init__(self):
        if os.name != 'nt': raise RuntimeError('이 검증의 프로세스 제한은 Windows에서만 지원합니다.')
        self.processes = []; self.observed = []
        self.kernel = C.WinDLL('kernel32', use_last_error=True)
        signatures = {
            'CreateJobObjectW': ([C.c_void_p, W.LPCWSTR], W.HANDLE),
            'CreateFileW': ([W.LPCWSTR, W.DWORD, W.DWORD, C.c_void_p, W.DWORD, W.DWORD, W.HANDLE], W.HANDLE),
            'ReadFile': ([W.HANDLE, C.c_void_p, W.DWORD, C.c_void_p, C.c_void_p], W.BOOL),
            'SetInformationJobObject': ([W.HANDLE, C.c_int, C.c_void_p, W.DWORD], W.BOOL),
            'QueryInformationJobObject': ([W.HANDLE, C.c_int, C.c_void_p, W.DWORD, C.c_void_p], W.BOOL),
            'AssignProcessToJobObject': ([W.HANDLE, W.HANDLE], W.BOOL),
            'SetProcessAffinityMask': ([W.HANDLE, C.c_size_t], W.BOOL),
            'GetProcessAffinityMask': ([W.HANDLE, C.c_void_p, C.c_void_p], W.BOOL),
            'GetCurrentProcess': ([], W.HANDLE),
            'GetProcessTimes': ([W.HANDLE, C.c_void_p, C.c_void_p, C.c_void_p, C.c_void_p], W.BOOL),
            'QueryFullProcessImageNameW': ([W.HANDLE, W.DWORD, W.LPWSTR, C.c_void_p], W.BOOL),
            'OpenProcess': ([W.DWORD, W.BOOL, W.DWORD], W.HANDLE),
            'TerminateJobObject': ([W.HANDLE, W.UINT], W.BOOL),
            'CloseHandle': ([W.HANDLE], W.BOOL),
            'GetExitCodeProcess': ([W.HANDLE, C.c_void_p], W.BOOL),
            'WaitForSingleObject': ([W.HANDLE, W.DWORD], W.DWORD),
            'K32GetProcessMemoryInfo': ([W.HANDLE, C.c_void_p, W.DWORD], W.BOOL),
        }
        for name, (args, result) in signatures.items():
            function = getattr(self.kernel, name); function.argtypes = args; function.restype = result
        mask, system = C.c_size_t(), C.c_size_t()
        self.check(self.kernel.GetProcessAffinityMask(self.kernel.GetCurrentProcess(), C.byref(mask), C.byref(system)))
        self.cores = [1 << index for index in range(C.sizeof(C.c_size_t) * 8) if mask.value & (1 << index)]
        if len(self.cores) < 4: raise RuntimeError('서버·Worker·DB 제한을 분리할 논리 CPU 4개가 필요합니다.')
        self.job = self.kernel.CreateJobObjectW(None, None)
        if not self.job: raise C.WinError(C.get_last_error())
        on_initialization_failure(self, self.close_initializing_job)
        limits = ExtendedLimits(); limits.basic.flags = 0x2000 | 0x200
        limits.job_memory = 3 * 1024 ** 3
        self.check(self.kernel.SetInformationJobObject(self.job, 9, C.byref(limits), C.sizeof(limits)))

    def close_initializing_job(self):
        # 프로세스를 넣기 전 생성 중인 Job 핸들만 닫는다. 없는 필드는 읽지 않는다.
        try: self.check(self.kernel.CloseHandle(self.job))
        finally: self.job = None

    @staticmethod
    def check(result):
        if not result: raise C.WinError(C.get_last_error())

    def check_observation(self, result, pid, api, stage):
        """원래 Win32 예외를 보존하면서 경로 없는 최소 관측 문맥만 붙인다."""
        try: self.check(result)
        except OSError as failure:
            failure.observation_pid = pid
            failure.observation_api = api
            failure.observation_stage = stage
            raise

    def identity(self, process):
        handle = W.HANDLE(int(process._handle))
        creation, exit_time, kernel, user = (C.c_uint64() for _ in range(4))
        self.check_observation(self.kernel.GetProcessTimes(handle, C.byref(creation), C.byref(exit_time), C.byref(kernel), C.byref(user)),
                               process.pid, 'GetProcessTimes', 'process_times')
        size = W.DWORD(32768); path = C.create_unicode_buffer(size.value)
        self.check_observation(self.kernel.QueryFullProcessImageNameW(handle, 0, path, C.byref(size)),
                               process.pid, 'QueryFullProcessImageNameW', 'image_name')
        return {'pid': process.pid, 'creationFileTime': creation.value, 'image': path.value}

    def open_shared(self, path):
        # 관측용 읽기가 Worker의 원자 교체·삭제를 방해하지 않도록 DELETE 공유도 허용한다.
        handle = self.kernel.CreateFileW(str(path), 0x80000000, 0x1 | 0x2 | 0x4, None, 3, 0x80, None)
        if handle == W.HANDLE(-1).value: raise C.WinError(C.get_last_error())
        return handle

    def read_shared(self, path, maximum=2 * 1024 * 1024):
        handle = self.open_shared(path)
        try:
            buffer = C.create_string_buffer(maximum + 1); count = W.DWORD()
            self.check(self.kernel.ReadFile(handle, buffer, len(buffer), C.byref(count), None))
            if count.value > maximum: raise RuntimeError('관측 파일이 읽기 상한을 초과했습니다.')
            return buffer.raw[:count.value]
        finally: self.kernel.CloseHandle(handle)

    def cpu_seconds(self, handle):
        creation, exit_time, kernel, user = (C.c_uint64() for _ in range(4))
        self.check(self.kernel.GetProcessTimes(handle, C.byref(creation), C.byref(exit_time), C.byref(kernel), C.byref(user)))
        return (kernel.value + user.value) / 10_000_000

    def inspect_pid(self, pid):
        handle = self.kernel.OpenProcess(0x1000, False, pid)
        self.check_observation(handle, pid, 'OpenProcess', 'open_process')
        try:
            class Reference:
                pass
            reference = Reference(); reference.pid = pid; reference._handle = int(handle)
            identity = self.identity(reference)
            mask, system = C.c_size_t(), C.c_size_t()
            self.check_observation(self.kernel.GetProcessAffinityMask(handle, C.byref(mask), C.byref(system)),
                                   pid, 'GetProcessAffinityMask', 'affinity')
            identity['cpuMask'] = mask.value
            return identity
        finally: self.kernel.CloseHandle(handle)

    def observe_pid(self, pid, expected):
        if pid not in self.members(): raise RuntimeError('관측 대상이 전용 Job에 없습니다.')
        handle = self.kernel.OpenProcess(0x100000 | 0x1000, False, pid)
        if not handle: raise C.WinError(C.get_last_error())
        try:
            class Reference:
                pass
            reference = Reference(); reference.pid = pid; reference._handle = int(handle)
            identity = self.identity(reference)
            if any(identity[key] != expected[key] for key in ('pid', 'creationFileTime', 'image')):
                raise RuntimeError('관측용 핸들을 여는 중 PID가 바뀌었습니다.')
            self.observed.append(handle); return handle
        except BaseException: self.kernel.CloseHandle(handle); raise

    def exited(self, handle):
        status = self.kernel.WaitForSingleObject(handle, 0)
        if status == 0xffffffff: raise C.WinError(C.get_last_error())
        return status == 0

    def spawn(self, args, env, log, core):
        # Java가 코드를 실행하기 전에 전용 Job 및 CPU에 넣는다. 실패 시 정지 상태인 본인 프로세스만 종료한다.
        process = subprocess.Popen(args, env=env, stdout=log, stderr=subprocess.STDOUT,
            creationflags=subprocess.CREATE_NO_WINDOW | 0x4, close_fds=True)
        self.processes.append(process)
        try:
            self.check(self.kernel.AssignProcessToJobObject(self.job, W.HANDLE(int(process._handle))))
            self.check(self.kernel.SetProcessAffinityMask(W.HANDLE(int(process._handle)), self.cores[core]))
            identity = self.identity(process)
            resume = C.WinDLL('ntdll').NtResumeProcess
            resume.argtypes = [W.HANDLE]; resume.restype = C.c_long
            status = resume(W.HANDLE(int(process._handle)))
            if status < 0: raise RuntimeError('정지된 검증 프로세스의 재개에 실패했습니다: ' + hex(status & 0xffffffff))
            return process, identity
        except BaseException:
            if process.poll() is None: process.kill(); process.wait(timeout=10)
            raise

    def members(self):
        buffer = C.create_string_buffer(65536)
        self.check_observation(self.kernel.QueryInformationJobObject(self.job, 3, buffer, len(buffer), None),
                               None, 'QueryInformationJobObject', 'job_members')
        assigned, returned = (W.DWORD * 2).from_buffer(buffer)
        if assigned > returned: raise RuntimeError('전용 Job 프로세스 목록을 전부 읽지 못했습니다.')
        return list((C.c_size_t * returned).from_buffer(buffer, 8))

    def usage(self):
        limits = ExtendedLimits()
        self.check(self.kernel.QueryInformationJobObject(self.job, 9, C.byref(limits), C.sizeof(limits), None))
        pids = self.members(); rss = 0
        for pid in pids:
            handle = self.kernel.OpenProcess(0x1000 | 0x10, False, pid)
            if not handle:
                if C.get_last_error() == 87: continue
                raise C.WinError(C.get_last_error())
            try:
                memory = MemoryCounters(); memory.size = C.sizeof(memory)
                if self.kernel.K32GetProcessMemoryInfo(handle, C.byref(memory), C.sizeof(memory)): rss += memory.working_set
                else:
                    code = W.DWORD()
                    self.check(self.kernel.GetExitCodeProcess(handle, C.byref(code)))
                    if code.value == 259: raise RuntimeError('실행 중인 전용 프로세스의 메모리를 읽지 못했습니다.')
            finally: self.kernel.CloseHandle(handle)
        return {'pids': pids, 'peakCommitBytes': limits.peak_job, 'workingSetBytes': rss}

    def kill_owned(self, process, expected, executable, marker, remaining_seconds=20, pre_kill=None):
        deadline = time.monotonic() + remaining_seconds
        if process not in self.processes or process.poll() is not None or process.pid not in self.members():
            raise RuntimeError('강제 종료 대상의 전용 Job 소속을 확인하지 못했습니다.')
        if self.identity(process) != expected or Path(expected['image']).resolve() != Path(executable).resolve():
            raise RuntimeError('강제 종료 대상의 PID·시작 시각·실행 파일이 원래 실행과 다릅니다.')
        command = subprocess.run(['powershell', '-NoProfile', '-Command',
            f'(Get-CimInstance Win32_Process -Filter "ProcessId = {process.pid}").CommandLine'],
            capture_output=True, text=True, timeout=max(.1, min(10, deadline - time.monotonic())), creationflags=subprocess.CREATE_NO_WINDOW, check=True).stdout
        if marker not in command: raise RuntimeError('강제 종료 대상 명령의 검증 경로를 확인하지 못했습니다.')
        if time.monotonic() >= deadline: raise TimeoutError("강제 종료 승인 확인 중 실행 예산이 소진됐습니다.")
        if pre_kill is not None: pre_kill()
        process.kill(); process.wait(timeout=max(.1, min(10, deadline - time.monotonic())))

    def close(self):
        if not self.job: return
        errors = []; deadline = getattr(self, "cleanup_deadline", time.monotonic() + 20)
        try:
            try: self.check(self.kernel.TerminateJobObject(self.job, 137))
            except Exception as failure: errors.append(failure)
            for process in self.processes:
                try: process.wait(timeout=max(.01, deadline - time.monotonic()))
                except Exception as failure: errors.append(failure)
            try:
                while self.members() and time.monotonic() < deadline: time.sleep(.1)
                if self.members(): errors.append(RuntimeError('전용 Job에 종료 미확인 자식이 남았습니다.'))
            except Exception as failure: errors.append(failure)
        finally:
            # 개별 종료 확인 실패가 있어도 마지막 핸들을 닫아 KILL_ON_JOB_CLOSE 계약을 수행한다.
            try: self.check(self.kernel.CloseHandle(self.job))
            except Exception as failure: errors.append(failure)
            self.job = None
            for handle in self.observed:
                try: self.check(self.kernel.CloseHandle(handle))
                except Exception as failure: errors.append(failure)
            self.observed.clear()
        if errors: raise ExceptionGroup('전용 Job 정리 중 오류가 발생했습니다.', errors)
