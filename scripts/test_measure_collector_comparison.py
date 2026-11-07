"""Docker를 기동하지 않고 #95 대조 실험의 순서와 공통 관측 경계를 검사한다."""

from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch

import measure_collector_comparison as comparison


class CollectorComparisonTest(unittest.TestCase):
    def test_two_inputs_keep_approved_order_and_exact_job_limit(self):
        runs = comparison.schedule()
        self.assertEqual(list(range(1, 15)), [row['index'] for row in runs])
        for group, name in ((runs[:7], 'short'), (runs[7:], 'long')):
            self.assertEqual([name] * 7, [row['input'] for row in group])
            self.assertEqual(['warmup'] + ['normal'] * 6, [row['condition'] for row in group])
            self.assertEqual(['off', 'off', 'legacy', 'bounded', 'bounded', 'legacy', 'off'],
                             [row['collector_mode'] for row in group])

    def test_other_and_unlabelled_containers_block_execution(self):
        with tempfile.TemporaryDirectory() as directory:
            pilot = comparison.ComparisonPilot(Path(directory), [], comparison.common.read(comparison.common.PROFILE),
                                                time.monotonic() + 2700, {})
            with patch.object(pilot, 'invoke', return_value=f'{pilot.project}|own'):
                pilot.require_no_overlap()
            for line in ('other-measurement|other', '|unlabelled'):
                with patch.object(pilot, 'invoke', return_value=f'{pilot.project}|own\n{line}'):
                    with self.assertRaisesRegex(ValueError, '다른 실행 중 컨테이너'):
                        pilot.require_no_overlap()

    def test_cpu_observation_uses_counter_delta_and_preserves_missing(self):
        before = {'idle_ticks': 100, 'total_ticks': 200, 'monotonic_seconds': 2,
                  'python_process_cpu_seconds': 0.25}
        after = {'idle_ticks': 160, 'total_ticks': 300, 'monotonic_seconds': 6,
                 'python_process_cpu_seconds': 0.75}
        result = comparison.cpu_summary(before, after)
        self.assertEqual(40, result['host_cpu_percent'])
        self.assertEqual(4, result['window_seconds'])
        self.assertEqual(0.5, result['python_process_cpu_seconds'])
        self.assertIsNone(comparison.cpu_summary(None, after))
        self.assertIsNone(comparison.cpu_summary(after, before)['host_cpu_percent'])


if __name__ == '__main__':
    unittest.main()
