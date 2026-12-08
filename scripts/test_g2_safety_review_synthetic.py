"""실행 전 리뷰용 순수 오류 주입이다. native/controller/helper 모듈을 import하지 않는다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ast
import hashlib
import io
import json
from pathlib import Path
import unittest

import g2_controller_contract as controller
from g2_job_list_contract import ContractError, create_suspended
from g2_lifecycle_contract import execution_gate
from test_g2_controller_synthetic import ControllerTests, StaticTests, FakeOwner
from test_g2_job_list_synthetic import FakeApi, request
from check_g2_static import collect_checks
from g2_safety_contract import CooperativeBudget


class KnownErrorOwner(FakeOwner):
    def snapshot(self, phase):
        observed, error = super().snapshot(phase)
        if phase == 'POST_RESUME':
            error = ContractError('KNOWN_SENSOR_ERROR')
        return observed, error


class ReviewTests(unittest.TestCase):
    def capture_fault(self, owner, phase, failure):
        original = controller.deepcopy
        injected = []
        def copy(value):
            if isinstance(value, dict) and value.get('phase') == phase:
                injected.append(type(failure).__name__)
                raise failure
            return original(value)
        controller.deepcopy = copy
        try:
            result = controller.run_controller(owner)
        finally:
            controller.deepcopy = original
        self.assertEqual(len(injected), 1)
        self.assertEqual(result['exitCode'], 1)
        self.assertEqual(result['status'], 'FAIL')
        self.assertTrue(result['snapshotCaptureIncomplete'])
        return result

    def test_known_source_failure_before_copy_memory_error(self):
        owner = KnownErrorOwner()
        row = self.capture_fault(owner, 'POST_RESUME', MemoryError())
        self.assertEqual(row['firstFailure']['code'], 'KNOWN_SENSOR_ERROR')
        self.assertTrue(any(e['phase'] == 'SNAPSHOT_CAPTURE' and e['type'] == 'MemoryError' for e in row['secondaryErrors']))
        self.assertNotIn('READY', owner.calls)
        self.assertIn('running.json', owner.writes)
        self.assertNotIn('firstAnomaly', row)

    def test_known_source_failure_before_copy_interrupt(self):
        row = self.capture_fault(KnownErrorOwner(), 'POST_RESUME', KeyboardInterrupt())
        self.assertEqual(row['firstFailure']['code'], 'KNOWN_SENSOR_ERROR')
        self.assertTrue(any(e['type'] == 'KeyboardInterrupt' for e in row['secondaryErrors']))

    def test_validation_failure_precedes_copy_failure(self):
        owner = FakeOwner(changes={'POST_RESUME': lambda r: r['actor'].update(imageMatchesExpected=False)})
        row = self.capture_fault(owner, 'POST_RESUME', MemoryError())
        self.assertEqual(row['firstFailure']['code'], 'IDENTITY_MISMATCH')
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])

    def test_good_snapshot_capture_failure_stops_resume(self):
        owner = FakeOwner()
        row = self.capture_fault(owner, 'SUSPENDED', MemoryError())
        self.assertEqual(row['firstFailure']['phase'], 'SNAPSHOT_CAPTURE')
        self.assertNotIn('RESUME', owner.calls)
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])

    def test_capture_write_cleanup_failures_preserve_known_cause(self):
        owner = KnownErrorOwner(faults={'WRITE_running.json': OSError(), 'CLOSE_JOB': RuntimeError()})
        row = self.capture_fault(owner, 'POST_RESUME', MemoryError())
        self.assertEqual(row['firstFailure']['code'], 'KNOWN_SENSOR_ERROR')
        self.assertTrue(any(e['phase'] == 'SNAPSHOT_WRITE' for e in row['secondaryErrors']))
        self.assertTrue(any(e['phase'] == 'CLOSE_JOB' for e in row['cleanupErrors']))
        self.assertEqual(owner.calls.count('CLOSE_JOB'), 1)


def review_witness():
    """현재 리뷰 finding을 재현한다. 통과해야 할 안전 계약이나 native 증명이 아니다."""
    class ClockFake(FakeApi):
        def __init__(self):
            super().__init__()
            self.elapsed = 99.99
            self.create_began_at = None

        def update(self):
            value = super().update()
            self.elapsed = 101.0
            return value

        def create(self, value):
            self.create_began_at = self.elapsed
            return super().create(value)
    api = ClockFake()
    api.budget = CooperativeBudget(0, lambda: api.elapsed)
    lease = create_suspended(api, request(), api.budget)
    tree = ast.parse(Path(__file__).with_name('g2_job_list_native.py').read_text(encoding='utf-8'))
    cls = next(n for n in tree.body if isinstance(n, ast.ClassDef))
    dispatch = next(n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name == 'invoke')
    names = {n.id for n in ast.walk(dispatch) if isinstance(n, ast.Name)}
    names |= {n.attr for n in ast.walk(dispatch) if isinstance(n, ast.Attribute)}
    return {'classification': 'REVIEW_RECHECK_AFTER_R1_FIX', 'fakeElapsedAtCreate': api.create_began_at,
            'normalBudgetSeconds': 100, 'factoryAcceptedExpiredFakeClock': lease['status'] == 'CREATED_SUSPENDED_LEASE_ONLY',
            'nativeDispatchHasDeadlineGuard': bool(names & {'check_time', 'check_budget', 'deadline', 'guarded_native'}),
            'actualClockOrNativeCalls': 0, 'g2Gate': execution_gate()}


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
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls)
                               for cls in (ControllerTests, StaticTests, ReviewTests))
    result = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult, failfast=True).run(suite)
    checks, paths = collect_checks()
    witness = review_witness() if result.wasSuccessful() else {'classification': 'NOT_RUN_AFTER_TEST_FAILURE'}
    paths += [Path(__file__), Path(__file__).with_name('test_g2_controller_synthetic.py'),
              Path(__file__).with_name('test_g2_job_list_synthetic.py'), Path(__file__).with_name('check_g2_static.py')]
    image = Path(sys.executable)
    image_hash = hashlib.sha256(image.read_bytes()).hexdigest() if image.stat().st_size <= 4*1024**2 else None
    report = {'scope': 'PRE_EXECUTION_REVIEW_PURE_SYNTHETIC_ONLY', 'runId': args.run_id, 'sourceCommit': args.source_commit,
              'status': 'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL', 'tests': result.testsRun,
              'failures': len(result.failures), 'errors': len(result.errors), 'skipped': len(result.skipped),
              'cases': result.rows, 'astChecks': checks, 'openP1BudgetFinding': witness,
              'hashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
              'pythonVersion': list(sys.version_info[:3]), 'pythonExecutableSha256': image_hash,
              'fullRuntimeDependencyHash': False, 'dontWriteBytecode': sys.dont_write_bytecode,
              'g2ModuleImported': False, 'nativeAdapterImported': False, 'helperImported': False,
              'g2Runs': 0, 'nativeCalls': 0, 'g1Runs': 0, 'helperRuns': 0, 'jvmRuns': 0, 'junit17': 'NOT_TESTED',
              'g2Execution': 'BLOCKED', 'cleanup': 'ONLY_FAKE_IO_MEMORY_WRITER_NO_OS_RESOURCES',
              'persistentOomAndAbruptDeathSafety': 'NOT_PROVEN'}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'tests': result.testsRun, 'failures': len(result.failures),
                      'errors': len(result.errors), 'astPassed': sum(checks.values()), 'astChecks': len(checks),
                      'rawSha256': hashlib.sha256(raw).hexdigest(), 'g2Execution': 'BLOCKED'}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
