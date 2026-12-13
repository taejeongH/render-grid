"""G2/controller/helper를 import하지 않는 순수 소유권·오류 모델 검증이다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ast
import hashlib
import io
import json
from pathlib import Path
import unittest

from g2_lifecycle_contract import cleanup_model, execution_gate, ownership


class FakeApi:
    def __init__(self, values=None, faults=None):
        self.values = values or {}
        self.faults = faults or {}
        self.calls = []

    def __call__(self, name):
        self.calls.append(name)
        if name in self.faults:
            raise self.faults[name]
        return self.values.get(name, 'EXITED' if name.startswith('WAIT_') else True)


class FakeWriter:
    def __init__(self, error=None):
        self.error, self.calls, self.before_write = error, 0, None

    def __call__(self, state):
        self.calls += 1
        self.before_write = json.loads(json.dumps(state))
        if self.error is not None:
            raise self.error


class LifecycleTests(unittest.TestCase):
    def run_model(self, outcome='SUCCESS_CONFIRMED', assigned=True, handles=True, values=None,
                  faults=None, primary=None, write_error=None):
        api, writer = FakeApi(values, faults), FakeWriter(write_error)
        state = cleanup_model(api, writer, outcome, assigned, handles, primary)
        self.assertEqual(len(api.calls), len(set(api.calls)), '정리 재시도를 허용하지 않는다.')
        self.assertEqual(writer.calls, 1)
        self.assertNotIn('OpenProcess', api.calls)
        return state, api, writer

    def test_gate_cannot_be_approved_by_arguments(self):
        self.assertEqual(execution_gate()['status'], 'BLOCKED')
        self.assertEqual(execution_gate()['exitCode'], 4)
        self.assertEqual(execution_gate()['g2Runs'], 0)

    def test_unknown_partial_information_never_grants_handles(self):
        state, api, _ = self.run_model('UNKNOWN', handles=True)
        self.assertEqual(api.calls, ['CLOSE_JOB'])
        self.assertEqual(state['firstFailure']['code'], 'UNKNOWN_CREATE_OWNERSHIP')
        self.assertFalse(state['ownedExitConfirmed'])
        self.assertEqual(state['exitCode'], 1)

    def test_confirmed_success_without_handles_fails(self):
        state, api, _ = self.run_model(handles=False)
        self.assertEqual(api.calls, ['CLOSE_JOB'])
        self.assertEqual(state['exitCode'], 1)

    def test_returned_failure_does_not_control_partial_handles(self):
        state, api, _ = self.run_model('RETURNED_FAILURE', primary=('CREATE', 'RETURNED_FALSE'))
        self.assertEqual(api.calls, ['CLOSE_JOB'])
        self.assertEqual(state['exitCode'], 1)

    def test_not_attempted_closes_job_only(self):
        state, api, _ = self.run_model('NOT_ATTEMPTED', primary=('PREFLIGHT', 'DENIED'))
        self.assertEqual(api.calls, ['CLOSE_JOB'])
        self.assertEqual(state['exitCode'], 1)

    def test_job_close_is_never_exit_confirmation(self):
        for outcome in ('UNKNOWN', 'RETURNED_FAILURE', 'SUCCESS_CONFIRMED'):
            self.assertFalse(ownership(outcome, True, True)['jobCloseProvesExit'])

    def test_invalid_outcome_rejected(self):
        with self.assertRaises(ValueError):
            ownership('PID_ONLY')

    def test_clean_exit_cleanup_order(self):
        state, api, writer = self.run_model()
        self.assertEqual(api.calls, ['WAIT_OWN_PROCESS', 'CLOSE_THREAD', 'CLOSE_PROCESS', 'CLOSE_JOB'])
        self.assertEqual(state['exitCode'], 0)
        self.assertTrue(state['ownedExitConfirmed'])
        self.assertEqual(writer.before_write['closed'], ['THREAD', 'PROCESS', 'JOB'])
        self.assertEqual(state['status'], 'MODEL_CLEANUP_COMPLETE_ONLY')

    def test_assign_failure_uses_confirmed_unassigned_handle(self):
        state, api, _ = self.run_model(assigned=False, values={'WAIT_OWN_PROCESS': 'LIVE'}, primary=('ASSIGN', 'DENIED'))
        self.assertEqual(state['ownership']['state'], 'OWNED_UNASSIGNED')
        self.assertIn('TERMINATE_OWN_PROCESS', api.calls)
        self.assertTrue(state['ownedExitConfirmed'])
        self.assertEqual(state['firstFailure']['phase'], 'ASSIGN')
        self.assertEqual(state['exitCode'], 1)

    def test_live_child_termination_waited_once(self):
        state, api, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE'}, primary=('READY', 'TIMEOUT'))
        self.assertEqual(api.calls[:3], ['WAIT_OWN_PROCESS', 'TERMINATE_OWN_PROCESS', 'WAIT_AFTER_TERMINATE'])
        self.assertTrue(state['ownedExitConfirmed'])
        self.assertEqual(state['exitCode'], 1)

    def test_unexpected_live_child_cannot_become_success_after_cleanup(self):
        state, _, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE'})
        self.assertTrue(state['ownedExitConfirmed'])
        self.assertEqual(state['firstFailure']['code'], 'UNEXPECTED_LIVE_HELPER')
        self.assertEqual(state['exitCode'], 1)

    def test_terminate_failure_no_exit_claim(self):
        state, api, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE'},
            faults={'TERMINATE_OWN_PROCESS': OSError()}, primary=('READY', 'TIMEOUT'))
        self.assertFalse(state['ownedExitConfirmed'])
        self.assertNotIn('WAIT_AFTER_TERMINATE', api.calls)
        self.assertEqual(state['firstFailure'], {'phase': 'READY', 'code': 'TIMEOUT'})
        self.assertEqual(state['exitCode'], 1)

    def test_terminate_false_is_not_success(self):
        state, api, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE', 'TERMINATE_OWN_PROCESS': False})
        self.assertFalse(state['ownedExitConfirmed'])
        self.assertNotIn('WAIT_AFTER_TERMINATE', api.calls)
        self.assertEqual(state['exitCode'], 1)

    def test_unconfirmed_exit_still_releases_handles_without_success(self):
        state, _, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE', 'WAIT_AFTER_TERMINATE': 'LIVE'})
        self.assertFalse(state['ownedExitConfirmed'])
        self.assertEqual(state['closed'], ['THREAD', 'PROCESS', 'JOB'])
        self.assertEqual(state['exitCode'], 1)

    def test_unknown_wait_not_interpreted_as_exit(self):
        state, _, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'UNKNOWN'})
        self.assertFalse(state['ownedExitConfirmed'])
        self.assertEqual(state['exitCode'], 1)

    def test_writer_failure_after_cleanup_nonzero(self):
        state, _, writer = self.run_model(write_error=OSError())
        self.assertEqual(writer.before_write['closed'], ['THREAD', 'PROCESS', 'JOB'])
        self.assertFalse(state['receiptWritten'])
        self.assertEqual(state['firstFailure']['phase'], 'RECEIPT_WRITE')
        self.assertEqual(state['exitCode'], 1)

    def test_primary_secondary_cleanup_and_writer_are_separate(self):
        state, _, _ = self.run_model(primary=('RESUME', 'FAILED'),
            faults={'CLOSE_THREAD': OSError(), 'CLOSE_JOB': RuntimeError()}, write_error=ValueError())
        self.assertEqual(state['firstFailure'], {'phase': 'RESUME', 'code': 'FAILED'})
        self.assertEqual(len(state['secondaryErrors']), 3)
        self.assertEqual(len(state['cleanupErrors']), 2)
        self.assertEqual(state['exitCode'], 1)

    def test_base_exception_keeps_cleanup_and_original(self):
        state, _, _ = self.run_model(primary=('READY', 'INTERRUPTED'),
            faults={'CLOSE_THREAD': KeyboardInterrupt()}, write_error=SystemExit())
        self.assertEqual(state['firstFailure']['code'], 'INTERRUPTED')
        self.assertEqual(state['closed'], ['PROCESS', 'JOB'])
        self.assertEqual(state['exitCode'], 1)


def phase_test(phase):
    def test(self):
        state, api, _ = self.run_model(values={'WAIT_OWN_PROCESS': 'LIVE'}, primary=(phase, 'SYNTHETIC_FAILURE'))
        self.assertEqual(state['firstFailure'], {'phase': phase, 'code': 'SYNTHETIC_FAILURE'})
        self.assertTrue(state['ownedExitConfirmed'])
        self.assertEqual(state['exitCode'], 1)
        self.assertNotIn('CREATE', api.calls)
    return test


for phase in ('RESUME_API', 'RESUME_COUNT', 'BEFORE_SNAPSHOT', 'AFTER_SNAPSHOT', 'READY_TIMEOUT',
              'READY_MISMATCH', 'RELEASE_WRITE', 'EXIT_TIMEOUT', 'EARLY_EXIT', 'OBSERVER_MEMBERSHIP',
              'OBSERVER_IDENTITY', 'OBSERVER_WAIT'):
    setattr(LifecycleTests, 'test_primary_'+phase.lower(), phase_test(phase))


def cleanup_test(call):
    def test(self):
        state, _, _ = self.run_model(faults={call: OSError()})
        self.assertEqual(state['exitCode'], 1)
        self.assertEqual(state['firstFailure']['phase'], call)
        self.assertTrue(state['cleanupErrors'])
    return test


for call in ('WAIT_OWN_PROCESS', 'CLOSE_THREAD', 'CLOSE_PROCESS', 'CLOSE_JOB'):
    setattr(LifecycleTests, 'test_cleanup_failure_'+call.lower(), cleanup_test(call))


class StaticGateTests(unittest.TestCase):
    def test_execute_block_before_any_ctypes_or_runtime_work(self):
        tree = ast.parse(Path(__file__).with_name('g2_single_helper.py').read_text(encoding='utf-8'))
        execute = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'execute')
        self.assertEqual(ast.unparse(execute.body[0]), 'blocked = execution_gate()')
        guard = execute.body[1]
        self.assertEqual(ast.unparse(guard.test), "blocked['status'] == 'BLOCKED'")
        self.assertIsInstance(guard.body[-1], ast.Return)

    def test_create_dispatch_denied_before_native_call(self):
        tree = ast.parse(Path(__file__).with_name('g2_single_helper.py').read_text(encoding='utf-8'))
        cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == 'G2Api')
        call = next(n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name == 'call')
        self.assertEqual(ast.unparse(call.body[0].test), "name == 'CreateProcessW'")
        self.assertIsInstance(call.body[0].body[0], ast.Raise)

    def test_contract_has_no_imports_native_or_file_calls(self):
        tree = ast.parse(Path(__file__).with_name('g2_lifecycle_contract.py').read_text(encoding='utf-8'))
        self.assertFalse(any(isinstance(n, (ast.Import, ast.ImportFrom)) for n in ast.walk(tree)))
        names = {n.id for n in ast.walk(tree) if isinstance(n, ast.Name)}
        self.assertFalse(names & {'ctypes', 'subprocess', 'open', 'exec', 'eval', '__import__'})


class EvidenceResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.rows = []

    def startTest(self, test):
        super().startTest(test)
        self.rows.append({'case': test.id().split('.')[-1], 'result': 'STARTED'})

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
                               for cls in (LifecycleTests, StaticGateTests))
    # 원문 traceback/경로는 공개 JSON에 쓰지 않는다. 메모리 diagnostic만 유지한다.
    runner = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult)
    result = runner.run(suite)
    folder = Path(__file__).parent
    sources = [Path(__file__), folder/'g2_lifecycle_contract.py', folder/'g2_single_helper.py', folder/'check_g2_static.py']
    report = {'scope': 'PURE_G2_OWNERSHIP_MODEL_NOT_NATIVE_CONTROLLER', 'runId': args.run_id,
              'sourceCommit': args.source_commit, 'status': 'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL',
              'tests': result.testsRun, 'failures': len(result.failures), 'errors': len(result.errors),
              'skipped': len(result.skipped), 'cases': result.rows, 'g2ExecutionGate': execution_gate(),
              'sourceHashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sources},
              'pythonVersion': list(sys.version_info[:3]), 'dontWriteBytecode': sys.dont_write_bytecode,
              'g2ControllerImported': False, 'nativeCalls': 0, 'helperRuns': 0, 'junitRuns': 0,
              'g1Runs': 0, 'junit17': 'NOT_TESTED', 'cleanup': 'ONLY_FAKE_HANDLES_NO_OS_RESOURCES_CREATED'}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'tests': result.testsRun, 'failures': len(result.failures),
                      'errors': len(result.errors), 'rawSha256': hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
