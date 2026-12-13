"""Update 반환 불명과 attribute/Job 보존을 fake로만 검증한다. native import·호출은 없다."""
import sys

sys.dont_write_bytecode = True
import unittest

from g2_controller_contract import run_controller
from g2_job_list_contract import create_suspended
from g2_safety_contract import CooperativeBudget, guarded_native
from test_g2_controller_synthetic import CreationFake, FakeOwner
from test_g2_job_list_synthetic import FakeApi, request


class AttributeLifetimeTests(unittest.TestCase):
    def test_known_update_true_keeps_normal_delete_order(self):
        api = FakeApi()
        row = create_suspended(api, request(), api.budget)
        self.assertEqual(row['updateOutcome'], 'RETURNED_TRUE')
        self.assertTrue(row['storageReleased'])
        self.assertLess(api.calls.index('CREATE'), api.calls.index('DELETE'))
        self.assertLess(api.calls.index('DELETE'), api.calls.index('RELEASE_STORAGE'))

    def test_known_update_false_allows_delete_without_create(self):
        api = FakeApi(replies={'UPDATE': {'ok': False, 'error': 5}})
        row = create_suspended(api, request(), api.budget)
        self.assertEqual(row['updateOutcome'], 'RETURNED_FALSE')
        self.assertIn('DELETE', api.calls)
        self.assertTrue(row['storageReleased'])
        self.assertNotIn('CREATE', api.calls)

    def test_update_exception_without_outcome_retains_storage(self):
        api = FakeApi(faults={'UPDATE': OSError()})
        row = create_suspended(api, request(), api.budget)
        self.assertEqual(row['updateOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertEqual(row['attributeState'], 'UPDATE_UNKNOWN_STORAGE_RETAINED')
        self.assertEqual(row['firstFailure']['phase'], 'UPDATE')
        self.assertEqual(row['cleanupErrors'][0]['code'], 'UPDATE_OUTCOME_UNKNOWN')
        self.assertFalse(row['storageReleased'])
        self.assertTrue(api.storage_live and api.job_open)
        self.assertFalse(set(api.calls) & {'DELETE', 'RELEASE_STORAGE', 'CREATE'})

    def test_update_side_effect_then_interrupt_is_still_unknown(self):
        class Interrupted(CreationFake):
            def update(self):
                super().update()
                raise KeyboardInterrupt()

        api = Interrupted()
        row = create_suspended(api, request(), api.budget)
        self.assertTrue(api.updated)
        self.assertEqual(row['updateOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertEqual(row['firstFailure']['type'], 'KeyboardInterrupt')
        self.assertFalse(row['confirmedHandleCustody'] or row['childCleanupRequired'])
        self.assertFalse(set(api.calls) & {'DELETE', 'RELEASE_STORAGE', 'CREATE'})

    def test_controller_pins_update_unknown_and_defers_job_close(self):
        owner = FakeOwner(factory=CreationFake(faults={'UPDATE': MemoryError()}))
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['phase'], 'UPDATE')
        self.assertEqual(row['firstFailure']['type'], 'MemoryError')
        self.assertTrue(row['cleanup']['referencesPinned'])
        self.assertTrue(row['cleanup']['jobCloseDeferred'])
        self.assertFalse(row['cleanup']['jobHandleClosed'])
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertFalse(set(owner.calls) & {'RESUME', 'TERMINATE', 'CLOSE_THREAD', 'CLOSE_PROCESS', 'CLOSE_JOB'})
        self.assertEqual(row['exitCode'], 1)

    def test_unknown_update_pin_failure_preserves_first_failure(self):
        owner = FakeOwner(factory=CreationFake(faults={'UPDATE': OSError()}),
                          faults={'PIN_REFERENCES': RuntimeError()})
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['phase'], 'UPDATE')
        self.assertTrue(any(e['phase'] == 'PIN_REFERENCES' for e in row['cleanupErrors']))
        self.assertFalse(row['cleanup']['referencesPinned'])
        self.assertTrue(row['cleanup']['jobCloseDeferred'])
        self.assertEqual(owner.calls.count('PIN_REFERENCES'), 1)
        self.assertNotIn('CLOSE_JOB', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_budget_proven_no_update_dispatch_still_cleans_initialized_list(self):
        elapsed = [0]
        budget = CooperativeBudget(0, lambda: elapsed[0])

        class NotDispatched(FakeApi):
            def update(self):
                elapsed[0] = 100
                return guarded_native(budget, 'UpdateProcThreadAttribute',
                                      lambda: self.calls.append('UNSAFE_NATIVE_UPDATE'))

        api = NotDispatched()
        row = create_suspended(api, request(), budget)
        self.assertEqual(row['updateOutcome'], 'NOT_DISPATCHED_BUDGET')
        self.assertEqual(row['firstFailure']['code'], 'NORMAL_BUDGET_EXPIRED')
        self.assertNotIn('UNSAFE_NATIVE_UPDATE', api.calls)
        self.assertIn('DELETE', api.calls)
        self.assertTrue(row['storageReleased'])

    def test_malformed_update_reply_does_not_authorize_release(self):
        api = FakeApi(replies={'UPDATE': {'ok': None, 'error': None}})
        row = create_suspended(api, request(), api.budget)
        self.assertEqual(row['updateOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertFalse(row['storageReleased'])
        self.assertNotIn('DELETE', api.calls)
        self.assertNotIn('CREATE', api.calls)

    def test_create_unknown_after_known_update_stays_without_handle_authority(self):
        owner = FakeOwner(factory=CreationFake(after_faults={'CREATE': KeyboardInterrupt()}))
        row = run_controller(owner)
        self.assertEqual(row['creation']['updateOutcome'], 'RETURNED_TRUE')
        self.assertEqual(row['creation']['createOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertEqual(row['creation']['attributeState'], 'CREATE_UNKNOWN_STORAGE_RETAINED')
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertTrue(row['cleanup']['jobCloseDeferred'])
        self.assertEqual(row['exitCode'], 1)

    def test_forbidden_native_modules_remain_unimported(self):
        self.assertFalse(set(sys.modules) & {'g2_single_helper', 'g2_job_list_native',
                                           'g2_marker_helper', 'g1_empty_job', 'ctypes', 'subprocess'})


if __name__ == '__main__':
    unittest.main(failfast=True)
