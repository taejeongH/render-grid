from collections import Counter, defaultdict
import unittest

from measure_claim94_scale import schedule, topology


class ScaleComparisonTest(unittest.TestCase):
    def test_balances_all_nine_combinations_across_three_rounds_and_phases(self):
        rows = list(schedule())
        self.assertEqual(len(rows), 27)
        counts = Counter((row['workers'], row['interval_ms'], row['round']) for row in rows)
        phases = defaultdict(set)
        for row in rows:
            phases[(row['workers'], row['interval_ms'])].add(row['phase'])
        self.assertEqual(len(counts), 27)
        self.assertEqual(len(phases), 9)
        self.assertTrue(all(len(values) == 3 for values in phases.values()))

    def test_extra_workers_have_independent_workspaces_and_fixed_limits(self):
        config = topology('fixed-worker', 2000, {'cpus': 3, 'memory_gib': 6})
        workers = [config['services'][f'worker-{index}'] for index in range(1, 11)]
        self.assertEqual(len({worker['volumes'][0] for worker in workers}), 10)
        self.assertEqual(len({worker['environment']['WORKER_NAME'] for worker in workers}), 10)
        for worker in workers:
            self.assertEqual((worker['image'], worker['cpus'], worker['mem_limit'], worker['memswap_limit']),
                             ('fixed-worker', 3, '6g', '6g'))
            self.assertEqual(worker['environment']['WORKER_CLAIM_INTERVAL_MILLIS'], '2000')
            self.assertEqual(worker['environment']['WORKER_HEARTBEAT_INTERVAL_SECONDS'], '10')
