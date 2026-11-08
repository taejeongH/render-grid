import unittest

from measure_lease27 import heartbeat_summary
from measure_local import timestamp


class HeartbeatSummaryTest(unittest.TestCase):
    def test_heartbeat_gap_and_failure_streak_are_per_worker(self):
        def row(second, worker, event='response', status=200):
            return {'started_at': f'2026-11-08T00:00:{second:02d}+00:00',
                    'method': 'POST', 'path': '/internal/workers/heartbeat',
                    'worker_id': worker, 'event': event, 'status': status, 'elapsed_seconds': 0.004}

        samples = [row(0, 1), row(5, 2), row(10, 1, 'disconnected'),
                   row(15, 2), row(20, 1, 'response', 503),
                   row(25, 2), row(30, 1, 'metadata_error'), row(30, 1), row(40, 1)]
        result = heartbeat_summary(samples, timestamp('2026-11-08T00:00:00+00:00'),
                                   timestamp('2026-11-08T00:00:40+00:00'))
        self.assertEqual(5, result['accepted'])
        self.assertEqual(2, result['failed'])
        self.assertEqual(2, result['max_consecutive_failures'])
        self.assertEqual(30, result['interval_max_seconds'])
        self.assertEqual(4, result['response_median_ms'])
