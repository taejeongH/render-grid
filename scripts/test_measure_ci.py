"""실제 측정 없이 CI의 버전 연결, 정리, 실패 자료 보존과 공통 계약을 검증한다."""

import argparse
import copy
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import MagicMock, patch

import measure_ci as ci
import measure_local as common


class CiMeasurementTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.profile = common.read(ci.PROFILE)

    def tearDown(self):
        self.temporary.cleanup()

    def test_plan_alternates_and_rejects_shell_or_branch_input(self):
        sequence = ci.plan('a' * 40, 'b' * 40)
        self.assertEqual(['A', 'B', 'A', 'B'], [row['variant'] for row in sequence])
        self.assertEqual(['a' * 40, 'b' * 40] * 2, [row['sha'] for row in sequence])
        self.assertEqual(4, len(ci.plan('a' * 40, 'a' * 40)))
        for value in ('main', '--help', 'a' * 39, 'a' * 40 + ';echo secret'):
            with self.assertRaises(ValueError):
                ci.plan(value, 'b' * 40)

    def test_override_applies_all_quotas_and_prebuilt_images(self):
        result = ci.compose_override(self.profile, 'fixture')
        for service in common.SERVICES:
            actual = result['services'][service]
            expected = self.profile['resources'][service]
            self.assertEqual(expected['cpus'], actual['cpus'])
            self.assertEqual(expected['memory_gib'] * common.GIB, actual['mem_limit'])
            self.assertEqual(actual['mem_limit'], actual['memswap_limit'])
        self.assertEqual('fixture-worker', result['services']['worker-2']['image'])

    def test_ci_removes_only_own_compose_resources_even_after_common_failure(self):
        pilot = ci.CiPilot(self.root, [], self.profile, 'image', self.root / 'shared')
        pilot.mutated = True
        (self.root / '.env').write_text('secret')
        with patch.object(common.Pilot, 'cleanup') as cleanup, patch.object(common, 'command', return_value='') as command:
            pilot.cleanup()
        cleanup.assert_called_once()
        calls = [call.args for call in command.call_args_list]
        self.assertIn('down', calls[0])
        self.assertIn('--volumes', calls[0])
        self.assertEqual(3, len(calls))
        self.assertTrue(all(pilot.project in ' '.join(call) for call in calls))
        self.assertFalse((self.root / '.env').exists())
        self.assertTrue(common.read(self.root / 'cleanup-ci.json')['volumes_deleted'])

    def test_cleanup_failure_is_recorded_and_second_verification_still_runs(self):
        pilot = ci.CiPilot(self.root, [], self.profile, 'image', self.root / 'shared')
        pilot.mutated = True
        with patch.object(common.Pilot, 'cleanup'), patch.object(common, 'command', side_effect=[OSError('정리 실패'), '', '']):
            pilot.cleanup()
        result = common.read(self.root / 'cleanup-ci.json')
        self.assertFalse(result['volumes_deleted'])
        self.assertEqual('down_volumes', result['errors'][0]['action'])

    def test_fallback_cleanup_uses_recorded_project_and_rejects_development(self):
        directory = self.root / '01-A'
        directory.mkdir()
        project = 'rendergrid-measure86-20261105000000-ab12'
        common.write(directory / 'session.json', {'project': project})
        with patch.object(common, 'command', side_effect=[
                'container-id', '', '', 'volume-id', '', '', 'network-id', '', '']) as command:
            ci.cleanup(self.root)
        for call in command.call_args_list:
            if '--filter' in call.args:
                self.assertIn('label=com.docker.compose.project=' + project, call.args)
        common.write(directory / 'session.json', {'project': 'render-grid'})
        with patch.object(common, 'command') as command:
            with self.assertRaises(ValueError):
                ci.cleanup(self.root)
        command.assert_not_called()

    def test_shared_input_is_uploaded_without_regenerating_blender_file(self):
        shared = self.root / 'shared'
        shared.mkdir()
        fixture = shared / 'fixture'
        fixture.mkdir()
        settings = {'threads_mode': 'FIXED', 'threads': 1, 'samples': 64,
            'frames': [1, 2], 'resolution': [64, 64], 'adaptive': False, 'denoising': False}
        common.write(fixture / 'settings.json', settings)
        (shared / 'input.zip').write_bytes(b'zip bytes')
        directory = self.root / 'session'
        directory.mkdir()
        pilot = ci.CiPilot(directory, [], self.profile, 'image', shared)
        with patch.object(pilot, 'invoke') as invoke, patch.object(pilot, 'request', side_effect=[{'id': 1}, {}]):
            pilot.fixture()
        invoke.assert_not_called()
        self.assertEqual(common.digest(shared / 'input.zip'), common.read(directory / 'input.json')['sha256'])

    def test_failed_preflight_is_packaged_without_secrets(self):
        (self.root / '.env').write_text('secret')
        (self.root / 'build-error.txt').write_text('빌드 실패', encoding='utf-8')
        ci.package(self.root)
        with tarfile.open(self.root / 'raw.tar.gz') as archive:
            self.assertIn('build-error.txt', archive.getnames())
            self.assertIn('summary.json', archive.getnames())
            self.assertNotIn('.env', archive.getnames())
        self.assertEqual(3, common.read(self.root / 'archive.json')['retention_days'])
        self.assertTrue((self.root / 'job-seconds.svg').exists())

    def test_aggregate_budget_includes_every_version_and_compressed_copy(self):
        for value in ('A', 'B'):
            directory = self.root / value
            directory.mkdir()
            (directory / 'raw').write_bytes(b'1234')
        profile = copy.deepcopy(self.profile)
        profile['limits']['raw_bytes'] = 8
        with self.assertRaisesRegex(ValueError, '전체 CI'):
            ci.validate_budget(self.root, profile)

    def test_actual_sampling_intervals_not_requested_frequency(self):
        rows = [{'kind': 'containers', 'after': f'2026-11-05T00:00:{second:02}+00:00', 'raw': []}
                for second in (0, 5, 12)]
        (self.root / 'resources.jsonl').write_text('\n'.join(json.dumps(row) for row in rows))
        self.assertEqual([5, 7], ci.sampling_summary(self.root)['values'])

    def test_summary_uses_ci_quota_and_two_frame_profile(self):
        directory = self.root / 'runs' / '01-normal'
        directory.mkdir(parents=True)
        common.write(directory / 'result.json', {'index': 1, 'condition': 'normal', 'outcome': 'completed',
            'observation_start': '2026-11-05T00:00:00+00:00', 'observation_end': '2026-11-05T00:00:10+00:00'})
        with patch.object(common, 'resource_summary', return_value={'errors': []}) as resources:
            common.summarize(self.root, self.profile)
        self.assertEqual(self.profile, resources.call_args.args[3])
        pilot = ci.CiPilot(self.root, [], self.profile, 'image', self.root / 'shared')
        pilot.verify_outputs({'task': [{'id': index, 'frame_number': index, 'status': 'FAILED', 'retry_count': 0,
                                      'current_attempt_id': None} for index in (1, 2)], 'task_attempt': [], 'render_output': []}, self.root)

    def test_missing_cost_confirmation_stops_before_docker(self):
        profile = copy.deepcopy(self.profile)
        profile['status'] = 'approved'
        path = self.root / 'profile.json'
        common.write(path, profile)
        args = argparse.Namespace(root=self.root / 'result', cost_checked=False)
        with patch.object(ci, 'PROFILE', path), patch.object(common, 'discover_storage') as discover:
            with self.assertRaisesRegex(ValueError, '지출'):
                ci.run(args)
        discover.assert_not_called()
        self.assertTrue((args.root / 'error.txt').exists())
        self.assertTrue((args.root / 'summary.json').exists())

    def test_orchestrator_alternates_and_stops_after_first_failure(self):
        profile = copy.deepcopy(self.profile)
        profile['status'] = 'approved'
        path = self.root / 'profile.json'
        common.write(path, profile)
        for fail in (False, True):
            root = self.root / str(fail)
            root.mkdir()
            common.write(root / 'builds.json', {key: {'sha': sha * 40, 'images': {}}
                         for key, sha in (('A', 'a'), ('B', 'b'))})
            pilot = MagicMock()
            pilot.project = 'fixture'
            pilot.cleanup_errors = []
            if fail:
                pilot.run_one.side_effect = RuntimeError('실패')
            args = argparse.Namespace(root=root, base_sha='a' * 40, candidate_sha='b' * 40, cost_checked=True)
            with patch.object(ci, 'PROFILE', path), patch.object(common, 'environment_snapshot', return_value={}), \
                    patch.object(common, 'discover_storage', return_value=[]), patch.object(ci, 'CiPilot', return_value=pilot) as factory:
                if fail:
                    with self.assertRaisesRegex(RuntimeError, '실패'):
                        ci.run(args)
                else:
                    ci.run(args)
            self.assertEqual(1 if fail else 4, factory.call_count)
            self.assertEqual(1 if fail else 4, pilot.cleanup.call_count)
            summary = common.read(root / 'summary.json')
            self.assertEqual('failed' if fail else 'completed', summary['status'])
            if not fail:
                self.assertEqual(['rendergrid-ci-a', 'rendergrid-ci-b'] * 2,
                                 [call.args[3] for call in factory.call_args_list])
                self.assertEqual(8, pilot.run_one.call_count)

    def test_report_keeps_failed_and_incomplete_without_warmup_in_variation(self):
        records = [{'index': 1, 'variant': 'A', 'sha': 'a' * 40, 'status': 'failed', 'summary': {'runs': [
            {'condition': 'warmup', 'outcome': 'completed', 'job_seconds': 99},
            {'condition': 'normal', 'outcome': 'completed', 'job_seconds': 10}]}},
            {'index': 2, 'variant': 'B', 'sha': 'b' * 40, 'status': 'failed'}]
        ci.report(self.root, records)
        summary = common.read(self.root / 'summary.json')
        self.assertEqual([10], summary['variation_by_variant']['A']['values'])
        self.assertEqual(0, summary['variation_by_variant']['B']['n'])
        self.assertEqual('failed', summary['runs'][1]['status'])


if __name__ == '__main__':
    unittest.main()
