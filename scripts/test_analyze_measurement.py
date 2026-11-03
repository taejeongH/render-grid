"""합성 DB 행으로 측정 분석기의 시간 구간·누락·실행 주기 처리를 검증한다."""

from copy import deepcopy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from analyze_measurement import InputError, analyze


def fixture():
    return {
        'job': [{'id': 1, 'status': 'COMPLETED', 'created_at': '2026-11-03T00:00:00Z',
                 'started_at': '2026-11-03T00:00:01Z', 'finished_at': '2026-11-03T00:01:00Z'},
                {'id': 2, 'status': 'PENDING', 'created_at': '2026-11-03T00:00:00Z',
                 'started_at': None, 'finished_at': None}],
        'task': [{'id': 10, 'job_id': 1, 'status': 'COMPLETED', 'execution_round': 1},
                 {'id': 20, 'job_id': 2, 'status': 'PENDING', 'execution_round': 1}],
        'task_attempt': [
            {'id': 100, 'task_id': 10, 'worker_id': 7, 'execution_round': 1,
             'attempt_number': 1, 'status': 'FAILED', 'assigned_at': '2026-11-03T09:00:01+09:00',
             'started_at': '2026-11-03T00:00:03Z', 'finished_at': '2026-11-03T00:00:10Z',
             'execution_duration_millis': 6500},
            {'id': 101, 'task_id': 10, 'worker_id': 8, 'execution_round': 1,
             'attempt_number': 2, 'status': 'COMPLETED', 'assigned_at': '2026-11-03T00:00:25Z',
             'started_at': '2026-11-03T00:00:27Z', 'finished_at': '2026-11-03T00:01:00Z',
             'execution_duration_millis': 32000},
        ],
    }


class MeasurementTest(unittest.TestCase):
    def test_separates_server_times_from_worker_duration_and_unknown_backoff(self):
        report = analyze(fixture(), 1)
        self.assertEqual(report['task_count'], 1)
        self.assertEqual(report['attempt_count'], 2)
        self.assertEqual(report['job_created_to_finished_seconds'], 60)
        self.assertEqual(report['job_started_to_finished_seconds'], 59)
        self.assertAlmostEqual(report['completed_tasks_per_second'], 1 / 60)
        self.assertEqual(report['attempts'][0]['assignment_to_start_seconds'], 2)
        self.assertEqual(report['attempts'][0]['assignment_to_finish_seconds'], 9)
        self.assertEqual(report['attempts'][0]['execution_duration_millis'], 6500)
        self.assertEqual(report['attempt_gaps'][0]['finish_to_assignment_seconds'], 15)
        self.assertIsNone(report['attempt_gaps'][0]['backoff_seconds'])
        self.assertIsNone(report['attempt_gaps'][0]['post_backoff_assignment_seconds'])

    def test_unstarted_job_and_missing_observation_are_not_zero(self):
        report = analyze(fixture(), 2)
        self.assertIsNone(report['job_created_to_finished_seconds'])
        self.assertIsNone(report['completed_tasks_per_second'])
        self.assertEqual(report['attempts'], [])
        snapshot = fixture()
        snapshot['task_attempt'][0]['started_at'] = None
        snapshot['task_attempt'][0]['execution_duration_millis'] = None
        report = analyze(snapshot, 1)
        self.assertEqual(report['execution_duration_sample_count'], 1)
        self.assertIsNone(report['attempts'][0]['assignment_to_start_seconds'])

    def test_manual_round_is_separate_from_automatic_retry(self):
        snapshot = fixture()
        snapshot['task'][0]['execution_round'] = 2
        snapshot['task_attempt'][1]['execution_round'] = 2
        self.assertFalse(analyze(snapshot, 1)['attempt_gaps'][0]['same_execution_round'])

    def test_expired_is_logical_end_without_process_end_inference(self):
        snapshot = fixture()
        snapshot['task_attempt'][0]['status'] = 'EXPIRED'
        snapshot['task_attempt'][0]['execution_duration_millis'] = None
        report = analyze(snapshot, 1)
        self.assertEqual(report['attempts'][0]['assignment_to_finish_seconds'], 9)
        self.assertIn('fault_to_detection_seconds', report['unavailable_metrics'])
        self.assertIn('output_hash_integrity', report['unavailable_metrics'])

    def test_zero_duration_job_has_no_infinite_rate(self):
        snapshot = fixture()
        snapshot['job'][0]['created_at'] = snapshot['job'][0]['finished_at']
        snapshot['job'][0]['started_at'] = snapshot['job'][0]['finished_at']
        self.assertIsNone(analyze(snapshot, 1)['completed_tasks_per_second'])

    def test_rejects_invalid_and_incomplete_inputs(self):
        mutations = [
            lambda s: s['job'].append(deepcopy(s['job'][0])),
            lambda s: s['task_attempt'].append(deepcopy(s['task_attempt'][0])),
            lambda s: s['task_attempt'][0].update(assigned_at='2026-11-03T00:00:01'),
            lambda s: s['task_attempt'][0].update(assigned_at='시간 오류'),
            lambda s: s['task_attempt'][0].update(finished_at='2026-11-02T23:00:00Z'),
            lambda s: s['task_attempt'][0].update(execution_duration_millis=-1),
            lambda s: s['task_attempt'][0].update(execution_duration_millis=True),
            lambda s: s['task_attempt'][0].pop('started_at'),
            lambda s: s['task_attempt'][1].update(attempt_number=1),
            lambda s: s['task_attempt'].pop(0),
            lambda s: s.update(task_attempt=[]),
            lambda s: s['task'][0].update(status='FAILED'),
            lambda s: s['task_attempt'][0].update(finished_at=None),
            lambda s: s['task_attempt'][1].update(assigned_at='2026-11-03T00:00:09Z'),
            lambda s: s['task_attempt'][0].update(status='UNKNOWN'),
            lambda s: s['task_attempt'][0].update(status=[]),
            lambda s: s['task_attempt'][0].update(task_id=[]),
            lambda s: s['task_attempt'][0].update(task_id=999),
            lambda s: s['task'][0].update(job_id='1'),
            lambda s: s['task'][0].update(job_id=999),
        ]
        for mutation in mutations:
            with self.subTest(mutation=mutations.index(mutation)):
                snapshot = fixture()
                mutation(snapshot)
                with self.assertRaises(InputError):
                    analyze(snapshot, 1)
        with self.assertRaises(InputError):
            analyze(fixture(), 999)

    def test_does_not_mutate_snapshot_and_ignores_unrelated_columns(self):
        snapshot = fixture()
        snapshot['project'] = []
        snapshot['task_attempt'][0]['failure_reason'] = 'RENDER_FAILED'
        before = deepcopy(snapshot)
        analyze(snapshot, 1)
        self.assertEqual(snapshot, before)

    def test_cli_bom_json_and_error_exit(self):
        script = Path(__file__).with_name('analyze_measurement.py')
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'snapshot.json'
            path.write_text(json.dumps(fixture()), encoding='utf-8-sig')
            command = [sys.executable, '-X', 'utf8', str(script), str(path), '--job-id', '1']
            result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(json.loads(result.stdout)['job_id'], 1)
            path.write_text('{', encoding='utf-8')
            result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, '')
            self.assertIn('측정 입력 처리 실패', result.stderr)


if __name__ == '__main__':
    unittest.main()
