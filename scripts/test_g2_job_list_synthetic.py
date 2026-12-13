"""생성 절차의 fake API 검증과 native 소스 AST 검사만 수행한다. G2/helper/native는 import하지 않는다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ast
import hashlib
import io
import json
from pathlib import Path
import unittest

from g2_job_list_contract import CREATE_FLAGS, EXPECTED_ABI, JOB_LIST_ATTRIBUTE, ContractError, descriptor, create_suspended
from g2_lifecycle_contract import execution_gate, cleanup_model
from g2_safety_contract import CooperativeBudget


def request():
    # 존재하지 않는 합성 경로 문자열이다. 파일 생성/조회는 하지 않는다.
    return descriptor('X:\\synthetic\\python.exe', 'X:\\synthetic\\g2_marker_helper.py', 'X:\\synthetic\\owned',
                      '1'*32, '2'*40, '3'*64, '4'*64, 22631, 1)


class FakeApi:
    def __init__(self, replies=None, faults=None, after_faults=None):
        self.replies, self.faults, self.after_faults = replies or {}, faults or {}, after_faults or {}
        self.calls, self.storage_live, self.initialized, self.updated = [], False, False, False
        self.job_open, self.process_open, self.thread_open = True, False, False
        self.budget = CooperativeBudget(0, lambda: 0)

    def step(self, name, default):
        self.calls.append(name)
        if name in self.faults:
            raise self.faults[name]
        return self.replies.get(name, default)

    def precheck(self, value):
        assert value['limits']['activeProcessLimit'] == 1
        assert value['limits']['jobMemoryLimitBytes'] == 512*1024**2
        assert value['flags'] == CREATE_FLAGS and value['inheritHandles'] is False
        return self.step('PRECHECK', dict(EXPECTED_ABI))

    def size_query(self):
        return self.step('SIZE_QUERY', {'ok': False, 'error': 122, 'bytes': 64})

    def allocate(self, size):
        result = self.step('ALLOCATE', True)
        assert 0 < size <= 65536
        self.storage_live = True
        return result

    def initialize(self, size):
        assert self.storage_live and self.job_open
        result = self.step('INITIALIZE', {'ok': True, 'error': None, 'bytes': size})
        self.initialized = result['ok'] is True
        if 'INITIALIZE' in self.after_faults:
            raise self.after_faults['INITIALIZE']
        return result

    def update(self):
        assert self.initialized and self.job_open
        result = self.step('UPDATE', {'ok': True, 'error': None})
        self.updated = result['ok'] is True
        return result

    def create(self, value):
        assert self.updated and self.storage_live and self.job_open
        assert value['jobHandleCount'] == 1 and value['attribute'] == JOB_LIST_ATTRIBUTE
        assert value['startupCb'] == 112
        result = self.step('CREATE', {'ok': True, 'error': None, 'handlesComplete': True})
        if result['ok'] and result['handlesComplete']:
            self.process_open = self.thread_open = True
        if 'CREATE' in self.after_faults:
            raise self.after_faults['CREATE']
        return result

    def membership(self):
        assert self.process_open and self.job_open
        return self.step('MEMBERSHIP', True)

    def delete(self):
        assert self.initialized and self.storage_live and self.job_open
        self.step('DELETE', None)
        self.initialized = False

    def release_storage(self):
        assert not self.initialized
        self.step('RELEASE_STORAGE', None)
        self.storage_live = False


class ProcedureTests(unittest.TestCase):
    def run_fake(self, **kwargs):
        api = FakeApi(**kwargs)
        result = create_suspended(api, request(), api.budget)
        self.assertEqual(len(api.calls), len(set(api.calls)), '단계 재시도는 없다.')
        self.assertFalse(set(api.calls) & {'ASSIGN', 'OPEN_PROCESS', 'RESUME', 'CREATE_JOB', 'CLOSE_JOB'})
        self.assertTrue(api.job_open, 'factory는 caller Job을 닫지 않는다.')
        return result, api

    def test_normal_sequence_retains_suspended_child_handle_lease(self):
        row, api = self.run_fake()
        self.assertEqual(api.calls, ['PRECHECK', 'SIZE_QUERY', 'ALLOCATE', 'INITIALIZE', 'UPDATE', 'CREATE',
                                     'MEMBERSHIP', 'DELETE', 'RELEASE_STORAGE'])
        self.assertEqual(row['status'], 'CREATED_SUSPENDED_LEASE_ONLY')
        self.assertTrue(row['confirmedHandleCustody'] and row['membershipVerified'])
        self.assertTrue(row['childCleanupRequired'])
        self.assertTrue(api.process_open and api.thread_open)
        self.assertFalse(api.storage_live)

    def test_confirmed_handle_owner_cleanup_follows_attribute_delete(self):
        row, api = self.run_fake()
        def owner_call(name):
            api.calls.append(name)
            if name == 'WAIT_OWN_PROCESS':
                return 'LIVE'
            if name == 'WAIT_AFTER_TERMINATE':
                return 'EXITED'
            if name == 'CLOSE_PROCESS':
                api.process_open = False
            if name == 'CLOSE_THREAD':
                api.thread_open = False
            if name == 'CLOSE_JOB':
                api.job_open = False
            return True
        closed = cleanup_model(owner_call, lambda value: None, 'SUCCESS_CONFIRMED', True,
                               row['confirmedHandleCustody'], ('OWNER_STOP', 'SYNTHETIC_ONLY'))
        self.assertTrue(closed['ownedExitConfirmed'])
        self.assertFalse(api.process_open or api.thread_open or api.job_open)
        self.assertLess(api.calls.index('DELETE'), api.calls.index('CLOSE_THREAD'))
        self.assertLess(api.calls.index('CLOSE_PROCESS'), api.calls.index('CLOSE_JOB'))

    def test_initialize_false_does_not_delete(self):
        row, api = self.run_fake(replies={'INITIALIZE': {'ok': False, 'error': 87, 'bytes': 64}})
        self.assertNotIn('DELETE', api.calls)
        self.assertTrue(row['storageReleased'])
        self.assertEqual(row['firstFailure']['phase'], 'INITIALIZE')

    def test_initialize_success_bad_size_still_deletes(self):
        row, api = self.run_fake(replies={'INITIALIZE': {'ok': True, 'error': None, 'bytes': 65}})
        self.assertIn('DELETE', api.calls)
        self.assertNotIn('CREATE', api.calls)
        self.assertEqual(row['status'], 'FAIL')

    def test_initialize_unknown_retains_buffer_without_invalid_delete(self):
        row, api = self.run_fake(after_faults={'INITIALIZE': KeyboardInterrupt()})
        self.assertEqual(row['attributeState'], 'INITIALIZATION_OUTCOME_UNKNOWN')
        self.assertTrue(api.storage_live)
        self.assertNotIn('DELETE', api.calls)
        self.assertFalse(row['storageReleased'])

    def test_update_false_deletes_initialized_list(self):
        row, api = self.run_fake(replies={'UPDATE': {'ok': False, 'error': 5}})
        self.assertIn('DELETE', api.calls)
        self.assertNotIn('CREATE', api.calls)
        self.assertEqual(row['replies']['update']['error'], 5)

    def test_create_false_deletes_without_adopting_partial_information(self):
        row, api = self.run_fake(replies={'CREATE': {'ok': False, 'error': 5, 'handlesComplete': True}})
        self.assertEqual(row['createOutcome'], 'RETURNED_FALSE')
        self.assertFalse(row['confirmedHandleCustody'])
        self.assertNotIn('MEMBERSHIP', api.calls)
        self.assertIn('DELETE', api.calls)
        self.assertEqual(row['replies']['create']['error'], 5)

    def test_success_with_incomplete_handles_keeps_cleanup_obligation(self):
        row, api = self.run_fake(replies={'CREATE': {'ok': True, 'error': None, 'handlesComplete': False}})
        self.assertEqual(row['createOutcome'], 'SUCCESS_RETURN_OBSERVED')
        self.assertTrue(row['childCleanupRequired'])
        self.assertFalse(row['confirmedHandleCustody'])
        self.assertNotIn('MEMBERSHIP', api.calls)

    def test_create_unknown_retains_storage_and_never_guesses_custody(self):
        row, api = self.run_fake(after_faults={'CREATE': KeyboardInterrupt()})
        self.assertTrue(api.process_open, 'fake만 성공 side effect를 알고 있고 driver는 모른다.')
        self.assertEqual(row['createOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertFalse(row['confirmedHandleCustody'])
        self.assertTrue(row['childCleanupRequired'])
        self.assertTrue(api.storage_live)
        self.assertFalse(row['deleteAttempted'])
        self.assertEqual(row['firstFailure']['type'], 'KeyboardInterrupt')
        self.assertEqual(row['cleanupErrors'][0]['phase'], 'DELETE_DEFERRED')

    def test_membership_false_retains_known_handle_custody_for_owner(self):
        row, api = self.run_fake(replies={'MEMBERSHIP': False})
        self.assertEqual(row['status'], 'FAIL')
        self.assertTrue(row['confirmedHandleCustody'])
        self.assertFalse(row['membershipVerified'])
        self.assertTrue(api.job_open)

    def test_update_false_error_not_overwritten_by_delete_failure(self):
        # FALSE가 확정된 Update의 정리와 반환 불명 보류를 구분한다.
        row, api = self.run_fake(replies={'UPDATE': {'ok': False, 'error': 5}}, faults={'DELETE': RuntimeError()})
        self.assertEqual(row['firstFailure']['phase'], 'UPDATE')
        self.assertEqual(row['cleanupErrors'][0]['phase'], 'DELETE')
        self.assertEqual(row['attributeState'], 'DELETE_OUTCOME_UNKNOWN')
        self.assertTrue(api.storage_live)
        self.assertFalse(row['storageReleased'])

    def test_delete_void_return_does_not_use_boolean_or_stale_error(self):
        row, _ = self.run_fake(replies={'DELETE': None})
        self.assertEqual(row['attributeState'], 'DELETE_RETURN_OBSERVED')
        self.assertTrue(row['storageReleased'])

    def test_delete_failure_does_not_lose_child_obligation(self):
        row, api = self.run_fake(faults={'DELETE': SystemExit()})
        self.assertEqual(row['status'], 'FAIL')
        self.assertTrue(row['confirmedHandleCustody'] and row['childCleanupRequired'])
        self.assertTrue(api.storage_live)
        self.assertEqual(row['firstFailure']['phase'], 'DELETE')

    def test_release_failure_is_not_creation_success(self):
        row, _ = self.run_fake(faults={'RELEASE_STORAGE': OSError()})
        self.assertEqual(row['status'], 'FAIL')
        self.assertEqual(row['firstFailure']['phase'], 'RELEASE_STORAGE')


def query_case(reply):
    def test(self):
        row, api = self.run_fake(replies={'SIZE_QUERY': reply})
        self.assertEqual(row['status'], 'FAIL')
        self.assertNotIn('INITIALIZE', api.calls)
        self.assertNotIn('CREATE', api.calls)
    return test


for name, value in {'success_unexpected': {'ok': True, 'error': 0, 'bytes': 64},
                    'wrong_error': {'ok': False, 'error': 5, 'bytes': 64},
                    'zero': {'ok': False, 'error': 122, 'bytes': 0},
                    'negative': {'ok': False, 'error': 122, 'bytes': -1},
                    'overflow': {'ok': False, 'error': 122, 'bytes': 2**64},
                    'large': {'ok': False, 'error': 122, 'bytes': 65537},
                    'bool': {'ok': False, 'error': 122, 'bytes': True}}.items():
    setattr(ProcedureTests, 'test_size_query_'+name, query_case(value))


def injected_case(phase):
    def test(self):
        row, _ = self.run_fake(faults={phase: RuntimeError()})
        self.assertEqual(row['status'], 'FAIL')
        self.assertEqual(row['firstFailure']['phase'], phase)
        self.assertFalse(row['unsafeFallback'])
    return test


for phase in ('PRECHECK', 'SIZE_QUERY', 'ALLOCATE', 'INITIALIZE', 'UPDATE', 'CREATE', 'MEMBERSHIP'):
    setattr(ProcedureTests, 'test_injection_'+phase.lower(), injected_case(phase))


class DescriptorTests(unittest.TestCase):
    def test_fixed_flags_and_bindings(self):
        row = request()
        self.assertEqual(row['flags'], 0x08080004)
        self.assertEqual(row['attribute'], 0x2000D)
        self.assertEqual(row['startupCb'], 112)
        self.assertIn('"-I" "-S" "-B"', row['command'])
        self.assertFalse(row['inheritHandles'])
        self.assertEqual(row['jobHandleCount'], 1)

    def test_build_and_affinity_fail_closed(self):
        args = ['X:\\s\\python.exe', 'X:\\s\\g2_marker_helper.py', 'X:\\s\\root', '1'*32, '2'*40, '3'*64, '4'*64]
        for build, affinity in ((19045, 1), (22631, 0), (22631, 3), (22631, 2**64)):
            with self.subTest(build=build, affinity=affinity), self.assertRaises(ContractError):
                descriptor(*args, build, affinity)

    def test_relative_or_shell_image_rejected(self):
        for image in ('python.exe', 'X:\\s\\cmd.exe', 'X:\\s\\python.exe"'):
            with self.subTest(image=image), self.assertRaises(ContractError):
                descriptor(image, 'X:\\s\\g2_marker_helper.py', 'X:\\s\\root', '1'*32, '2'*40, '3'*64, '4'*64, 22631, 1)


class StaticTests(unittest.TestCase):
    def setUp(self):
        self.native = ast.parse(Path(__file__).with_name('g2_job_list_native.py').read_text(encoding='utf-8'))
        self.controller = ast.parse(Path(__file__).with_name('g2_single_helper.py').read_text(encoding='utf-8'))

    def test_entry_block_before_backend_construction(self):
        method = next(n for n in self.native.body if isinstance(n, ast.FunctionDef) and n.name == 'try_create')
        self.assertEqual(ast.unparse(method.body[0]), 'blocked = execution_gate()')
        self.assertIsInstance(method.body[1].body[0], ast.Return)

    def test_native_constructor_and_dispatch_gate_first(self):
        cls = next(n for n in self.native.body if isinstance(n, ast.ClassDef))
        for name in ('__init__', 'invoke', 'query_class9'):
            method = next(n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name == name)
            self.assertEqual(ast.unparse(method.body[0]), 'deny_native()')

    def test_native_no_module_level_ctypes_import_or_execution(self):
        imports = [n for n in self.native.body if isinstance(n, (ast.Import, ast.ImportFrom))]
        self.assertEqual({n.module for n in imports}, {'g2_lifecycle_contract', 'g2_job_list_contract', 'g2_safety_contract'})
        self.assertTrue(all(isinstance(n, (ast.Expr, ast.ImportFrom, ast.FunctionDef, ast.ClassDef)) for n in self.native.body))
        self.assertTrue(all(isinstance(n.value, ast.Constant) for n in self.native.body if isinstance(n, ast.Expr)))

    def test_native_no_legacy_assign_reopen_shell_or_process_helpers(self):
        words = {n.id for n in ast.walk(self.native) if isinstance(n, ast.Name)}
        words |= {n.attr for n in ast.walk(self.native) if isinstance(n, ast.Attribute)}
        strings = {n.value for n in ast.walk(self.native) if isinstance(n, ast.Constant) and isinstance(n.value, str)}
        self.assertFalse((words | strings) & {'AssignProcessToJobObject', 'OpenProcess', 'Popen', 'spawn',
                                            'system', 'ResumeThread', 'TerminateProcess', 'CloseHandle'})

    def test_legacy_controller_create_and_assign_remain_denied(self):
        cls = next(n for n in self.controller.body if isinstance(n, ast.ClassDef) and n.name == 'G2Api')
        method = next(n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name == 'call')
        for index, name in ((0, 'CreateProcessW'), (1, 'AssignProcessToJobObject')):
            self.assertEqual(ast.unparse(method.body[index].test), "name == '"+name+"'")
            self.assertIsInstance(method.body[index].body[0], ast.Raise)
        self.assertEqual(execution_gate()['status'], 'BLOCKED')

    def test_startup_ex_and_void_delete_signature(self):
        classes = [n for n in ast.walk(self.native) if isinstance(n, ast.ClassDef)]
        extended = next(n for n in classes if n.name == 'StartupInfoEx')
        self.assertIn("('startup', StartupInfo)", ast.unparse(extended))
        self.assertIn("('attributes', C.c_void_p)", ast.unparse(extended))
        dictionaries = [n for n in ast.walk(self.native) if isinstance(n, ast.Dict)]
        signatures = next(n for n in dictionaries if any(isinstance(k, ast.Constant) and k.value == 'CreateProcessW' for k in n.keys))
        values = {k.value: v for k, v in zip(signatures.keys, signatures.values)}
        self.assertIsNone(values['DeleteProcThreadAttributeList'].elts[0].value)
        self.assertIn('C.WINFUNCTYPE', ast.unparse(self.native))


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
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls)
                               for cls in (ProcedureTests, DescriptorTests, StaticTests))
    result = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult).run(suite)
    folder = Path(__file__).parent
    sources = [Path(__file__), folder/'g2_job_list_contract.py', folder/'g2_job_list_native.py',
               folder/'g2_single_helper.py', folder/'g2_lifecycle_contract.py']
    report = {'schemaVersion': 1, 'scope': 'JOB_LIST_SHARED_PROCEDURE_FAKE_BACKEND_AND_AST_ONLY',
              'runId': args.run_id, 'sourceCommit': args.source_commit,
              'status': 'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL', 'tests': result.testsRun,
              'failures': len(result.failures), 'errors': len(result.errors), 'skipped': len(result.skipped),
              'cases': result.rows, 'pythonVersion': list(sys.version_info[:3]), 'dontWriteBytecode': sys.dont_write_bytecode,
              'hashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sources},
              'actualNativeAbi': 'NOT_TESTED', 'expectedWindowsX64Abi': EXPECTED_ABI,
              'g2ControllerImported': False, 'nativeAdapterImported': False, 'g2Gate': execution_gate(),
              'g2Runs': 0, 'helperRuns': 0, 'nativeCalls': 0, 'g1Runs': 0, 'jvmRuns': 0, 'junit17': 'NOT_TESTED',
              'cleanup': 'FAKE_HANDLES_ONLY_NO_OS_RESOURCES_CREATED'}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'tests': result.testsRun, 'failures': len(result.failures),
                      'errors': len(result.errors), 'rawSha256': hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
