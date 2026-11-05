"""확인된 Docker/서버 로그와 합성 타임라인으로 본 측정 도구를 검증한다."""

from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest

from analyze_measurement import InputError
from analyze_recovery_runs import (audit_snapshot, clock_bounds, external_delay, memory_bytes, recovery_records,
                                   resources, summarize, timeline)
from measure_recovery import stats_payload


class RecoveryMeasurementTest(unittest.TestCase):
    def test_actual_docker_stream_control_sequences(self):
        raw = {'CPUPerc': '100.00%', 'MemUsage': '224MiB / 30.15GiB',
               'Name': 'rendergrid-issue54-worker-1-1'}
        line = '\x1b[H' + json.dumps(raw) + ' \x1b[K\n'
        self.assertEqual(stats_payload(line), raw)
        self.assertIsNone(stats_payload('\x1b[K\n'))
        with self.assertRaises(json.JSONDecodeError):
            stats_payload('잘못된 표본')

    def test_memory_units_and_invalid_unit(self):
        self.assertEqual(memory_bytes('1GiB'), 1024**3)
        self.assertEqual(memory_bytes('1.5MiB'), 1.5 * 1024**2)
        self.assertEqual(memory_bytes('0B'), 0)
        with self.assertRaises(InputError):
            memory_bytes('1GBB')

    def test_stopped_placeholders_do_not_become_running_memory_samples(self):
        records = [{'received_at': f'2026-11-05T00:00:0{i}Z',
                    'raw': {'Name': 'worker', 'CPUPerc': '0.0%' if i > 1 else '100.0%',
                            'MemUsage': '0B / 0B' if i > 1 else '10MiB / 1GiB'}} for i in range(4)]
        row = resources(records, '2026-11-05T00:00:00Z', '2026-11-05T00:00:04Z')['containers']['worker']
        self.assertEqual(row['covered_seconds'], 1)
        self.assertEqual(row['running_display_samples'], 2)
        self.assertEqual(row['unavailable_placeholder_samples'], 2)
        self.assertEqual(row['mean_memory_bytes'], 10 * 1024**2)

    def test_resource_time_weighting_excludes_long_gap_and_outside_window(self):
        def row(second, cpu, memory):
            return {'received_at': f'2026-11-05T00:00:{second:02d}Z',
                    'raw': {'Name': 'worker', 'CPUPerc': f'{cpu}%',
                            'MemUsage': f'{memory}MiB / 1GiB'}}
        records = [row(0, 900, 900), row(1, 100, 10), row(3, 200, 20), row(5, 300, 30),
                   row(15, 0, 0), {'collector_error': '테스트 오류'}]
        result = resources(records, '2026-11-05T00:00:01Z', '2026-11-05T00:00:20Z')
        sample = result['containers']['worker']
        self.assertEqual(sample['samples'], 4)
        self.assertEqual(sample['covered_seconds'], 4)
        self.assertEqual(sample['long_gaps_seconds'], [10])
        self.assertEqual(sample['mean_cpu_percent_one_core'], 150)
        self.assertEqual(sample['mean_cpu_percent_capacity'], 12.5)
        self.assertEqual(sample['observed_core_seconds'], 6)
        self.assertEqual(sample['mean_memory_bytes'], 15 * 1024**2)
        self.assertEqual(sample['observed_memory_byte_seconds'], 60 * 1024**2)
        self.assertEqual(len(result['collector_errors']), 1)

    def test_external_delay_is_interval_with_clock_uncertainty(self):
        clocks = clock_bounds([{'before': '2026-11-05T00:00:00Z',
                                'after': '2026-11-05T00:00:02Z',
                                'container_time': '2026-11-05T00:00:01,000000001+00:00'}])
        self.assertEqual(clocks['offset_min_seconds'], -1)
        self.assertEqual(clocks['offset_max_seconds'], 1)
        fault = {'before': '2026-11-05T00:00:03Z', 'after': '2026-11-05T00:00:05Z'}
        self.assertEqual(external_delay('2026-11-05T00:00:10Z', fault, clocks),
                         {'min_seconds': 4, 'max_seconds': 8})
        self.assertIsNone(external_delay(None, fault, clocks))

    def test_existing_committed_server_log_contract(self):
        path = Path(__file__).resolve().parents[1] / 'docs/verification/evidence/full-recovery-55/recovery.json'
        row = next(r for r in json.loads(path.read_text(encoding='utf-8'))
                   if r['event'] == 'attempt_detection')
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'server.log'
            log.write_text('일반 기동 로그\nserver-1 | ' + json.dumps(row), encoding='utf-8')
            self.assertEqual(recovery_records(log), [row])

    def test_timeline_uses_preserved_reservation_and_same_task_round(self):
        old = {'id': 1, 'task_id': 10, 'worker_id': 7, 'execution_round': 1,
               'attempt_number': 1, 'status': 'EXPIRED',
               'lease_expires_at': '2026-11-05T00:01:00Z', 'finished_at': '2026-11-05T00:01:02Z'}
        new = {'id': 2, 'task_id': 10, 'worker_id': 8, 'execution_round': 1,
               'attempt_number': 2, 'status': 'COMPLETED', 'assigned_at': '2026-11-05T00:01:17Z',
               'started_at': '2026-11-05T00:01:18Z', 'finished_at': '2026-11-05T00:01:30Z'}
        unrelated = {**new, 'id': 3, 'task_id': 11, 'assigned_at': '2026-11-05T00:01:03Z'}
        snapshot = {'task_attempt': [old, unrelated, new]}
        samples = [{'database': {'task': [{'id': 10, 'status': 'PENDING', 'current_attempt_id': 1,
                                          'retry_available_at': '2026-11-05T00:01:13Z'}]}}]
        records = [{'event': 'attempt_detection', 'attempt_id': 1, 'result': 'recovered',
                    'observed_at': '2026-11-05T00:01:02Z', 'lease_expires_at': old['lease_expires_at']}]
        result = {'condition': 'worker_kill', 'fault': None}
        row = timeline(snapshot, samples, records, result, {})[0]
        self.assertEqual(row['next_attempt_id'], 2)
        self.assertEqual(row['next_worker_id'], 8)
        self.assertEqual(row['backoff_seconds'], 11)
        self.assertEqual(row['post_backoff_assignment_seconds'], 4)
        self.assertEqual(row['expiry_to_recovery_seconds'], 2)
        self.assertIsNone(timeline(snapshot, [], records, result, {})[0]['B'])
        duplicate = deepcopy(samples)
        duplicate[0]['database']['task'][0]['retry_available_at'] = '2026-11-05T00:01:14Z'
        with self.assertRaises(InputError):
            timeline(snapshot, samples + duplicate, records, result, {})
        with self.assertRaises(InputError):
            timeline(snapshot, samples, records + records, result, {})

    def test_summary_preserves_missing_and_small_sample_counts(self):
        self.assertEqual(summarize([None, 1, 4, 9]), {'n': 3, 'min': 1, 'median': 4,
                                                   'max': 9, 'values': [1, 4, 9]})
        self.assertIsNone(summarize([])['median'])

    def test_snapshot_audit_checks_ownership_output_and_retry_budget(self):
        snapshot = {'task': [{'id': 10, 'status': 'COMPLETED', 'current_attempt_id': 2,
                              'execution_round': 1, 'retry_count': 1}],
                    'task_attempt': [{'id': 1, 'task_id': 10, 'status': 'EXPIRED', 'execution_round': 1},
                                     {'id': 2, 'task_id': 10, 'status': 'COMPLETED', 'execution_round': 1}],
                    'render_output': [{'id': 20, 'task_id': 10, 'attempt_id': 2}]}
        self.assertTrue(audit_snapshot(snapshot)['state_and_ownership_checked'])
        for change in ('duplicate', 'ownership', 'budget'):
            modified = deepcopy(snapshot)
            if change == 'duplicate':
                modified['render_output'].append(modified['render_output'][0])
            elif change == 'ownership':
                modified['task'][0]['current_attempt_id'] = 1
            else:
                modified['task'][0]['retry_count'] = 0
            with self.assertRaises(InputError):
                audit_snapshot(modified)


if __name__ == '__main__':
    unittest.main()
