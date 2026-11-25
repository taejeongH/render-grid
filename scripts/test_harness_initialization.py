"""실제 WinAPI·하위 프로세스·소켓·DB 없이 부분 초기화 실패를 재현한다."""
from contextlib import ExitStack
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import socket

import verify_blender_recovery_e2e as base
import verify_worker_restart_reuse as restart
import verify_attempt_adoption_race as race
import windows_e2e_scope as windows


SCOPE_INITIALIZER = windows.WindowsScope.__init__


def leaves(error):
    if isinstance(error, BaseExceptionGroup):
        return [item for child in error.exceptions for item in leaves(child)]
    return [error]


class ConstructorLeakReproductionTests(unittest.TestCase):
    def environment(self):
        stack = ExitStack(); self.addCleanup(stack.close)
        directory = stack.enter_context(tempfile.TemporaryDirectory())
        checkout = Path(directory)
        scope = Mock(); scope.usage.return_value = {}
        monitor, images = Mock(), Mock()
        for thread in (monitor, images):
            thread.ident = 1; thread.is_alive.return_value = False
        proxy = Mock(); proxy.snapshot.return_value = []
        stack.enter_context(patch.object(base, 'REPOSITORY', checkout))
        stack.enter_context(patch.object(base, 'free_port', return_value=19128))
        stack.enter_context(patch.object(base, 'WindowsScope', return_value=scope))
        stack.enter_context(patch.object(base.threading, 'Thread', side_effect=[monitor, images]))
        stack.enter_context(patch.object(restart, 'WorkerProxy', return_value=proxy))
        args = SimpleNamespace(root=checkout / 'data/issue128/unit-run', budget_seconds=300)
        return args, scope, monitor, images, proxy

    def test_run_monitor_start_failure_closes_already_created_job(self):
        args, scope, monitor, images, proxy = self.environment()
        original = RuntimeError('monitor 시작 실패'); monitor.start.side_effect = original
        with self.assertRaises(RuntimeError) as captured: base.Run(args)
        self.assertIs(original, captured.exception)
        scope.close.assert_called_once()

    def test_restart_proxy_creation_failure_stops_existing_threads_and_job(self):
        args, scope, monitor, images, proxy = self.environment()
        original = RuntimeError('proxy 생성 실패')
        with patch.object(restart, 'WorkerProxy', side_effect=original):
            with self.assertRaises(RuntimeError) as captured: restart.RestartRun(args)
        self.assertIs(original, captured.exception)
        scope.close.assert_called_once(); monitor.join.assert_called_once(); images.join.assert_called_once()

    def test_adoption_followup_initialization_failure_closes_proxy_and_parent_resources(self):
        args, scope, monitor, images, proxy = self.environment()
        # 필수 필드 누락으로 부모 생성자 완료 뒤의 실패를 재현한다.
        with self.assertRaises(AttributeError): race.AdoptionRaceRun(args)
        proxy.close.assert_called_once(); scope.close.assert_called_once()
        monitor.join.assert_called_once(); images.join.assert_called_once()

    def test_failure_after_scope_creation_and_summary_write_closes_owned_resources(self):
        for stage in ('token', 'summary'):
            with self.subTest(stage=stage):
                args, scope, monitor, images, proxy = self.environment()
                original = OSError('생성 후 초기화 실패')
                target = patch.object(base.secrets, 'token_urlsafe', side_effect=original) if stage == 'token' else patch.object(base, 'write_json', side_effect=original)
                with target:
                    with self.assertRaises(OSError) as captured: base.Run(args)
                self.assertIs(original, captured.exception); scope.close.assert_called_once()
                monitor.start.assert_not_called()

    def test_monitor_creation_and_unstarted_start_failure_do_not_join_missing_thread(self):
        args, scope, monitor, images, proxy = self.environment()
        original = RuntimeError('monitor 생성 실패')
        with patch.object(base.threading, 'Thread', side_effect=original):
            with self.assertRaises(RuntimeError): base.Run(args)
        scope.close.assert_called_once()
        args, scope, monitor, images, proxy = self.environment()
        monitor.ident = None; monitor.start.side_effect = original
        with self.assertRaises(RuntimeError): base.Run(args)
        monitor.join.assert_not_called(); scope.close.assert_called_once()

    def test_image_creation_and_start_failure_release_monitor_and_job(self):
        for stage in ('creation', 'start'):
            with self.subTest(stage=stage):
                args, scope, monitor, images, proxy = self.environment()
                original = RuntimeError('이미지 스레드 초기화 실패')
                if stage == 'creation':
                    replacement = patch.object(base.threading, 'Thread', side_effect=[monitor, original])
                else:
                    images.ident = None; images.start.side_effect = original
                    replacement = patch.object(base.threading, 'Thread', side_effect=[monitor, images])
                with replacement:
                    with self.assertRaises(RuntimeError): restart.RestartRun(args)
                monitor.join.assert_called_once(); scope.close.assert_called_once(); proxy.close.assert_not_called()

    def test_restart_post_proxy_field_failure_closes_returned_proxy(self):
        args, scope, monitor, images, proxy = self.environment()
        original = RuntimeError('proxy 이후 요약 초기화 실패')
        class BrokenSummary(dict):
            def __setitem__(self, key, value):
                if key == 'scope': raise original
                return super().__setitem__(key, value)
        def create_proxy(owner):
            owner.summary = BrokenSummary(owner.summary)
            return proxy
        with patch.object(restart, 'WorkerProxy', side_effect=create_proxy):
            with self.assertRaises(RuntimeError) as captured: restart.RestartRun(args)
        self.assertIs(original, captured.exception)
        proxy.close.assert_called_once(); images.join.assert_called_once(); monitor.join.assert_called_once(); scope.close.assert_called_once()

    def test_each_adoption_followup_field_failure_closes_all_parent_resources(self):
        for field in ('management_file', 'active_names', 'generations'):
            with self.subTest(field=field):
                args, scope, monitor, images, proxy = self.environment(); args.management_file = Path('unused')
                original = RuntimeError('서브클래스 필드 초기화 실패')
                class BrokenAdoption(race.AdoptionRaceRun):
                    def __setattr__(self, key, value):
                        if key == field: raise original
                        return super().__setattr__(key, value)
                with self.assertRaises(RuntimeError) as captured: BrokenAdoption(args)
                self.assertIs(original, captured.exception)
                proxy.close.assert_called_once(); scope.close.assert_called_once()
                monitor.join.assert_called_once(); images.join.assert_called_once()

    def test_original_and_all_cleanup_failures_are_preserved_and_remaining_resources_attempted(self):
        args, scope, monitor, images, proxy = self.environment()
        original, thread_error, scope_error = RuntimeError('시작 실패'), OSError('스레드 정리 실패'), OSError('Job 정리 실패')
        monitor.start.side_effect = original; monitor.join.side_effect = thread_error; scope.close.side_effect = scope_error
        with self.assertRaises(ExceptionGroup) as captured: base.Run(args)
        self.assertEqual([original, thread_error, scope_error], leaves(captured.exception))
        scope.close.assert_called_once()

    def test_owned_log_handles_are_all_attempted_without_reading_partial_close_fields(self):
        args, scope, monitor, images, proxy = self.environment()
        first, second = Mock(), Mock(); first_error, second_error = OSError('로그1 정리 실패'), OSError('로그2 정리 실패')
        first.close.side_effect = first_error; second.close.side_effect = second_error
        original = RuntimeError('Job 이후 생성 실패')
        class WithLogs(base.Run):
            def __setattr__(self, key, value):
                super().__setattr__(key, value)
                if key == 'scope': self.handles.extend([first, second])
        with patch.object(base.secrets, 'token_urlsafe', side_effect=original):
            with self.assertRaises(ExceptionGroup) as captured: WithLogs(args)
        self.assertEqual([original, second_error, first_error], leaves(captured.exception))
        scope.close.assert_called_once(); first.close.assert_called_once(); second.close.assert_called_once()

    def test_successful_construction_keeps_existing_normal_close_contract(self):
        args, scope, monitor, images, proxy = self.environment(); args.management_file = Path('unused')
        run = race.AdoptionRaceRun(args)
        scope.close.assert_not_called(); proxy.close.assert_not_called()
        monitor.join.assert_not_called(); images.join.assert_not_called()
        run.close()
        scope.close.assert_called_once(); proxy.close.assert_called_once()
        monitor.join.assert_called_once(); images.join.assert_called_once()


class ProxyAndNativeHandleInitializationTests(unittest.TestCase):
    def proxy_environment(self):
        stack = ExitStack(); self.addCleanup(stack.close)
        channel, thread = Mock(), Mock()
        channel.getsockname.return_value = ('127.0.0.1', 19128)
        thread.ident = 1; thread.is_alive.return_value = False
        stack.enter_context(patch.object(socket, 'socket', return_value=channel))
        stack.enter_context(patch.object(socket, 'getfqdn', return_value='localhost'))
        stack.enter_context(patch.object(restart.threading, 'Thread', return_value=thread))
        return channel, thread, SimpleNamespace()

    def test_proxy_bind_and_listen_failure_close_created_socket(self):
        for operation in ('bind', 'listen'):
            with self.subTest(operation=operation):
                channel, thread, owner = self.proxy_environment(); original = OSError('소켓 준비 실패')
                getattr(channel, operation).side_effect = original
                with self.assertRaises(OSError) as captured: restart.WorkerProxy(owner)
                self.assertIs(original, captured.exception); channel.close.assert_called_once(); thread.start.assert_not_called()

    def test_proxy_thread_creation_and_unstarted_start_failure_close_socket(self):
        channel, thread, owner = self.proxy_environment(); original = RuntimeError('proxy 스레드 생성 실패')
        with patch.object(restart.threading, 'Thread', side_effect=original):
            with self.assertRaises(RuntimeError): restart.WorkerProxy(owner)
        channel.close.assert_called_once()
        channel, thread, owner = self.proxy_environment(); thread.ident = None; thread.start.side_effect = original
        with self.assertRaises(RuntimeError): restart.WorkerProxy(owner)
        thread.join.assert_not_called(); channel.close.assert_called_once()

    def test_proxy_started_thread_failure_attempts_shutdown_join_and_socket_close(self):
        channel, thread, owner = self.proxy_environment(); original = RuntimeError('proxy 시작 직후 실패')
        thread.start.side_effect = original; thread.is_alive.side_effect = [True, False]
        with patch.object(restart.ThreadingHTTPServer, 'shutdown') as shutdown:
            with self.assertRaises(RuntimeError): restart.WorkerProxy(owner)
        shutdown.assert_called_once(); thread.join.assert_called_once(); channel.close.assert_called_once()

    def test_proxy_original_and_socket_cleanup_error_are_grouped(self):
        channel, thread, owner = self.proxy_environment(); original, cleanup = OSError('bind 실패'), OSError('소켓 정리 실패')
        channel.bind.side_effect = original; channel.close.side_effect = cleanup
        with self.assertRaises(ExceptionGroup) as captured: restart.WorkerProxy(owner)
        self.assertEqual([original, cleanup], leaves(captured.exception)); channel.close.assert_called_once()

    def native_environment(self):
        stack = ExitStack(); self.addCleanup(stack.close)
        kernel = Mock(); kernel.CreateJobObjectW.return_value = 73
        kernel.SetInformationJobObject.return_value = 1; kernel.CloseHandle.return_value = 1
        def affinity(handle, mask, system):
            mask._obj.value = 15; system._obj.value = 15; return 1
        kernel.GetProcessAffinityMask.side_effect = affinity
        stack.enter_context(patch.object(windows.C, 'WinDLL', return_value=kernel))
        return kernel

    def test_native_job_configuration_failure_closes_created_handle_and_preserves_cleanup_error(self):
        kernel = self.native_environment(); original, cleanup = OSError('Job 설정 실패'), OSError('Job 핸들 정리 실패')
        kernel.SetInformationJobObject.return_value = 0; kernel.CloseHandle.return_value = 0
        scope = windows.WindowsScope.__new__(windows.WindowsScope)
        with patch.object(windows.WindowsScope, 'check', side_effect=[None, original, cleanup]):
            with self.assertRaises(ExceptionGroup) as captured: SCOPE_INITIALIZER(scope)
        self.assertEqual([original, cleanup], leaves(captured.exception)); self.assertIsNone(scope.job)
        kernel.CloseHandle.assert_called_once_with(73)

    def test_native_success_keeps_handle_until_existing_close(self):
        kernel = self.native_environment(); kernel.QueryInformationJobObject.return_value = 1
        kernel.TerminateJobObject.return_value = 1
        scope = windows.WindowsScope.__new__(windows.WindowsScope)
        with patch.object(windows.WindowsScope, 'check'):
            SCOPE_INITIALIZER(scope)
            kernel.CloseHandle.assert_not_called()
            scope.close()
        self.assertIsNone(scope.job); kernel.CloseHandle.assert_called_once_with(73)


if __name__ == '__main__': unittest.main()
