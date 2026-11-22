"""#114 예비 실행 도구의 입력과 이벤트 해석 계약을 실제 렌더 없이 확인한다."""

import unittest
import tempfile
from unittest.mock import patch
from pathlib import Path
from measure_delivery_pilot import schedule, events, digest, INPUTS, EXPECTED_HASHES, pilot_combinations, Trial, REPOSITORY, health_ready, measurement_started, main_combinations, overhead_combinations, BLOCK_ORDERS


class PilotToolTest(unittest.TestCase):
    def test_main_has_54_runs_and_balanced_paired_blocks(self):
        combinations = main_combinations()
        self.assertEqual(54, len(combinations))
        self.assertEqual(54, len({row[0] for row in combinations}))
        for round_index, order in enumerate(BLOCK_ORDERS, 1):
            for scenario in ('S3', 'S4', 'S5'):
                rows = [row for row in combinations if row[0].startswith(f'X-{scenario}-r{round_index:02d}-')]
                self.assertEqual(list(order), [row[1] for row in rows])
                self.assertTrue(all(row[2] == [1, 2, 3] and row[3] for row in rows))

    def test_overhead_uses_abba_for_each_real_mode(self):
        rows = overhead_combinations()
        self.assertEqual(12, len(rows))
        for mode in 'ABC':
            self.assertEqual([True, False, False, True], [row[3] for row in rows if row[1] == mode])
            self.assertTrue(all(row[2] == [3] for row in rows))

    def test_resume_does_not_repeat_measurement_inside_preparation_retry_folder(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.assertFalse(measurement_started(root, 'X-S1-B'))
            marker = root / 'preparation-retry-1/X-S1-B/measurement-initial-workers.json'
            marker.parent.mkdir(parents=True)
            marker.write_text('[]', encoding='utf-8')
            self.assertTrue(measurement_started(root, 'X-S1-B'))
    def test_initial_health_503_waits_instead_of_aborting_preparation(self):
        with patch('measure_delivery_pilot.http', side_effect=[{'status': 'OUT_OF_SERVICE'}, {'status': 'UP'}]) as request:
            self.assertFalse(health_ready('http://localhost:1'))
            self.assertTrue(health_ready('http://localhost:1'))
            self.assertEqual(None, request.call_args.kwargs['expected'])
    def test_pilot_contains_exactly_fifteen_runs_and_includes_sparse_heterogeneous(self):
        combinations = pilot_combinations()
        self.assertEqual(15, len(combinations))
        self.assertEqual({'X-S3-A', 'X-S3-B', 'X-S3-C'}, {r[0] for r in combinations if r[0].startswith('X-S3')})
        self.assertEqual(15, len({r[0] for r in combinations}))

    @unittest.skipUnless((REPOSITORY / 'server/build/libs').exists(), '빌드 산출물이 있어야 Compose 계약을 비교할 수 있다.')
    def test_b_and_c_execution_contract_differs_only_in_selection(self):
        with tempfile.TemporaryDirectory() as directory:
            b = Trial(Path(directory), 'B', 'B', [1, 2, 3])
            c = Trial(Path(directory), 'C', 'C', [1, 2, 3])
            for name in b.services:
                left, right = b.services[name], c.services[name]
                for key in ['image', 'cpus', 'mem_limit', 'entrypoint', 'read_only', 'tmpfs']:
                    self.assertEqual(left.get(key), right.get(key))
                left_env, right_env = dict(left.get('environment', {})), dict(right.get('environment', {}))
                left_env.pop('INTERNAL_API_TOKEN', None); right_env.pop('INTERNAL_API_TOKEN', None)
                if name == 'server':
                    self.assertEqual('RECEIVE_ORDER', left_env.pop('RENDERGRID_SCHEDULER_WORKER_SELECTION'))
                    self.assertEqual('FASTEST', right_env.pop('RENDERGRID_SCHEDULER_WORKER_SELECTION'))
                self.assertEqual(left_env, right_env)

    def test_only_approved_schedules_are_available(self):
        self.assertEqual([(0, 'heavy', 1), (0, 'light', 1)], schedule('S1', 60))
        self.assertEqual([0, 60, 120, 180, 240, 300], [s[0] for s in schedule('S3', 60)])
        self.assertEqual(20, sum(s[2] for s in schedule('S4', 60)))
        self.assertEqual(18, sum(s[2] for s in schedule('S5', 60)))
        with self.assertRaises(ValueError): schedule('main', 60)

    def test_event_parser_keeps_nanosecond_precision(self):
        value = events('plain\nlogger RG_PERF {"nano":9007199254740993,"event":"render_begin"}\n')
        self.assertEqual(9007199254740993, value[0]['nano'])

    @unittest.skipUnless(INPUTS.exists(), '기존 Blender 입력이 있는 환경에서만 원본 hash를 확인한다.')
    def test_original_blender_inputs_are_unchanged(self):
        for kind, expected in EXPECTED_HASHES.items(): self.assertEqual(expected, digest(INPUTS / f'{kind}.zip'))


if __name__ == '__main__': unittest.main()
