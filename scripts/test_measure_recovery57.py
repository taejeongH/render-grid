import unittest

from measure_recovery57 import seed_sql, summarize_requests


class RecoveryBacklogReportTest(unittest.TestCase):
    def test_window_excludes_startup_and_retains_observed_failures(self):
        rows = [{'kind': 'job', 'started': second, 'ok': True, 'milliseconds': second}
                for second in range(10, 30)]
        rows += [{'kind': 'job', 'started': second, 'ok': False, 'milliseconds': 0}
                 for second in (9, 30, 45)]
        report = summarize_requests(rows, 10)
        self.assertEqual({'requests': 21, 'failures': 1, 'p50_ms': 19.5, 'p95_ms': 28, 'max_ms': 29},
                         report['job'])
        self.assertIsNone(report['heartbeat']['p95_ms'])

    def test_fixture_refuses_unplanned_candidate_count(self):
        with self.assertRaises(ValueError):
            seed_sql(301)
