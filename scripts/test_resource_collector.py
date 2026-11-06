"""Docker 없이 수집의 병렬 상한, 실패 보존, 종료와 관측 누락을 검증한다."""

from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

import measure_local as common
import resource_collector as collector


class ResourceCollectorTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.profile = common.read(common.PROFILE)
        self.profile['sampling']['resource_seconds'] = 0.02
        self.pilot = common.Pilot(self.root, [], self.profile)
        self.stop = threading.Event()

    def tearDown(self):
        self.stop.set()
        self.temporary.cleanup()

    def run_collector(self, host=lambda: {}, services=('server',)):
        collector.collect_resources(self.pilot, self.root, self.stop, host, services)

    def records(self):
        return common.lines(self.root / 'resources.jsonl')

    def test_each_stage_has_its_own_boundaries_and_partial_cgroup_survives(self):
        calls = []
        def invoke(*args, **kwargs):
            calls.append(args)
            if args[1] == 'stats':
                return ''
            if args[2].endswith('server-1'):
                raise subprocess.TimeoutExpired('docker', 5)
            self.stop.set()
            return 'usage_usec 123'
        with patch.object(self.pilot, 'invoke', side_effect=invoke):
            self.run_collector(services=('server', 'postgres', 'gateway'))
        rows = self.records()
        details = [row for row in rows if row['kind'] == 'cgroup_service']
        self.assertEqual(['server', 'postgres'], [row['service'] for row in details])
        self.assertEqual('TimeoutExpired', details[0]['collector_error'])
        self.assertIn('usage_usec', details[1]['raw'])
        self.assertEqual({'postgres': 'usage_usec 123'}, rows[-1]['raw'])
        for row in rows:
            self.assertLessEqual(row['before'], row['after'])
            self.assertGreaterEqual(row['elapsed_seconds'], 0)
        host, containers = rows[:2]
        self.assertLessEqual(host['after'], containers['before'])
        self.assertEqual(3, len(calls))

    def test_off_collects_no_resource_samples_or_commands(self):
        self.pilot.collector_mode = 'off'
        with patch.object(self.pilot, 'invoke') as invoke:
            self.run_collector(lambda: self.fail('호스트 관측이 호출됐습니다.'))
        invoke.assert_not_called()
        self.assertEqual([], self.records())

    def test_bounded_lanes_do_not_wait_for_slow_host_and_are_joined(self):
        self.pilot.collector_mode = 'bounded'
        host_entered, release_host, stats_finished = threading.Event(), threading.Event(), threading.Event()
        details_finished = threading.Event()
        active = maximum = 0
        lock = threading.Lock()
        def operation(callback):
            nonlocal active, maximum
            with lock:
                active += 1
                maximum = max(maximum, active)
            try:
                return callback()
            finally:
                with lock:
                    active -= 1
        def host():
            def block():
                host_entered.set()
                if not release_host.wait(2):
                    raise TimeoutError('검증용 호스트 대기 시간 초과')
                return {}
            return operation(block)
        def invoke(*args, **kwargs):
            def value():
                if args[1] == 'stats':
                    stats_finished.set()
                    return ''
                details_finished.set()
                return 'usage_usec 1'
            return operation(value)
        with patch.object(self.pilot, 'invoke', side_effect=invoke):
            thread = threading.Thread(target=self.run_collector, args=(host,))
            thread.start()
            try:
                self.assertTrue(host_entered.wait(2))
                self.assertTrue(stats_finished.wait(2))
                self.assertTrue(details_finished.wait(2))
                self.assertTrue(thread.is_alive())
            finally:
                self.stop.set()
                release_host.set()
                thread.join(3)
        self.assertFalse(thread.is_alive())
        self.assertLessEqual(maximum, 3)
        self.assertEqual(0, active)
        self.assertFalse(any(t.name.startswith('resource-collector') for t in threading.enumerate()))
        periods = {row['kind']: row['target_interval_seconds'] for row in self.records()
                   if 'target_interval_seconds' in row}
        self.assertEqual(10, periods['cgroup'])
        self.assertEqual(0.02, periods['containers'])

    def test_writer_failure_stops_other_lanes_and_is_visible(self):
        self.pilot.collector_mode = 'bounded'
        with patch.object(self.pilot, 'append', side_effect=OSError('검증용 저장 실패')), \
                patch.object(self.pilot, 'invoke', return_value=''):
            with self.assertRaisesRegex(OSError, '저장 실패'):
                self.run_collector()
        self.assertTrue(self.stop.is_set())
        self.assertFalse(any(t.name.startswith('resource-collector') for t in threading.enumerate()))

    def test_outer_collector_preserves_thread_failure(self):
        self.pilot.collector_mode = 'bounded'
        with patch.object(self.pilot, 'append', side_effect=OSError('검증용 저장 실패')), \
                patch.object(self.pilot, 'invoke', return_value=''), \
                patch.object(common, 'host_sample', return_value={}):
            self.pilot.collect(self.root, self.stop)
        self.assertIn('검증용 저장 실패', (self.root / 'collector-error.txt').read_text(encoding='utf-8'))
        self.assertTrue(self.stop.is_set())

    def test_disabled_run_summary_keeps_job_time_and_has_no_cpu_samples(self):
        directory = self.root / 'runs' / '01-normal'
        directory.mkdir(parents=True)
        common.write(directory / 'result.json', {'index': 1, 'condition': 'normal', 'outcome': 'completed',
            'collector_mode': 'off', 'observation_start': '2026-11-06T00:00:00+00:00',
            'observation_end': '2026-11-06T00:00:10+00:00',
            'analysis': {'job_created_to_finished_seconds': 10}})
        summary = common.summarize(self.root, self.profile)['runs'][0]
        self.assertEqual('off', summary['collector_mode'])
        self.assertEqual(10, summary['job_seconds'])
        result = common.read(directory / 'analysis.json')
        self.assertEqual(10, result['analysis']['job_created_to_finished_seconds'])
        self.assertTrue(result['resources']['collection_disabled'])
        self.assertEqual({}, result['resources']['services'])
        self.assertEqual(list(sorted(common.SERVICES)), result['resources']['missing_services'])

    def test_actual_child_timeout_is_saved_and_child_is_reaped(self):
        # subprocess.run의 시간 초과 경로가 프로세스를 회수한 뒤 반환하는 계약을 사용한다.
        process_ids = []
        original = subprocess.Popen
        def tracked(*args, **kwargs):
            process = original(*args, **kwargs)
            process_ids.append(process)
            return process
        def operation():
            try:
                return common.command(sys.executable, '-c', 'import time; time.sleep(30)', timeout=0.1)
            finally:
                self.stop.set()
        with patch.object(subprocess, 'Popen', side_effect=tracked):
            self.run_collector(operation)
        row = self.records()[0]
        self.assertEqual('TimeoutExpired', row['collector_error'])
        self.assertEqual(1, len(process_ids))
        self.assertIsNotNone(process_ids[0].poll())

    def test_overrun_skips_deadlines_without_catchup(self):
        emitted = []
        with patch.object(collector.time, 'monotonic', side_effect=[0, 0, 5]):
            def emit(row):
                emitted.append(row)
                self.stop.set()
            collector.periodic(self.stop, 2, lambda: {}, emit)
        self.assertEqual(2, emitted[0]['skipped_deadlines'])

    def test_missing_stopped_and_failed_observations_break_coverage(self):
        def row(second, raw=None, error=False):
            result = {'collector_schema_version': 2, 'kind': 'containers',
                      'after': f'2026-11-06T00:00:{second:02d}+00:00',
                      'monotonic_seconds': second, 'elapsed_seconds': 0.1}
            if error:
                result.update(collector_error='TimeoutExpired', at=result['after'])
            else:
                result['raw'] = raw or []
            return result
        raw = {'Name': 'test-worker-1-1', 'CPUPerc': '150%', 'MemUsage': '1GiB / 6GiB', 'PIDs': '5'}
        rows = [row(0, [raw]), row(2, [raw]), row(4, [{**raw, 'PIDs': '0'}]),
                row(6, error=True), row(8, [raw]), row(10, [raw])]
        result = common.resource_summary(rows, rows[0]['after'], rows[-1]['after'], self.profile)
        worker = result['services']['worker-1']
        self.assertEqual(4, worker['samples'])
        self.assertEqual(4, worker['covered_seconds'])
        self.assertEqual(0.4, worker['coverage'])
        self.assertEqual(50, worker['cpu_percent_of_quota'])
        self.assertEqual(1, len(result['errors']))
        self.assertEqual(1, result['stages']['containers']['errors'])
        self.assertEqual(6, result['stages']['containers']['cost_seconds']['n'])
        self.assertEqual(3, worker['actual_interval_seconds']['n'])
        self.assertEqual(6, len(result['missing_observations']))
        self.assertIn('server', result['missing_services'])

    def test_invalid_mode_and_period_fail_before_external_work(self):
        self.pilot.collector_mode = 'invalid'
        with self.assertRaises(ValueError):
            self.run_collector()
        self.pilot.collector_mode = 'bounded'
        self.profile['sampling']['resource_seconds'] = 0
        with self.assertRaises(ValueError):
            self.run_collector()


if __name__ == '__main__':
    unittest.main()
