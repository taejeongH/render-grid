"""누적 판정과 상한, 종료된 조건 건너뛰기 및 실패 뒤 중단을 검증한다."""

import json
import argparse
import math
from pathlib import Path
import statistics
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import measure_adaptive as adaptive
import measure_local as common


class FakePilot:
    def __init__(self, directory, values, fail=None, missed=None):
        self.root = directory
        directory.mkdir()
        self.values = values
        self.fail, self.missed = fail, missed
        self.calls = []
        self.cleanup_errors = []

    def run_one(self, index, condition):
        self.calls.append(condition)
        if self.fail == condition:
            raise ValueError('의도한 실행 실패')
        count = adaptive.histories(self.root.parent)[condition]['n']
        directory = self.root / 'runs' / f'{index:02d}-{condition}'
        directory.mkdir(parents=True)
        common.write(directory / 'result.json', {'condition': condition, 'outcome': 'completed', 'job_id': index,
            'fault': {} if condition != 'normal' and condition != self.missed else None,
            'analysis': {'job_created_to_finished_seconds': self.values[condition][count]}})

    def append(self, path, row):
        with path.open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(row) + '\n')


class AdaptiveTest(unittest.TestCase):
    def test_fixture_validation_separates_diagnostics_and_checks_asset_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            shared = Path(directory)
            fixture = shared / 'fixture'
            fixture.mkdir()
            for name in ('measurement.blend', 'texture.png', 'settings.json'):
                (fixture / name).write_bytes(name.encode())
            with zipfile.ZipFile(shared / 'input.zip', 'w') as archive:
                for name in ('measurement.blend', 'texture.png'):
                    archive.writestr(name, (fixture / name).read_bytes())
            self.assertEqual(len(adaptive.verify_fixture(shared)), 3)
            (fixture / 'texture.png').write_bytes(b'changed')
            with self.assertRaises(ValueError):
                adaptive.verify_fixture(shared)

    def test_earliest_stop_is_fifth_sample_and_more_samples_are_rejected(self):
        self.assertIsNone(adaptive.decision([10])['trace'][0]['cv_percent'])
        four = adaptive.decision([10] * 4)
        self.assertEqual(four['status'], 'collecting')
        self.assertEqual(four['trace'][-1]['consecutive_passes'], 1)
        self.assertEqual(adaptive.decision([10] * 5)['status'], 'stability_rule_met')
        with self.assertRaises(ValueError):
            adaptive.decision([10] * 6)

    def test_unstable_series_stops_at_tenth_without_becoming_stable(self):
        result = adaptive.decision([10, 100] * 5)
        self.assertEqual(result['status'], 'maximum_reached')
        self.assertGreater(result['trace'][-1]['cv_percent'], 10)
        with self.assertRaises(ValueError):
            adaptive.decision([10, 100] * 5 + [10])

    def test_failure_resets_consecutive_passes_and_preserves_outlier(self):
        result = adaptive.decision([100] * 4 + [200])
        self.assertEqual(result['trace'][3]['consecutive_passes'], 1)
        self.assertEqual(result['trace'][4]['consecutive_passes'], 0)
        self.assertEqual(result['values'][-1], 200)

    def test_sample_cv_and_mean_change_use_all_values(self):
        values = [100, 110, 105, 100]
        row = adaptive.decision(values)['trace'][-1]
        self.assertAlmostEqual(row['cv_percent'], statistics.stdev(values) / statistics.mean(values) * 100)
        self.assertAlmostEqual(row['mean_change_percent'], abs(statistics.mean(values) - statistics.mean(values[:-1]))
            / statistics.mean(values[:-1]) * 100)
        for value in [0, -1, math.nan, math.inf, True, None]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                adaptive.decision([value])

    def test_sessions_preserve_history_and_skip_stopped_conditions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            values = {condition: [10] * 10 for condition in adaptive.CONDITIONS}
            values['server_restart'] = [10, 100] * 5
            first = FakePilot(root / 'session-01', values)
            adaptive.run_rounds(first, root, 1, 5)
            self.assertEqual(len(first.calls), 20)
            second = FakePilot(root / 'session-02', values)
            adaptive.run_rounds(second, root, 6, 10)
            self.assertEqual(second.calls, ['server_restart'] * 5)
            states = adaptive.histories(root)
            self.assertEqual(states['normal']['n'], 5)
            self.assertEqual(states['server_restart']['n'], 10)
            self.assertEqual(states['server_restart']['status'], 'maximum_reached')
            self.assertEqual(len(common.lines(root / 'adaptive-decisions.jsonl')), 25)

    def test_execution_failure_and_missed_fault_stop_next_job(self):
        for mode in ('fail', 'missed'):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                values = {condition: [10] * 10 for condition in adaptive.CONDITIONS}
                pilot = FakePilot(root / 'session-01', values, **{mode: 'worker_kill'})
                with self.assertRaises(ValueError):
                    adaptive.run_rounds(pilot, root, 1, 5)
                self.assertEqual(pilot.calls, ['normal', 'worker_kill'])

    def test_policy_change_is_rejected(self):
        changed = common.read(adaptive.PROFILE)
        changed['cv_percent_max'] = 11
        original = common.read
        with patch.object(common, 'read', side_effect=lambda path: changed if path == adaptive.PROFILE else original(path)):
            with self.assertRaises(ValueError):
                adaptive.profile()

    def test_cleanup_rejects_cancelled_or_development_projects(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            common.write(root / 'verification.json', {'archive_verified': True})
            for project in ('rendergrid-measure54-20261105112449-7f7b', 'render-grid'):
                pilot = type('Pilot', (), {'root': root, 'cleanup_errors': [], 'project': project})()
                with self.subTest(project=project), patch.object(common, 'command') as command:
                    with self.assertRaises(ValueError):
                        adaptive.remove_verified(pilot)
                    command.assert_not_called()

    def test_single_attempt_and_first_session_failure_block_future_sessions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            approved, _ = adaptive.profile()
            common.write(root / 'plan.json', {'adaptive_profile': approved})
            with patch.object(adaptive, 'run_session', side_effect=ValueError('첫 세션 실패')) as run_session:
                with self.assertRaisesRegex(ValueError, '첫 세션 실패'):
                    adaptive.run(argparse.Namespace(root=root))
                run_session.assert_called_once_with(root, 1, [1, 5])
                with self.assertRaises(FileExistsError):
                    adaptive.run(argparse.Namespace(root=root))
                self.assertEqual(run_session.call_count, 1)


if __name__ == '__main__':
    unittest.main()
