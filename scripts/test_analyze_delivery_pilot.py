"""예비 결과의 지표 단위와 적은 Job 수의 P95 정의를 검증한다."""

import unittest
import json
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from analyze_delivery_pilot import distribution, epoch, analyze


class DeliveryAnalysisTest(unittest.TestCase):
    def test_primary_flow_uses_same_jvm_monotonic_time_even_if_wall_clock_moves(self):
        base = 1795143600
        def at(seconds): return datetime.fromtimestamp(base + seconds, timezone.utc).isoformat()
        def row(name, seconds, nano, **values): return {'event': name, 'at': at(seconds), 'nano': nano, **values}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            def write(name, value):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(json.dumps(value), encoding='utf-8')
            write('manifest.json', {'instrument': True, 'mode': 'C', 'cores': [3]})
            write('measurement-submissions.json', [{'logicalJob': '1-heavy', 'jobId': 1,
                'requestEpoch': base, 'responseEpoch': base + .1, 'requestLateness': 0}])
            write('measurement-database.json', {'job': [{'id': 1, 'created_at': at(0), 'finished_at': at(12)}], 'task': [{'id': 2, 'job_id': 1, 'frame_number': 1}],
                'task_attempt': [{'id': 3, 'task_id': 2, 'worker_id': 4, 'assigned_at': at(1)}]})
            write('measurement-window.json', {'beginEpoch': base, 'endEpoch': base + 51})
            write('measurement-queries.json', [{'queryid': 1, 'calls': 3}, {'queryid': 2, 'calls': 7}])
            write('workers.json', [{'id': 4, 'name': 'pilot-1', 'cpu_cores': 3}])
            clocks = [{'offsetLow': -.001, 'offsetHigh': .001, 'receivedEpoch': base + .002, 'sentEpoch': base}]
            write('clock-before.json', clocks)
            write('clock-measurement-after.json', clocks)
            server = [row('job_committed', 0, 10_000_000_000, jobId=1),
                row('assignment_committed', 1, 11_000_000_000, attemptId=3),
                row('selection', 1, 11_000_000_000, attemptId=3, candidates=[4]),
                row('job_completed', 50, 20_000_000_000, jobId=1)]
            (root / 'server.log').write_text('\n'.join('RG_PERF ' + json.dumps(r) for r in server), encoding='utf-8')
            result = analyze(root, transaction_control_ids={2})
            self.assertEqual(10, result['flow']['mean'])
            self.assertEqual(10, result['makespan'])
            self.assertEqual(12, result['databaseFlow']['mean'])
            self.assertEqual(12, result['databaseMakespan'])
            write('manifest.json', {'instrument': False, 'mode': 'C', 'cores': [3]})
            disabled = analyze(root, transaction_control_ids={2})
            self.assertEqual(result['databaseFlow'], disabled['databaseFlow'])
            self.assertEqual(result['databaseMakespan'], disabled['databaseMakespan'])
            for source in list(root.glob('measurement-*.json')):
                (root / source.name.replace('measurement-', 'overhead-')).write_bytes(source.read_bytes())
            (root / 'clock-overhead-after.json').write_bytes((root / 'clock-measurement-after.json').read_bytes())
            overhead_off = analyze(root, label='overhead')
            write('manifest.json', {'instrument': True, 'mode': 'C', 'cores': [3]})
            overhead_on = analyze(root, label='overhead')
            self.assertEqual(overhead_on['flow'], overhead_off['flow'])
            self.assertEqual(overhead_on['makespan'], overhead_off['makespan'])
            self.assertEqual(12, overhead_on['makespan'])
            self.assertEqual(overhead_on['primaryTimingDefinition'], overhead_off['primaryTimingDefinition'])
            self.assertEqual(3, result['dbStatementCalls'])
            self.assertEqual(7, result['transactionControlCallsExcluded'])
            self.assertEqual(0, result['stages']['preparation']['n'])
            self.assertIsNone(result['stages']['preparation']['median'])

    def test_p95_uses_nearest_rank_and_does_not_interpolate_small_samples(self):
        self.assertEqual(19, distribution(list(range(1, 21)))['p95'])
        self.assertEqual(50, distribution([2, 50])['p95'])

    def test_missing_metric_remains_missing_and_negative_latency_is_not_clipped(self):
        self.assertIsNone(distribution([])['median'])
        self.assertEqual(0, distribution([])['n'])
        self.assertEqual(-.001, distribution([-.001])['min'])

    def test_utc_and_explicit_timezone_refer_to_same_instant(self):
        self.assertEqual(epoch('2026-11-20T03:00:00Z'), epoch('2026-11-20T12:00:00+09:00'))


if __name__ == '__main__': unittest.main()
