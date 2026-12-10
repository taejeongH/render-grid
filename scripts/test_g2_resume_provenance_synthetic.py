"""Resume 반환과 사후 예산 경계만 fake로 검증한다. G2/native/helper를 import하지 않는다."""
import sys

sys.dont_write_bytecode = True
import unittest

from g2_controller_contract import run_controller
from test_g2_controller_synthetic import FakeOwner
from test_g2_budget_custody_synthetic import PhaseBudget


class ResumeProvenanceTests(unittest.TestCase):
    def test_native_entrypoints_remain_unimported(self):
        for name in ('g2_single_helper', 'g2_job_list_native', 'g2_marker_helper', 'g1_empty_job'):
            self.assertNotIn(name, sys.modules)

    def test_normal_return_is_recorded_and_continues(self):
        owner = FakeOwner()
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'RETURN_OBSERVED')
        self.assertEqual(row['resumePreviousCount'], 1)
        self.assertTrue(row['resumed'])
        self.assertEqual(row['exitCode'], 0)
        self.assertIn('READY', owner.calls)

    def test_budget_before_resume_leaves_not_attempted(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('RESUME', 'before', 100)
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'NOT_ATTEMPTED')
        self.assertNotIn('resumePreviousCount', row)
        self.assertNotIn('RESUME', owner.calls)
        self.assertNotIn('READY', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_return_then_deadline_preserves_fact_without_late_work(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('RESUME', 'after', 100.01)
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'RETURN_OBSERVED')
        self.assertEqual(row['resumePreviousCount'], 1)
        self.assertTrue(row['resumed'])
        self.assertEqual(row['firstFailure']['phase'], 'RESUME')
        self.assertEqual(row['firstFailure']['code'], 'NORMAL_BUDGET_EXPIRED')
        self.assertNotIn('SNAPSHOT_POST_RESUME', owner.calls)
        self.assertNotIn('READY', owner.calls)
        self.assertEqual(owner.calls.count('RESUME'), 1)
        self.assertEqual(owner.calls.count('TERMINATE'), 1)
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertEqual(row['exitCode'], 1)

    def test_exception_after_fake_side_effect_stays_unknown(self):
        class InterruptedOwner(FakeOwner):
            def resume(self):
                super().resume()
                self.fake_resumed = True
                raise KeyboardInterrupt()

        owner = InterruptedOwner()
        row = run_controller(owner)
        self.assertTrue(owner.fake_resumed)
        self.assertEqual(row['resumeOutcome'], 'RETURN_UNKNOWN')
        self.assertNotIn('resumePreviousCount', row)
        self.assertFalse(row['resumed'])
        self.assertEqual(row['firstFailure']['type'], 'KeyboardInterrupt')
        self.assertNotIn('READY', owner.calls)
        self.assertEqual(owner.calls.count('RESUME'), 1)
        self.assertTrue(row['cleanup']['initialLeaseAvailable'])
        self.assertEqual(row['exitCode'], 1)

    def test_return_unknown_and_cleanup_error_preserve_first_failure(self):
        owner = FakeOwner(faults={'RESUME': OSError(), 'TERMINATE': RuntimeError()})
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'RETURN_UNKNOWN')
        self.assertEqual(row['firstFailure']['phase'], 'RESUME')
        self.assertEqual(row['firstFailure']['type'], 'OSError')
        self.assertTrue(any(error['phase'] == 'TERMINATE' for error in row['cleanupErrors']))
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertEqual(row['exitCode'], 1)

    def test_unexpected_count_is_observed_but_not_success(self):
        owner = FakeOwner()
        owner.resume_value = 2
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'RETURN_OBSERVED')
        self.assertEqual(row['resumePreviousCount'], 2)
        self.assertFalse(row['resumed'])
        self.assertEqual(row['firstFailure']['code'], 'UNEXPECTED_SUSPEND_COUNT')
        self.assertNotIn('READY', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_bool_cannot_impersonate_native_suspend_count(self):
        owner = FakeOwner()
        owner.resume_value = True
        row = run_controller(owner)
        self.assertEqual(row['resumeOutcome'], 'RETURN_OBSERVED')
        self.assertFalse(row['resumed'])
        self.assertEqual(row['firstFailure']['code'], 'UNEXPECTED_SUSPEND_COUNT')
        self.assertNotIn('READY', owner.calls)
        self.assertEqual(row['exitCode'], 1)


if __name__ == '__main__':
    unittest.main(failfast=True)
