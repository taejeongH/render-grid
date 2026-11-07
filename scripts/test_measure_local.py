"""환경을 바꾸지 않고 측정 도구의 공간 차단·보존·분석 계약을 검증한다."""

import argparse
from collections import namedtuple
import copy
import errno
from datetime import datetime, timezone
import json
from pathlib import Path
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch

import measure_local as measurement


class MeasurementTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.profile = measurement.read(measurement.PROFILE)
        self.storage = self.root / 'docker.vhdx'
        self.storage.write_bytes(b'')

    def tearDown(self):
        self.temporary.cleanup()

    def usage(self, free):
        return namedtuple('Usage', 'total used free')(100 * measurement.GIB, 0, free)

    def test_port_check_rejects_live_listener_and_accepts_after_close(self):
        with socket.create_server(('127.0.0.1', 0)) as server:
            port = server.getsockname()[1]
            with self.assertRaises(OSError):
                measurement.check_ports([port])
        measurement.check_ports([port])

    @unittest.skipUnless(sys.platform.startswith('linux'), 'Linux TIME_WAIT 재현 검증')
    def test_port_check_accepts_time_wait_after_server_active_close(self):
        with socket.create_server(('127.0.0.1', 0)) as server:
            address = server.getsockname()
            with socket.create_connection(address, timeout=2) as client:
                connection, _ = server.accept()
                with connection:
                    connection.settimeout(2)
                    connection.shutdown(socket.SHUT_WR)
                    self.assertEqual(b'', client.recv(1))
                    client.shutdown(socket.SHUT_WR)
                    self.assertEqual(b'', connection.recv(1))
        # 기존 검사에서 충돌하던 연결 종료 상태를 먼저 확인해 거짓 통과를 막는다.
        with socket.socket() as probe:
            with self.assertRaises(OSError) as failure:
                probe.bind(address)
        self.assertEqual(errno.EADDRINUSE, failure.exception.errno)
        measurement.check_ports([address[1]])

    def test_docker_space_alone_blocks_even_when_result_drive_is_large(self):
        (self.root / 'result-drive').mkdir()
        with patch.object(measurement, 'existing_parent', return_value=self.root / 'result-drive'):
            report = measurement.capacity_report(self.root, [self.storage], 20 * measurement.GIB,
                disk_usage=lambda path: self.usage((100 if path.name == 'result-drive' else 8) * measurement.GIB))
        self.assertFalse(report['ok'])
        self.assertEqual([True, False], [row['ok'] for row in report['checks']])

    def test_free_space_boundary_and_unconfirmed_storage(self):
        for free, expected in ((20 * measurement.GIB, True), (20 * measurement.GIB - 1, False)):
            report = measurement.capacity_report(self.root, [self.storage], 20 * measurement.GIB,
                                                  disk_usage=lambda path: self.usage(free))
            self.assertEqual(expected, report['ok'])
        with self.assertRaisesRegex(ValueError, '저장 위치'):
            measurement.capacity_report(self.root, [], 1)

    def test_blocked_pilot_never_sets_up_or_creates_secrets(self):
        args = ['measure_local.py', 'pilot', '--root', str(self.root)]
        with patch.object(sys, 'argv', args), patch.object(measurement, 'discover_storage', return_value=[self.storage]), \
                patch.object(measurement, 'capacity_report', return_value={'ok': False}), \
                patch.object(measurement, 'containers', return_value=[]), patch.object(measurement.Pilot, 'setup') as setup:
            with self.assertRaises(SystemExit) as failure:
                measurement.main()
        self.assertEqual(2, failure.exception.code)
        setup.assert_not_called()
        self.assertFalse((self.root / '.env').exists())
        self.assertFalse((self.root / '.pilot-started').exists())
        self.assertEqual(1, len(list(self.root.glob('preflight-*.json'))))

    def test_space_is_rechecked_before_setup_mutates(self):
        pilot = measurement.Pilot(self.root, [self.storage], self.profile)
        with patch.object(measurement, 'capacity_report', return_value={'ok': False}), patch.object(pilot, 'invoke') as invoke:
            with self.assertRaisesRegex(ValueError, '최소값'):
                pilot.setup()
        invoke.assert_not_called()

    def test_prior_session_cannot_be_overwritten(self):
        (self.root / '.pilot-started').write_text('prior')
        with patch.object(sys, 'argv', ['tool', 'pilot', '--root', str(self.root)]), \
                patch.object(measurement, 'discover_storage') as discover:
            with self.assertRaisesRegex(ValueError, '기존 세션'):
                measurement.main()
        discover.assert_not_called()

    def test_only_labelled_running_trial_containers_are_paused(self):
        rows = [{'id': str(index), 'project': project, 'running': running} for index, (project, running) in enumerate([
            ('rendergrid-issue54', True), ('rendergrid-issue55', True), ('render-grid', True),
            ('other', True), ('rendergrid-issue17', False), (None, True), ('rendergrid-issue54-fake', True)])]
        self.assertEqual(['0', '1'], measurement.pause_targets(rows, self.profile['pause_projects']))

    def test_profile_does_not_allow_extra_jobs_or_lower_space_threshold(self):
        changed = copy.deepcopy(self.profile)
        changed['schedule'].append('normal')
        path = self.root / 'profile.json'
        measurement.write(path, changed)
        with self.assertRaisesRegex(ValueError, '승인된'):
            measurement.load_profile(path)
        changed = copy.deepcopy(self.profile)
        changed['limits']['min_free_bytes'] = 1
        measurement.write(path, changed)
        with self.assertRaises(ValueError):
            measurement.load_profile(path)

    def test_archive_excludes_secret_and_keeps_failed_evidence_and_hashes(self):
        (self.root / '.env').write_text('SECRET_DO_NOT_ARCHIVE')
        (self.root / 'failed.log').write_text('실패 원본', encoding='utf-8')
        measurement.archive(self.root)
        with tarfile.open(self.root / 'raw.tar.gz') as archive:
            self.assertNotIn('.env', archive.getnames())
            self.assertIn('failed.log', archive.getnames())
            manifest = json.load(archive.extractfile('manifest.json'))
        item = next(row for row in manifest if row['path'] == 'failed.log')
        self.assertEqual(measurement.digest(self.root / 'failed.log'), item['sha256'])
        self.assertEqual(measurement.digest(self.root / 'raw.tar.gz'), measurement.read(self.root / 'archive.json')['sha256'])
        with self.assertRaisesRegex(ValueError, '덮어쓰지'):
            measurement.archive(self.root)

    def test_zip_reproducibility_and_no_extra_files(self):
        for name in ('measurement.blend', 'texture.png', 'settings.json'):
            (self.root / name).write_bytes(name.encode())
        first, second = self.root / 'a.zip', self.root / 'b.zip'
        measurement.deterministic_zip(self.root, first)
        measurement.deterministic_zip(self.root, second)
        self.assertEqual(first.read_bytes(), second.read_bytes())

    def test_resource_quota_weighting_and_gaps_use_actual_observation(self):
        def row(second, percent):
            return {'kind': 'containers', 'after': f'2026-11-05T00:00:{second:02d}+00:00',
                    'raw': [{'Name': 'test-worker-1-1', 'CPUPerc': str(percent) + '%', 'MemUsage': '1GiB / 6GiB'}]}
        records = [row(0, 150), row(2, 300), row(4, 0), row(20, 0)]
        result = measurement.resource_summary(records, '2026-11-05T00:00:00+00:00', '2026-11-05T00:00:20+00:00', self.profile)
        worker = result['services']['worker-1']
        self.assertEqual(4, worker['covered_seconds'])
        self.assertEqual([16], worker['long_gaps_seconds'])
        self.assertEqual(75, worker['cpu_percent_of_quota'])
        self.assertEqual(0.2, worker['coverage'])
        self.assertEqual(measurement.GIB, worker['memory_bytes'])

    def test_resource_time_reversal_is_rejected(self):
        with self.assertRaisesRegex(ValueError, '역전'):
            measurement.resource_summary([], '2026-11-05T01:00:00+00:00', '2026-11-05T00:00:00+00:00', self.profile)

    def test_backoff_requires_observed_reservation(self):
        snapshot = {'task_attempt': [
            {'id': 1, 'task_id': 5, 'execution_round': 1, 'attempt_number': 1, 'status': 'EXPIRED',
             'lease_expires_at': '2026-11-05T00:00:00+00:00', 'finished_at': '2026-11-05T00:00:01+00:00'},
            {'id': 2, 'task_id': 5, 'execution_round': 1, 'attempt_number': 2, 'status': 'COMPLETED',
             'assigned_at': '2026-11-05T00:00:15+00:00'}]}
        missing = measurement.recovery_intervals(snapshot, [])[0]
        self.assertIsNone(missing['backoff_seconds'])
        sample = {'database': {'task': [{'current_attempt_id': 1, 'retry_available_at': '2026-11-05T00:00:12+00:00'}]}}
        result = measurement.recovery_intervals(snapshot, [sample])[0]
        self.assertEqual((11, 3), (result['backoff_seconds'], result['post_backoff_seconds']))

    def test_small_sample_variation_is_not_a_pass_threshold(self):
        result = measurement.variation([10, 11, 12])
        self.assertEqual(3, result['n'])
        self.assertAlmostEqual(2 / 11, result['range_over_median'])
        self.assertAlmostEqual(1 / 11, result['sample_stdev_over_mean'])
        self.assertIsNone(measurement.variation([0])['sample_stdev_over_mean'])

    def test_timeout_and_raw_budget_stop_future_work(self):
        pilot = measurement.Pilot(self.root, [self.storage], self.profile)
        pilot.deadline = time.monotonic() - 1
        with self.assertRaises(TimeoutError):
            pilot.check_budget()
        pilot.deadline = time.monotonic() + 10
        with patch.object(measurement, 'tree_bytes', return_value=6 * measurement.GIB):
            with self.assertRaisesRegex(ValueError, '자료 상한'):
                pilot.check_budget()

    def test_cleanup_continues_after_failure_and_reports_it(self):
        pilot = measurement.Pilot(self.root, [self.storage], self.profile)
        pilot.paused = ['first', 'second']
        rows = [{'id': name, 'running': True, 'project': 'rendergrid-issue54'} for name in pilot.paused]
        measurement.write(self.root / 'preserved-before.json', rows)
        with patch.object(measurement, 'command', side_effect=[OSError('복원 실패'), 'ok']) as command, \
                patch.object(measurement, 'containers', return_value=rows):
            pilot.cleanup()
        self.assertEqual(2, command.call_count)
        result = measurement.read(self.root / 'cleanup.json')
        self.assertFalse(result['restoration_verified'])
        self.assertEqual('restore_first', result['errors'][0]['action'])

    def test_unpaused_development_state_change_is_not_silently_accepted(self):
        pilot = measurement.Pilot(self.root, [self.storage], self.profile)
        before = [{'id': 'dev', 'project': 'render-grid', 'running': False}]
        measurement.write(self.root / 'preserved-before.json', before)
        with patch.object(measurement, 'containers', return_value=[{**before[0], 'running': True}]):
            pilot.cleanup()
        self.assertEqual('verify_restoration', pilot.cleanup_errors[0]['action'])

    def test_failed_and_incomplete_runs_remain_in_summary(self):
        for index, outcome in enumerate(('failed', 'incomplete')):
            directory = self.root / 'runs' / str(index)
            directory.mkdir(parents=True)
            measurement.write(directory / 'result.json', {'index': index, 'condition': 'normal', 'outcome': outcome})
        summary = measurement.summarize(self.root)
        self.assertEqual(['failed', 'incomplete'], [run['outcome'] for run in summary['runs']])
        self.assertEqual(0, summary['normal_variation']['n'])
        self.assertIsNone(summary['performance_pass_threshold'])

    def test_detection_uses_server_clock_uncertainty(self):
        measurement.write(self.root / 'unused.json', {})
        (self.root / 'server.log').write_text('server-1 | ' + json.dumps({'event': 'attempt_detection',
            'attempt_id': 1, 'result': 'recovered', 'observed_at': '2026-11-05T00:00:10+00:00'}))
        run = {'fault': {'before': '2026-11-05T00:00:00+00:00', 'after': '2026-11-05T00:00:01+00:00'},
               'clock_before': [{'service': 'server', 'before': '2026-11-05T00:00:00+00:00',
                                 'after': '2026-11-05T00:00:02+00:00', 'utc': '2026-11-05T00:00:01+00:00'}],
               'recovery': [{'attempt_id': 1}]}
        measurement.recovery_detection(self.root, run)
        self.assertEqual([8, 11], run['recovery'][0]['fault_to_detection_bounds_seconds'])

    def test_audit_rejects_duplicate_active_or_foreign_output(self):
        task = {'id': 1, 'current_attempt_id': 2, 'status': 'RUNNING', 'retry_count': 0}
        attempt = {'id': 2, 'task_id': 1, 'status': 'RUNNING'}
        snapshot = {'task': [task], 'task_attempt': [attempt], 'render_output': []}
        measurement.audit_snapshot(snapshot)
        snapshot['task_attempt'].append({**attempt, 'id': 3})
        with self.assertRaisesRegex(ValueError, '둘 이상'):
            measurement.audit_snapshot(snapshot)
        snapshot['task_attempt'] = [attempt]
        task['status'] = 'COMPLETED'
        snapshot['render_output'] = [{'task_id': 1, 'attempt_id': 4}]
        with self.assertRaisesRegex(ValueError, '소유권'):
            measurement.audit_snapshot(snapshot)

    def test_pilot_stops_after_first_failure_and_archives_in_finally(self):
        profile = copy.deepcopy(self.profile)
        profile['idle_seconds'] = 0
        with patch.object(sys, 'argv', ['tool', 'pilot', '--root', str(self.root)]), \
                patch.object(measurement, 'load_profile', return_value=profile), \
                patch.object(measurement, 'discover_storage', return_value=[self.storage]), \
                patch.object(measurement, 'capacity_report', return_value={'ok': True}), \
                patch.object(measurement, 'containers', return_value=[]), \
                patch.object(measurement, 'command', return_value=''), \
                patch.object(measurement.Pilot, 'setup'), patch.object(measurement.Pilot, 'fixture'), \
                patch.object(measurement.Pilot, 'collect'), \
                patch.object(measurement.Pilot, 'run_one', side_effect=RuntimeError('실패 표본 보존')) as run, \
                patch.object(measurement.Pilot, 'cleanup') as cleanup:
            with self.assertRaisesRegex(RuntimeError, '실패 표본'):
                measurement.main()
        run.assert_called_once_with(1, 'warmup')
        cleanup.assert_called_once()
        self.assertEqual('failed', measurement.read(self.root / 'session.json')['status'])
        self.assertTrue((self.root / 'raw.tar.gz').exists())
        self.assertTrue((self.root / 'session-error.txt').exists())

    def test_pilot_schedule_is_exactly_seven_jobs_without_retries(self):
        profile = copy.deepcopy(self.profile)
        profile['idle_seconds'] = 0
        with patch.object(sys, 'argv', ['tool', 'pilot', '--root', str(self.root), '--collector-mode', 'off']), \
                patch.object(measurement, 'load_profile', return_value=profile), \
                patch.object(measurement, 'discover_storage', return_value=[self.storage]), \
                patch.object(measurement, 'capacity_report', return_value={'ok': True}), \
                patch.object(measurement, 'containers', return_value=[]), \
                patch.object(measurement, 'command', return_value=''), \
                patch.object(measurement.Pilot, 'setup'), patch.object(measurement.Pilot, 'fixture'), \
                patch.object(measurement.Pilot, 'collect'), patch.object(measurement.Pilot, 'cleanup'), \
                patch.object(measurement.Pilot, 'run_one') as run:
            measurement.main()
        self.assertEqual(list(enumerate(self.profile['schedule'], 1)), [call.args for call in run.call_args_list])
        self.assertEqual('off', measurement.read(self.root / 'session.json')['collector_mode'])

    def test_idle_report_wait_does_not_reuse_stale_idle_across_assignments(self):
        events = [
            {'seq': 1, 'worker_id': 3, 'event': 'response', 'at': '2026-11-05T00:00:01+00:00',
             'available_slots': 1, 'active_attempt_ids': []},
            {'seq': 2, 'worker_id': 3, 'event': 'response', 'at': '2026-11-05T00:00:03+00:00', 'attempt_id': 10},
            {'seq': 3, 'worker_id': 3, 'event': 'response', 'at': '2026-11-05T00:00:30+00:00', 'attempt_id': 11}]
        samples = [{'after': '2026-11-05T00:00:00+00:00', 'database': {'job': [{'status': 'RUNNING'}],
                    'task': [{'status': 'PENDING', 'retry_available_at': None}]}}]
        result = measurement.slot_wait_observations(events, samples)
        self.assertEqual(1, len(result))
        self.assertEqual(2, result[0]['observed_idle_report_to_claim_seconds'])
        self.assertFalse(result[0]['exact_slot_release_measured'])

    def test_worker_readiness_forwards_sql_to_container_stdin(self):
        pilot = measurement.Pilot(self.root, [self.storage], self.profile)
        with patch.object(pilot, 'container', return_value='measurement-postgres'), \
                patch.object(pilot, 'invoke', return_value='2') as invoke:
            self.assertTrue(pilot.ready_workers())
        self.assertEqual(('docker', 'exec', '-i', 'measurement-postgres'), invoke.call_args.args[:4])
        self.assertIn('SELECT count(*)', invoke.call_args.kwargs['input'])


if __name__ == '__main__':
    unittest.main()
