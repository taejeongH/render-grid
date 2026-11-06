"""#93 측정 호환 계층과 전후 동시 종료 규칙을 검증한다."""

import json
import copy
import sys
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import measure_local as common
import measure_paired93 as paired


class PairDecisionTest(unittest.TestCase):
    def test_both_versions_earliest_stop_at_fifth_pair(self):
        self.assertEqual('collecting', paired.pair_decision([10] * 4, [10] * 4)['status'])
        self.assertEqual('stability_rule_met', paired.pair_decision([10] * 5, [10] * 5)['status'])

    def test_earlier_success_is_not_a_permanent_pass(self):
        before = [100] * 5 + [200]
        after = [10, 100, 10, 100, 10, 100]
        self.assertTrue(paired.continuous_decision(before)['trace'][4]['stable_now'])
        current = paired.pair_decision(before, after)
        self.assertEqual('collecting', current['status'])
        self.assertFalse(current['variants']['before']['stable_now'])
        self.assertEqual(0, current['variants']['before']['trace'][-1]['consecutive_passes'])

    def test_one_stable_version_does_not_end_the_pair(self):
        self.assertEqual('collecting', paired.pair_decision([10] * 5, [10, 100, 10, 100, 10])['status'])
        self.assertEqual('maximum_reached', paired.pair_decision([10] * 10, [10, 100] * 5)['status'])

    def test_invalid_or_unpaired_observations_are_rejected(self):
        for before, after in (([10], []), ([10] * 11, [10] * 11), ([0], [1]), ([True], [1])):
            with self.subTest(before=before), self.assertRaises(ValueError):
                paired.pair_decision(before, after)


class CompatibilityTest(unittest.TestCase):
    @patch.object(paired.time, 'sleep')
    @patch.object(paired.time, 'monotonic', side_effect=[0, 119.99, 120.01, 120.02])
    def test_idle_budget_check_crossing_end_never_sleeps_negative(self, monotonic, sleep):
        pilot = Mock()
        paired.wait_idle(pilot, 120)
        pilot.check_budget.assert_called_once()
        sleep.assert_not_called()

    @patch.object(paired.time, 'sleep')
    @patch.object(paired.time, 'monotonic', side_effect=[0, 0, 0.25, 1.25])
    def test_idle_wait_sleeps_only_positive_remaining_duration(self, monotonic, sleep):
        paired.wait_idle(Mock(), 1)
        sleep.assert_called_once_with(0.75)

    def test_unapproved_transition_is_rejected(self):
        with self.assertRaises(ValueError):
            paired.transition(None, 'restart', True)

    def test_idle_guard_checks_all_pending_work_and_fresh_heartbeat(self):
        database = {'now': '2026-11-06T00:00:30+00:00', 'active_attempts': 0, 'unconfirmed_stops': 0,
            'workers': [{'name': 'measurement-worker-' + str(index), 'status': 'IDLE', 'available_slots': 1,
                         'last_heartbeat_at': '2026-11-06T00:00:25+00:00'} for index in (1, 2)]}
        workers = {name: {'blender': 'none', 'journals': []} for name in ('worker-1', 'worker-2')}
        gateway = {'active_requests': [], 'blocked_workers': []}
        self.assertTrue(paired.idle_state(database, workers, gateway))
        self.assertFalse(paired.idle_state(database, workers, gateway, '2026-11-06T00:00:29+00:00'))
        old = copy.deepcopy(database)
        old['now'] = '2026-11-06T00:01:00+00:00'
        self.assertFalse(paired.idle_state(old, workers, gateway, '2026-11-06T00:00:10+00:00'))
        for field in ('active_attempts', 'unconfirmed_stops'):
            changed = copy.deepcopy(database)
            changed[field] = 1
            self.assertFalse(paired.idle_state(changed, workers, gateway))
        for field, value in (('status', 'RUNNING'), ('available_slots', 0), ('last_heartbeat_at', '2026-11-06T00:00:00+00:00')):
            changed = copy.deepcopy(database)
            changed['workers'][0][field] = value
            self.assertFalse(paired.idle_state(changed, workers, gateway))
        changed = copy.deepcopy(workers)
        changed['worker-1']['blender'] = 'active'
        self.assertFalse(paired.idle_state(database, changed, gateway))
        changed['worker-1'] = {'blender': 'none', 'journals': [{'phase': 'PENDING', 'process_id': None}]}
        self.assertFalse(paired.idle_state(database, changed, gateway))
        self.assertFalse(paired.idle_state(database, workers, {**gateway, 'active_requests': [{'path': '/output'}]}))

    def test_journal_evidence_keeps_only_safe_metadata(self):
        payload = json.dumps({'phase': 'STOP_CONFIRMED', 'processId': None,
                              'task': {'attemptId': 7, 'recoverySecret': 'private-secret'}}) + '\0'
        metadata = paired.journal_metadata(payload)
        self.assertEqual([{'attempt_id': 7, 'phase': 'STOP_CONFIRMED', 'process_id': None}], metadata)
        self.assertNotIn('private-secret', json.dumps(metadata))

    def test_adoption_stop_is_not_reported_as_negative_lease_recovery_time(self):
        attempt = {'id': 1, 'task_id': 1, 'status': 'EXPIRED', 'execution_round': 1, 'attempt_number': 1,
                   'stop_reason': 'RESULT_SUPERSEDED', 'stop_requested_at': '2026-11-06T00:00:20+00:00',
                   'finished_at': '2026-11-06T00:00:20+00:00', 'lease_expires_at': '2026-11-06T00:01:00+00:00'}
        metrics = common.recovery_intervals({'task_attempt': [attempt]}, [])[0]
        self.assertIsNone(metrics['expiry_to_recovery_seconds'])
        self.assertEqual('RESULT_SUPERSEDED', metrics['not_applicable_reason'])
        attempt.update(finished_at='2026-11-06T00:01:01+00:00', stop_requested_at='2026-11-06T00:01:20+00:00')
        self.assertEqual(1, common.recovery_intervals({'task_attempt': [attempt]}, [])[0]['expiry_to_recovery_seconds'])

    def test_adopted_output_can_reference_expired_source_instead_of_current_attempt(self):
        task = {'id': 1, 'status': 'COMPLETED', 'current_attempt_id': 2, 'retry_count': 1, 'execution_round': 1}
        source = {'id': 1, 'task_id': 1, 'status': 'EXPIRED', 'execution_round': 1, 'started_at': '시각'}
        current = {**source, 'id': 2}
        output = {'task_id': 1, 'attempt_id': 1, 'adopted_at': '시각', 'sha256': 'a' * 64}
        snapshot = {'task': [task], 'task_attempt': [source, current], 'render_output': [output]}
        common.audit_snapshot(snapshot)
        for missing in ('adopted_at', 'sha256'):
            with self.subTest(missing=missing):
                saved = output.pop(missing)
                with self.assertRaises(ValueError):
                    common.audit_snapshot(snapshot)
                output[missing] = saved
        source['execution_round'] = 2
        with self.assertRaises(ValueError):
            common.audit_snapshot(snapshot)
        source['execution_round'] = 1
        current['status'] = 'RUNNING'
        with self.assertRaises(ValueError):
            common.audit_snapshot(snapshot)

    def test_snapshot_drops_recovery_credential_hash_before_evidence(self):
        pilot = common.Pilot.__new__(common.Pilot)
        pilot.current_job = 1
        pilot.container = lambda service: 'test-owned-postgres'
        pilot.invoke = lambda *args, **kwargs: json.dumps({'task_attempt': [
            {'id': 1, 'recovery_secret_hash': 'private-hash', 'input_fingerprint': 'public-fingerprint'}]})
        snapshot = pilot.snapshot()
        self.assertNotIn('private-hash', json.dumps(snapshot))
        self.assertEqual('public-fingerprint', snapshot['task_attempt'][0]['input_fingerprint'])

    def test_final_audit_allows_only_first_stop_confirmation(self):
        task = {'id': 1, 'status': 'COMPLETED', 'current_attempt_id': 1, 'retry_count': 0, 'execution_round': 1}
        attempt = {'id': 1, 'task_id': 1, 'status': 'COMPLETED', 'stop_requested_at': '요청 시각', 'stop_confirmed_at': None}
        output = {'task_id': 1, 'attempt_id': 1}
        original = {'job': [], 'task': [task], 'task_attempt': [attempt], 'render_output': [output]}
        current = json.loads(json.dumps(original))
        current['task_attempt'][0]['stop_confirmed_at'] = '시각'
        paired.audit_stable_snapshot(original, current)
        current['task_attempt'][0]['status'] = 'FAILED'
        with self.assertRaises(ValueError):
            paired.audit_stable_snapshot(original, current)


if __name__ == '__main__':
    unittest.main()
