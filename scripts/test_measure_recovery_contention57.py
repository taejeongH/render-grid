import unittest

from measure_recovery_contention57 import ContentionPilot, choose_settings
from measure_recovery57 import MATRIX_CASES


class RecoveryContentionPlanTest(unittest.TestCase):
    def matrix(self):
        return [{'delay_seconds': delay, 'batch': batch, 'repeat': repeat, 'backlog': backlog,
                 'database_after': {'remaining': 0, 'recovered': backlog},
                 'requests': {'heartbeat': {'failures': int((delay, batch) == (1, 300))}},
                 'api_ready_to_last_recovery_seconds': delay * 1000 / batch}
                for _, backlog, delay, batch in MATRIX_CASES for repeat in (1, 2, 3)]

    def test_selection_keeps_baseline_and_excludes_faster_candidate_with_failed_requests(self):
        self.assertEqual([(5, 100), (1, 200), (2, 300)], choose_settings(self.matrix()))

    def test_selection_requires_every_repetition(self):
        with self.assertRaises(ValueError):
            choose_settings(self.matrix()[:-1])

    def test_claim_probe_accepts_assignment_and_empty_responses_only(self):
        self.assertTrue(ContentionPilot.probe_ok(None, 'claim', 204, {}))
        self.assertTrue(ContentionPilot.probe_ok(None, 'claim', 200, {'attemptId': 12}))
        self.assertFalse(ContentionPilot.probe_ok(None, 'claim', 200, {}))
