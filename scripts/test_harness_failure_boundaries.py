"""실제 프로세스·DB 없이 관리 기록 실패와 관측 실패 경계를 검증한다."""
from pathlib import Path
from types import SimpleNamespace
import json
import tempfile
import unittest
from unittest.mock import Mock, MagicMock, patch

import verify_attempt_adoption_race as race
import verify_blender_recovery_e2e as base
import verify_worker_restart_reuse as restart
from windows_e2e_scope import WindowsScope


class ExistingFailureReproductionTests(unittest.TestCase):
    def test_default_management_stays_in_current_checkout(self):
        checkout = Path(race.__file__).resolve().parents[1]
        self.assertEqual(checkout / 'data/issue128-race-management', race.MANAGEMENT)

    def test_management_write_failure_after_construction_still_closes_run(self):
        run = Mock()
        run.summary = {'faultInjectionCount': 0, 'restartCount': 0, 'scenarios': {}, 'cases': {}}
        run.phase = 'SETUP'
        arguments = ['verify_attempt_adoption_race.py', '--root', 'unused-test-root',
                     '--java', 'unused-java', '--blender', 'unused-blender', '--execute-approved']
        with patch.object(race, 'AdoptionRaceRun', return_value=run), \
             patch.object(race, 'prepare_management', return_value=Path('unused-management'), create=True), \
             patch.object(race, 'record_management', side_effect=OSError('관리 기록 쓰기 실패')), \
             patch('sys.argv', arguments):
            with self.assertRaises(BaseException): race.main()
        run.close.assert_called_once()
        run.run.assert_not_called()


class ManagementBoundaryTests(unittest.TestCase):
    def args(self, checkout):
        return SimpleNamespace(root=checkout / 'data/issue128/unit-run', management_file=None,
            budget_seconds=300, java='unused-java', blender='unused-blender')

    def fake_run(self):
        return SimpleNamespace(summary={'faultInjectionCount': 0, 'restartCount': 0, 'scenarios': {}, 'cases': {}},
            phase='SETUP', run=Mock(), close=Mock())

    def test_main_checkout_and_nested_worktree_each_use_own_data(self):
        with tempfile.TemporaryDirectory() as directory:
            main = Path(directory) / 'render-grid'
            for checkout in (main, main / 'data/worktrees/issue128-race'):
                with self.subTest(checkout=checkout), patch.object(race, 'REPOSITORY', checkout):
                    path = race.resolve_management_file()
                    self.assertEqual(checkout / 'data/issue128-race-management/status.json', path)
                    race.prepare_management(path)
                    race.record_management(path=path, checked=True)
                    self.assertTrue(race.read_management(path)['checked'])

    def test_outside_or_symlink_management_is_rejected_without_mutation(self):
        with tempfile.TemporaryDirectory() as directory:
            checkout = Path(directory) / 'checkout'
            outside = Path(directory) / 'existing.json'; outside.write_text('원본', encoding='utf-8')
            with patch.object(race, 'REPOSITORY', checkout):
                with self.assertRaises(base.GateBlocked): race.resolve_management_file(requested=outside)
                with patch.object(Path, 'is_symlink', return_value=True):
                    with self.assertRaises(base.GateBlocked): race.resolve_management_file()
            self.assertEqual('원본', outside.read_text(encoding='utf-8'))
            self.assertFalse(checkout.exists())

    def test_unowned_existing_json_is_preserved(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(race, 'REPOSITORY', Path(directory)):
            path = race.resolve_management_file(); path.parent.mkdir(parents=True)
            path.write_text('{"original":true}', encoding='utf-8'); before = path.read_bytes()
            with self.assertRaises(base.GateBlocked): race.prepare_management(path)
            self.assertEqual(before, path.read_bytes())

    def test_existing_active_run_prevents_resource_creation(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(race, 'REPOSITORY', Path(directory)):
            path = race.prepare_management(race.resolve_management_file())
            race.record_management(path=path, activeRun='existing-run')
            with patch.object(race, 'AdoptionRaceRun') as factory:
                with self.assertRaises(base.GateBlocked): race.execute(self.args(Path(directory)))
            factory.assert_not_called()

    def test_read_error_is_detected_before_resources_are_created(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(race, 'REPOSITORY', Path(directory)):
            race.prepare_management(race.resolve_management_file())
            with patch.object(race, 'AdoptionRaceRun') as factory, \
                 patch.object(Path, 'read_text', side_effect=PermissionError('관리 읽기 실패')):
                with self.assertRaises(PermissionError): race.execute(self.args(Path(directory)))
            factory.assert_not_called()

    def test_preflight_write_error_preserves_old_record_and_creates_no_resources(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(race, 'REPOSITORY', Path(directory)):
            path = race.prepare_management(race.resolve_management_file()); before = path.read_bytes()
            with patch.object(race, 'AdoptionRaceRun') as factory, \
                 patch.object(race.os, 'replace', side_effect=PermissionError('관리 교체 실패')):
                with self.assertRaises(PermissionError): race.execute(self.args(Path(directory)))
            factory.assert_not_called()
            self.assertEqual(before, path.read_bytes()); self.assertEqual([], list(path.parent.glob('status-*.tmp')))

    def test_post_creation_write_failure_releases_thread_job_and_proxy_doubles(self):
        with tempfile.TemporaryDirectory() as directory:
            checkout = Path(directory)
            monitor, images = Mock(), Mock()
            monitor.is_alive.return_value = images.is_alive.return_value = False
            scope, proxy = Mock(), Mock(); scope.usage.return_value = {}; proxy.snapshot.return_value = []
            original_record = race.record_management
            def write_or_fail(**values):
                if values.get('status') == 'actual-running': raise PermissionError('생성 후 관리 쓰기 실패')
                return original_record(**values)
            with patch.object(race, 'REPOSITORY', checkout), patch.object(base, 'REPOSITORY', checkout), \
                 patch.object(base, 'free_port', return_value=19128), \
                 patch.object(base, 'WindowsScope', return_value=scope), \
                 patch.object(base.threading, 'Thread', side_effect=[monitor, images]), \
                 patch.object(restart, 'WorkerProxy', return_value=proxy), \
                 patch.object(race, 'record_management', side_effect=write_or_fail), \
                 patch.object(race.subprocess, 'run', side_effect=AssertionError('실제 프로세스 금지')):
                with self.assertRaises(PermissionError): race.execute(self.args(checkout))
            scope.close.assert_called_once(); proxy.close.assert_called_once()
            monitor.join.assert_called_once(); images.join.assert_called_once()

    def test_execution_cleanup_and_final_management_errors_are_all_preserved(self):
        run = self.fake_run()
        run.run.side_effect = ValueError('실행 실패'); run.close.side_effect = RuntimeError('정리 실패')
        with patch.object(race, 'prepare_management', return_value=Path('unused')), \
             patch.object(race, 'AdoptionRaceRun', return_value=run), \
             patch.object(race, 'record_management', side_effect=[None, PermissionError('최종 기록 실패')]):
            with self.assertRaises(ExceptionGroup) as captured: race.execute(self.args(Path('.')))
        self.assertEqual([ValueError, RuntimeError, PermissionError], [type(item) for item in captured.exception.exceptions])
        run.close.assert_called_once()

    def test_final_management_failure_occurs_after_cleanup(self):
        order = []; run = self.fake_run(); run.close.side_effect = lambda: order.append('closed')
        def record(**values):
            if values['status'] == 'actual-finished-needs-report':
                self.assertEqual(['closed'], order); raise PermissionError('최종 기록 실패')
        with patch.object(race, 'prepare_management', return_value=Path('unused')), \
             patch.object(race, 'AdoptionRaceRun', return_value=run), patch.object(race, 'record_management', side_effect=record):
            with self.assertRaises(PermissionError): race.execute(self.args(Path('.')))
        run.close.assert_called_once()

    def test_read_failure_after_construction_still_closes_run(self):
        run = self.fake_run()
        with patch.object(race, 'prepare_management', return_value=race.resolve_management_file()), \
             patch.object(race, 'AdoptionRaceRun', return_value=run), \
             patch.object(race, 'read_management', side_effect=PermissionError('생성 후 관리 읽기 실패')):
            with self.assertRaises(ExceptionGroup) as captured: race.execute(self.args(Path('.')))
        self.assertTrue(all(isinstance(error, PermissionError) for error in captured.exception.exceptions))
        run.close.assert_called_once(); run.run.assert_not_called()


def denied():
    failure = OSError('비공개 예외 본문과 경로 C:/private/secret')
    failure.winerror = 5
    return failure


class ObservationDiagnosticTests(unittest.TestCase):
    def test_each_inspection_api_preserves_minimal_context_and_closes_open_handle(self):
        for api, stage in (('OpenProcess', 'open_process'), ('GetProcessTimes', 'process_times'),
                           ('QueryFullProcessImageNameW', 'image_name'), ('GetProcessAffinityMask', 'affinity')):
            with self.subTest(api=api):
                scope = WindowsScope.__new__(WindowsScope); scope.kernel = Mock()
                scope.kernel.OpenProcess.return_value = 123
                for name in ('GetProcessTimes', 'QueryFullProcessImageNameW', 'GetProcessAffinityMask'):
                    getattr(scope.kernel, name).return_value = 1
                getattr(scope.kernel, api).return_value = 0
                failure = denied()
                def check(result):
                    if not result: raise failure
                scope.check = check
                with self.assertRaises(OSError) as captured: scope.inspect_pid(41)
                self.assertIs(failure, captured.exception)
                self.assertEqual({'pid': 41, 'api': api, 'stage': stage, 'win32Code': 5, 'failureType': 'OSError'},
                                 restart.observation_diagnostic(failure))
                if api == 'OpenProcess': scope.kernel.CloseHandle.assert_not_called()
                else: scope.kernel.CloseHandle.assert_called_once()

    def test_job_members_failure_records_api_without_inventing_pid(self):
        scope = WindowsScope.__new__(WindowsScope); scope.job = 123; scope.kernel = Mock()
        scope.kernel.QueryInformationJobObject.return_value = 0; scope.check = Mock(side_effect=denied())
        with self.assertRaises(OSError) as captured: scope.members()
        detail = restart.observation_diagnostic(captured.exception)
        self.assertIsNone(detail['pid']); self.assertEqual('QueryInformationJobObject', detail['api'])
        self.assertEqual('job_members', detail['stage']); self.assertEqual(5, detail['win32Code'])

    def observer(self, failure):
        run = restart.RestartRun.__new__(restart.RestartRun)
        run.stop_images = Mock(); run.stop_images.wait.return_value = False
        run.scope = Mock(); run.scope.members.return_value = [41]; run.scope.inspect_pid.side_effect = failure
        run.started = 0; run.summary = {'scenarios': {'existing': 'BLOCKED'}}; run.abort = None; run.event = Mock()
        return run

    def test_access_denied_remains_fail_closed_and_does_not_record_private_text(self):
        failure = denied(); failure.observation_pid = 41; failure.observation_api = 'OpenProcess'; failure.observation_stage = 'open_process'
        run = self.observer(failure); run.observe_images()
        self.assertIsNotNone(run.abort); self.assertEqual(5, run.summary['imageObservationFailure']['win32Code'])
        with self.assertRaises(base.GateBlocked) as captured: run.guard()
        self.assertIs(failure, captured.exception.__cause__)
        text = json.dumps(run.summary) + run.abort
        self.assertNotIn('private', text); self.assertNotIn('secret', text)
        self.assertEqual('BLOCKED', run.summary['scenarios']['existing'])
        run.event.assert_called_once()

    def test_diagnostic_recording_failure_also_preserves_original_observation_error(self):
        failure = denied(); run = self.observer(failure); run.event.side_effect = OSError('진단 기록 실패')
        run.observe_images()
        with self.assertRaises(base.GateBlocked) as captured: run.guard()
        self.assertIsInstance(captured.exception.__cause__, ExceptionGroup)
        self.assertIs(failure, captured.exception.__cause__.exceptions[0])

    def test_untrusted_context_is_filtered_and_missing_process_codes_keep_existing_handling(self):
        failure = denied(); failure.observation_api = 'secret'; failure.observation_stage = 'C:/private'
        self.assertEqual('unknown', restart.observation_diagnostic(failure)['api'])
        self.assertEqual('unknown', restart.observation_diagnostic(failure)['stage'])
        for code in (87, 1168):
            absent = denied(); absent.winerror = code
            run = self.observer(absent); run.stop_images.wait.side_effect = [False, True]
            run.image_lock = MagicMock(); run.image_samples = []
            run.observe_images(); self.assertIsNone(run.abort); run.event.assert_not_called()


if __name__ == '__main__': unittest.main()
