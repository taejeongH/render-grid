import unittest

from measure_claim94 import ORDERS, requests, waits


class ClaimComparisonTest(unittest.TestCase):
    def test_each_interval_has_three_independent_windows(self):
        self.assertEqual(len(ORDERS), 3)
        for order in ORDERS:
            self.assertCountEqual(order, (10000, 2000, 1000, 500))

    def test_request_window_counts_success_empty_and_failed_separately(self):
        def row(seconds, path, status=None, worker=1):
            return {'started_at': f'2026-11-07T00:00:{seconds:02}+00:00', 'method': 'POST',
                    'path': path, 'event': 'upstream_error' if status is None else 'response',
                    'status': status, 'elapsed_seconds': 0.015, 'worker_id': worker}

        from measure_local import timestamp
        start = timestamp('2026-11-07T00:00:10+00:00')
        rows = [row(9, '/tasks/claim', 204), row(10, '/tasks/claim', 204), row(11, '/tasks/claim', 200),
                row(12, '/tasks/claim'), row(20, '/tasks/claim', 204), row(10, '/1/heartbeat', 200),
                row(11, '/2/heartbeat', 200, worker=2), row(19, '/1/heartbeat', 200)]
        result = requests(rows, start, start + 10)
        self.assertEqual(result['claim']['total'], 3)
        self.assertEqual(result['claim']['200']['n'], 1)
        self.assertEqual(result['claim']['204']['n'], 1)
        self.assertEqual(result['claim']['failed'], 1)
        self.assertEqual(result['claim']['200']['median_ms'], 15)
        self.assertEqual(result['heartbeat']['max_gap_seconds'], 9)

    def test_excludes_second_assignment_if_only_one_worker_obtained_both_tasks(self):
        snapshot = {'task': [
            {'id': frame, 'frame_number': frame, 'created_at': '2026-11-07T00:00:00+00:00'}
            for frame in (1, 2)],
            'task_attempt': [{'task_id': frame, 'worker_id': 1, 'attempt_number': 1,
                              'assigned_at': f'2026-11-07T00:00:0{frame}+00:00'} for frame in (1, 2)]}
        self.assertEqual([row['slot_shortage_excluded'] for row in waits(snapshot, True)], [True, False])
        snapshot['task_attempt'][1]['worker_id'] = 2
        self.assertEqual([row['slot_shortage_excluded'] for row in waits(snapshot, True)], [True, True])
        self.assertEqual([row['task_created_to_assigned_seconds'] for row in waits(snapshot, True)], [1, 2])
        self.assertFalse(any(row['slot_shortage_excluded'] for row in waits(snapshot, False)))
