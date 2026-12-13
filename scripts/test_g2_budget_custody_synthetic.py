"""R1/R5 순수 clock·API·lease 검증. G2/native/helper를 import하거나 실행하지 않는다."""
import sys

sys.dont_write_bytecode = True
import argparse
from dataclasses import FrozenInstanceError
import hashlib
import io
import json
from pathlib import Path
import unittest

from g2_safety_contract import CooperativeBudget, BudgetExpired, CustodyLease, guarded_native
from g2_job_list_contract import create_suspended
from g2_controller_contract import run_controller
from test_g2_job_list_synthetic import FakeApi, request
from test_g2_controller_synthetic import ControllerTests, StaticTests, FakeOwner, CreationFake
from test_g2_safety_review_synthetic import ReviewTests, review_witness
from check_g2_static import collect_checks


class Clock:
    def __init__(self, value=0):
        self.value = value

    def __call__(self):
        return self.value


class PhaseBudget(CooperativeBudget):
    def __init__(self, phase, boundary, value, cleanup=False):
        self.fake_clock = Clock()
        super().__init__(0, self.fake_clock)
        self.target = (phase, boundary, cleanup)
        self.value, self.injected = value, False

    def sample(self, phase, boundary, cleanup):
        if (phase, boundary, cleanup) == self.target and not self.injected:
            self.fake_clock.value, self.injected = self.value, True
        return super().sample(phase, boundary, cleanup)


class BudgetTests(unittest.TestCase):
    def test_old_101_counterexample_is_blocked_before_create(self):
        witness = review_witness()
        self.assertFalse(witness['factoryAcceptedExpiredFakeClock'])
        self.assertIsNone(witness['fakeElapsedAtCreate'])
        self.assertTrue(witness['nativeDispatchHasDeadlineGuard'])
        self.assertEqual(witness['g2Gate']['status'], 'BLOCKED')

    def test_native_post_return_preserves_result_then_blocks_next_call(self):
        clock, calls = Clock(99.99), []
        budget = CooperativeBudget(0, clock)
        def operation():
            calls.append('KNOWN_RETURN')
            clock.value = 101
            return {'ok': True, 'owned': True}
        value = guarded_native(budget, 'CreateProcessW', operation)
        self.assertTrue(value['owned'])
        with self.assertRaises(BudgetExpired):
            budget.normal('CREATE', 'after_record')
        with self.assertRaises(BudgetExpired):
            guarded_native(budget, 'CreateProcessW', lambda: calls.append('UNSAFE_SECOND'))
        self.assertEqual(calls, ['KNOWN_RETURN'])

    def test_dispatch_deadline_race_proves_no_native_create(self):
        class DispatchFake(FakeApi):
            def create(self, value):
                self.calls.append('CREATE_ADAPTER_ENTRY')
                clock.value = 100
                return guarded_native(budget, 'CreateProcessW', lambda: self.calls.append('NATIVE_CREATE'))
        clock, api = Clock(), DispatchFake()
        budget = CooperativeBudget(0, clock)
        row = create_suspended(api, request(), budget)
        self.assertEqual(row['createOutcome'], 'NOT_DISPATCHED_BUDGET')
        self.assertNotIn('NATIVE_CREATE', api.calls)
        self.assertIn('DELETE', api.calls)
        self.assertTrue(row['storageReleased'])

    def test_expired_after_create_still_cleans_confirmed_child(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('CREATE', 'after', 101)
        row = run_controller(owner)
        self.assertEqual(owner.backend.calls.count('CREATE'), 1)
        self.assertNotIn('RESUME', owner.calls)
        self.assertTrue(row['cleanup']['initialLeaseAvailable'])
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertEqual(row['exitCode'], 1)

    def test_controller_cleanup_beyond120_still_attempts_handles_and_fails(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('CLEANUP_WAIT', 'before', 121, cleanup=True)
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['threadHandleClosed'] and row['cleanup']['processHandleClosed'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertTrue(row['budget']['cleanupExpired'])
        self.assertEqual(row['exitCode'], 1)

    def test_clock_error_does_not_suppress_cleanup_operation(self):
        calls = []
        def broken():
            raise RuntimeError()
        budget = CooperativeBudget(0, broken)
        guarded_native(budget, 'DeleteProcThreadAttributeList', lambda: calls.append('DELETE'), cleanup=True)
        self.assertEqual(calls, ['DELETE'])
        self.assertGreater(budget.clock_errors, 0)
        with self.assertRaises(BudgetExpired):
            guarded_native(budget, 'CreateProcessW', lambda: calls.append('CREATE'))
        self.assertEqual(calls, ['DELETE'])

    def test_controller_preexpired_starts_no_job(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('PREPARE', 'before', 100)
        row = run_controller(owner)
        self.assertNotIn('PREPARE', owner.calls)
        self.assertNotIn('SETUP_JOB', owner.calls)
        self.assertNotIn('CREATE', owner.backend.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_setup_postexpiry_still_closes_owned_job(self):
        owner = FakeOwner()
        owner.budget = PhaseBudget('SETUP_JOB', 'after', 101)
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertNotIn('CREATE', owner.backend.calls)
        self.assertEqual(row['exitCode'], 1)


def forged_final_case(kind):
    def test(self):
        class Forged(FakeOwner):
            def custody(self):
                self.step('CUSTODY')
                return {'confirmed': True, 'pid': self.pid, 'createOutcome': 'SEEMS_SUCCESS',
                        '_lease': CustodyLease(self.creation_backend, 1001, 1002, self.pid)}
        factory = (CreationFake(replies={'CREATE': {'ok': False, 'error': 5, 'handlesComplete': False}}) if kind == 'FALSE'
                   else CreationFake(replies={'CREATE': {'ok': True, 'error': None, 'handlesComplete': False}}) if kind == 'INCOMPLETE'
                   else CreationFake(after_faults={'CREATE': KeyboardInterrupt()}))
        owner = Forged(factory=factory)
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['custody']['confirmed'])
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['exitCode'], 1)
    return test


def factory_boundary_case(phase, boundary, at):
    def test(self):
        api = FakeApi()
        budget = PhaseBudget(phase, boundary, at)
        row = create_suspended(api, request(), budget)
        self.assertTrue(budget.injected)
        creates = api.calls.count('CREATE')
        expected_create = at < 100 or phase == 'MEMBERSHIP' or phase == 'CREATE' and boundary == 'after'
        self.assertEqual(creates, int(expected_create))
        self.assertEqual(row['status'], 'CREATED_SUSPENDED_LEASE_ONLY' if at < 100 else 'FAIL')
        if at >= 100:
            self.assertEqual(row['firstFailure']['code'], 'NORMAL_BUDGET_EXPIRED')
        if phase == 'INITIALIZE' and boundary == 'before' and at >= 100:
            self.assertNotIn('INITIALIZE', api.calls)
            self.assertNotIn('DELETE', api.calls)
            self.assertTrue(row['storageReleased'])
        self.assertEqual(api.calls.count('RELEASE_STORAGE'), 1)
        self.assertLessEqual(api.calls.count('DELETE'), 1)
    return test


for phase in ('PRECHECK', 'SIZE_QUERY', 'ALLOCATE', 'INITIALIZE', 'UPDATE', 'CREATE', 'MEMBERSHIP'):
    for edge in ('before', 'after'):
        for at in (99.99, 100, 100.01, 101):
            setattr(BudgetTests, 'test_factory_'+phase.lower()+'_'+edge+'_'+str(at).replace('.', '_'), factory_boundary_case(phase, edge, at))


def native_boundary_case(phase, edge, at):
    def test(self):
        clock, calls = Clock(0 if edge == 'after' else at), []
        budget = CooperativeBudget(0, clock)
        def operation():
            calls.append(phase)
            clock.value = at
            return True
        if edge == 'before' and at >= 100:
            with self.assertRaises(BudgetExpired) as caught:
                guarded_native(budget, phase, operation)
            self.assertEqual(caught.exception.operation_not_started, phase)
            self.assertEqual(calls, [])
        else:
            self.assertTrue(guarded_native(budget, phase, operation))
            self.assertEqual(calls, [phase])
            if at >= 100:
                with self.assertRaises(BudgetExpired):
                    budget.normal('CALLER', 'after')
    return test


for phase in ('CreateProcessW', 'QueryInformationJobObject_CLASS9'):
    for edge in ('before', 'after'):
        for at in (99.99, 100, 100.01, 101):
            setattr(BudgetTests, 'test_dispatch_'+phase.lower()+'_'+edge+'_'+str(at).replace('.', '_'), native_boundary_case(phase, edge, at))


def cleanup_boundary_case(phase, edge, at):
    def test(self):
        api = FakeApi()
        budget = PhaseBudget(phase, edge, at, cleanup=True)
        row = create_suspended(api, request(), budget)
        self.assertIn('DELETE', api.calls)
        self.assertIn('RELEASE_STORAGE', api.calls)
        self.assertTrue(row['storageReleased'])
        self.assertEqual(row['budget']['cleanupExpired'], at >= 120)
        self.assertEqual(row['status'], 'FAIL' if at >= 120 else 'CREATED_SUSPENDED_LEASE_ONLY')
    return test


for phase in ('DELETE', 'RELEASE_STORAGE'):
    for edge in ('before', 'after'):
        for at in (119.99, 120, 120.01, 121):
            setattr(BudgetTests, 'test_cleanup_'+phase.lower()+'_'+edge+'_'+str(at).replace('.', '_'), cleanup_boundary_case(phase, edge, at))


class SecondCustodyFailure(FakeOwner):
    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.custody_count = 0

    def custody(self):
        self.custody_count += 1
        if self.custody_count == 2:
            self.calls.append('CUSTODY_SECOND_FAILURE')
            raise RuntimeError()
        return super().custody()


class CustodyTests(unittest.TestCase):
    def test_only_final_requery_failure_uses_same_cached_lease(self):
        owner = SecondCustodyFailure()
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['usedCachedCustody'])
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertTrue(row['cleanup']['threadHandleClosed'] and row['cleanup']['processHandleClosed'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertEqual(owner.calls.count('CLOSE_PROCESS'), 1)
        self.assertEqual(owner.calls.count('CLOSE_THREAD'), 1)
        self.assertEqual(row['firstFailure']['phase'], 'CUSTODY')
        self.assertEqual(row['exitCode'], 1)
        self.assertNotIn('_lease', json.dumps(row))

    def test_first_failure_final_success_cannot_create_cleanup_authority(self):
        class FirstFailure(FakeOwner):
            def __init__(self):
                super().__init__()
                self.count = 0
            def custody(self):
                self.count += 1
                if self.count == 1:
                    raise RuntimeError()
                return super().custody()
        owner = FirstFailure()
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['custody']['confirmed'])
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])

    def test_initial_false_custody_final_true_stays_without_authority(self):
        class InitialFalse(FakeOwner):
            def __init__(self):
                super().__init__()
                self.count = 0
            def custody(self):
                self.count += 1
                if self.count == 1:
                    return {'confirmed': False, 'pid': None, 'createOutcome': 'UNCONFIRMED'}
                return super().custody()
        owner = InitialFalse()
        row = run_controller(owner)
        self.assertTrue(row['cleanup']['custody']['confirmed'])
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_changed_backend_refuses_cached_control(self):
        class Changed(FakeOwner):
            def helper_result(self):
                value = super().helper_result()
                self.creation_backend = CreationFake()
                return value
        owner = Changed()
        row = run_controller(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)

    def test_returned_wrong_backend_proof_is_not_unavailable_observation(self):
        class BadProof(FakeOwner):
            def __init__(self):
                super().__init__()
                self.count = 0
            def custody(self):
                self.count += 1
                row = super().custody()
                if self.count == 2:
                    row['_lease'] = CustodyLease(object(), 1001, 1002, self.pid)
                return row
        owner = BadProof()
        row = run_controller(owner)
        self.assertFalse(row['cleanup']['custodyObservationUnavailable'])
        self.assertEqual(row['firstFailure']['code'], 'CUSTODY_LEASE_INVALID')
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_returned_malformed_custody_never_falls_back_to_cache(self):
        class Malformed(FakeOwner):
            def __init__(self):
                super().__init__()
                self.count = 0
            def custody(self):
                self.count += 1
                if self.count == 2:
                    return {'confirmed': 'INVALID'}
                return super().custody()
        owner = Malformed()
        row = run_controller(owner)
        self.assertFalse(row['cleanup']['custodyObservationUnavailable'])
        self.assertNotIn('CLOSE_THREAD', owner.calls)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_changed_handle_refuses_cached_control(self):
        class Changed(FakeOwner):
            def helper_result(self):
                value = super().helper_result()
                self.backend.process_handle = 2222
                return value
        owner = Changed()
        row = run_controller(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['firstFailure']['code'], 'CACHED_LEASE_MISMATCH')

    def test_prior_close_attempt_refuses_reuse(self):
        class Closed(FakeOwner):
            def helper_result(self):
                value = super().helper_result()
                self.close_attempts.append('thread')
                return value
        owner = Closed()
        row = run_controller(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertNotIn('CLOSE_THREAD', owner.calls)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)

    def test_cached_terminate_failure_preserves_ready_error(self):
        owner = SecondCustodyFailure(faults={'READY': TimeoutError(), 'TERMINATE': OSError()})
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['phase'], 'READY')
        self.assertTrue(row['cleanup']['usedCachedCustody'])
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertEqual(owner.calls.count('TERMINATE'), 1)

    def test_cached_close_failure_still_attempts_other_handle_once(self):
        owner = SecondCustodyFailure(faults={'CLOSE_THREAD': OSError()})
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['phase'], 'CUSTODY')
        self.assertEqual(owner.calls.count('CLOSE_THREAD'), 1)
        self.assertEqual(owner.calls.count('CLOSE_PROCESS'), 1)
        self.assertEqual(row['exitCode'], 1)

    def test_lease_values_frozen_and_backend_identity_exact(self):
        backend = object()
        lease = CustodyLease(backend, 1001, 1002, 77)
        with self.assertRaises(FrozenInstanceError):
            lease.process = 3333
        self.assertTrue(lease.matches(CustodyLease(backend, 1001, 1002, 77)))
        self.assertFalse(lease.matches(CustodyLease(object(), 1001, 1002, 77)))
        self.assertFalse(CustodyLease(backend, 2**64-1, 1002, 77).valid_values())


for kind in ('FALSE', 'INCOMPLETE', 'UNKNOWN'):
    setattr(CustodyTests, 'test_forged_final_'+kind.lower()+'_cannot_upgrade', forged_final_case(kind))


class EvidenceResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.rows = []
    def startTest(self, test):
        super().startTest(test)
        self.rows.append({'case': test.id(), 'result': 'STARTED'})
    def addSuccess(self, test):
        super().addSuccess(test)
        self.rows[-1]['result'] = 'PASS'
    def addFailure(self, test, error):
        super().addFailure(test, error)
        self.rows[-1].update(result='FAIL', exceptionType=error[0].__name__)
    def addError(self, test, error):
        super().addError(test, error)
        self.rows[-1].update(result='ERROR', exceptionType=error[0].__name__)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls)
                               for cls in (ControllerTests, StaticTests, ReviewTests, BudgetTests, CustodyTests))
    result = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult, failfast=True).run(suite)
    checks, paths = collect_checks()
    paths += [Path(__file__), Path(__file__).with_name('check_g2_static.py'),
              Path(__file__).with_name('test_g2_job_list_synthetic.py'), Path(__file__).with_name('test_g2_controller_synthetic.py'),
              Path(__file__).with_name('test_g2_safety_review_synthetic.py')]
    image = Path(sys.executable)
    image_hash = hashlib.sha256(image.read_bytes()).hexdigest() if image.stat().st_size <= 4*1024**2 else None
    report = {'scope': 'R1_R5_PURE_SYNTHETIC_ONLY', 'sourceCommit': args.source_commit, 'runId': args.run_id,
              'status': 'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL', 'tests': result.testsRun,
              'failures': len(result.failures), 'errors': len(result.errors), 'skipped': len(result.skipped),
              'cases': result.rows, 'astChecks': checks, 'hashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
              'pythonVersion': list(sys.version_info[:3]), 'pythonExecutableSha256': image_hash,
              'fullRuntimeDependencyHash': False, 'dontWriteBytecode': sys.dont_write_bytecode,
              'r1Witness': review_witness() if result.wasSuccessful() else 'NOT_RUN_AFTER_FAILURE',
              'g2ModuleImported': False, 'nativeAdapterImported': False, 'helperImported': False,
              'g2Runs': 0, 'nativeCalls': 0, 'g1Runs': 0, 'helperRuns': 0, 'jvmRuns': 0, 'junit17': 'NOT_TESTED',
              'g2Execution': 'BLOCKED', 'cleanup': 'FAKE_RESOURCES_ONLY', 'remainingP1': ['UNKNOWN_NATIVE','CREATOR_DEATH','HANG','PERSISTENT_OOM']}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'tests': result.testsRun, 'failures': len(result.failures),
                      'errors': len(result.errors), 'astPassed': sum(checks.values()), 'astChecks': len(checks),
                      'rawSha256': hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
