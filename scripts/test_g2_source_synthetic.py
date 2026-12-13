"""합성 Git/파일/clock과 AST만 검증한다. 외부 수집기·G2/native/helper import·실행은 없다."""
import sys
sys.dont_write_bytecode = True
import argparse
import ast
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import re
import unittest
from unittest.mock import patch

import g2_source_contract as contract
from g2_controller_contract import run_controller
from test_g2_controller_synthetic import FakeOwner, ControllerTests, StaticTests
from test_g2_safety_review_synthetic import ReviewTests
from test_g2_budget_custody_synthetic import BudgetTests, CustodyTests, EvidenceResult
from check_g2_static import collect_checks, methods, analyze_calls


# 모듈을 import하지 않고 AST로만 읽은 결과다. native 실행 기록이 아니다.
RUNTIME_CALL_SCAN = {}


class SourceTests(unittest.TestCase):
    def setUp(self):
        self.files = {name: ('fake-byte:'+name).encode('ascii') for name in contract.SOURCE_FILES}
        self.g1 = {name: ('fake-g1:'+name).encode('ascii') for name in contract.G1_FILES}
        self.anchors = {name: contract.sha(raw) for name, raw in self.g1.items()}
        self.anchor_patch = patch.object(contract, 'G1_FILES', self.anchors)
        self.anchor_patch.start()
        self.addCleanup(self.anchor_patch.stop)
        manifest = {name: {'bytes': len(raw), 'sha256': contract.sha(raw)} for name, raw in self.files.items()}
        self.value = {'schemaVersion': 1, 'scope': 'EXTERNAL_GIT_SNAPSHOT_NOT_EXECUTION_APPROVAL',
            'runId': '1'*32, 'sourceCommit': '2'*40, 'headBefore': '2'*40, 'headAfter': '2'*40,
            'statusBefore': '', 'statusAfter': '', 'checkoutToken': '3'*64,
            'observedBeforeMs': 1000, 'observedAfterMs': 1010, 'expiresMs': 31000,
            'pythonSha256': '4'*64, 'windowsBuild': 22631, 'manifest': manifest,
            'manifestSha256': contract.manifest_digest(manifest), 'g1': self.anchors}
        self.context = dict(source='2'*40, run_id='1'*32, checkout_token='3'*64,
                            runtime_sha='4'*64, windows_build=22631, now_ms=1020)

    def invoke(self, *, value=None, raw=None, read_source=None, read_g1=None, **changes):
        raw = json.dumps(self.value if value is None else value, sort_keys=True).encode('utf-8') if raw is None else raw
        args = dict(self.context, expected_sha=contract.sha(raw), read_source=read_source or self.files.__getitem__,
                    read_g1=read_g1 or self.g1.__getitem__)
        args.update(changes)
        return contract.verify_source_evidence(raw, **args)

    def rejected(self, code, **kwargs):
        with self.assertRaises(contract.SourceEvidenceError) as caught:
            self.invoke(**kwargs)
        self.assertEqual(caught.exception.code, code)

    def test_valid_is_snapshot_only_never_execution_approval(self):
        row = self.invoke()
        self.assertEqual(row['sourceFileCount'], 11)
        self.assertEqual(row['readBytes'], 2*sum(map(len, list(self.files.values())+list(self.g1.values()))))
        self.assertFalse(row['executionAuthorized'])
        self.assertFalse(row['toctouEliminated'])
        self.assertFalse(row['loadedModuleOrDllAttestation'])
        self.assertEqual(row['manifest'], self.value['manifest'])

    def test_missing_safety_module_rejected(self):
        del self.value['manifest']['g2_safety_contract.py']
        self.rejected('MANIFEST_FILE_SET')

    def test_extra_manifest_file_rejected(self):
        self.value['manifest']['other.py'] = {'bytes': 1, 'sha256': '0'*64}
        self.rejected('MANIFEST_FILE_SET')

    def test_source_argument_forgery_rejected(self):
        self.rejected('HEAD_OR_SOURCE_OR_RUN_MISMATCH', source='9'*40)

    def test_run_replay_rejected(self):
        self.rejected('HEAD_OR_SOURCE_OR_RUN_MISMATCH', run_id='9'*32)

    def test_checkout_mismatch_rejected(self):
        self.rejected('ENVIRONMENT_BINDING', checkout_token='9'*64)

    def test_runtime_image_mismatch_rejected(self):
        self.rejected('ENVIRONMENT_BINDING', runtime_sha='9'*64)

    def test_build_mismatch_rejected(self):
        self.rejected('ENVIRONMENT_BINDING', windows_build=22632)

    def test_stale_at_deadline_rejected(self):
        self.rejected('STALE_OR_FUTURE_EVIDENCE', now_ms=31000)

    def test_future_evidence_rejected(self):
        self.rejected('STALE_OR_FUTURE_EVIDENCE', now_ms=1009)

    def test_ttl_extension_rejected(self):
        self.value['expiresMs'] = 31001
        self.rejected('STALE_OR_FUTURE_EVIDENCE')

    def test_missing_time_rejected(self):
        self.value['observedAfterMs'] = None
        self.rejected('TIME_UNKNOWN')

    def test_boolean_time_rejected(self):
        self.rejected('TIME_UNKNOWN', now_ms=True)

    def test_boolean_schema_rejected(self):
        self.value['schemaVersion'] = True
        self.rejected('EVIDENCE_SCOPE')

    def test_wrong_evidence_digest_rejected_before_reads(self):
        self.rejected('EVIDENCE_DIGEST', expected_sha='0'*64,
                      read_source=lambda _: self.fail('digest 거부 전 파일을 읽었습니다.'))

    def test_manifest_digest_mismatch_rejected(self):
        self.value['manifestSha256'] = '0'*64
        self.rejected('MANIFEST_DIGEST')

    def test_manifest_boolean_size_rejected(self):
        self.value['manifest']['g2_safety_contract.py']['bytes'] = True
        self.rejected('MANIFEST_VALUE')

    def test_missing_file_rejected(self):
        del self.files['g2_safety_contract.py']
        self.rejected('BOUND_FILE_UNREADABLE')

    def test_same_size_file_changed_after_preflight_rejected(self):
        data = self.files['g2_safety_contract.py']
        self.files['g2_safety_contract.py'] = b'X'+data[1:]
        self.rejected('SOURCE_CHANGED')

    def test_second_sweep_change_rejected(self):
        calls = {}
        def reader(name):
            calls[name] = calls.get(name, 0)+1
            data = self.files[name]
            return b'X'+data[1:] if name == 'g2_safety_contract.py' and calls[name] == 2 else data
        self.rejected('SOURCE_CHANGED', read_source=reader)

    def test_final_read_then_aba_is_explicitly_not_attested(self):
        # 관측 때마다 같은 byte를 반환한 뒤 변경된 상태는 callback만으로 검출 불가다.
        observed = []
        def reader(name):
            observed.append(name)
            return self.files[name]
        row = self.invoke(read_source=reader)
        self.files['g2_safety_contract.py'] = b'changed-after-last-read'
        self.assertEqual(len(observed), 2*len(contract.SOURCE_FILES))
        self.assertFalse(row['toctouEliminated'])
        self.assertFalse(row['executionAuthorized'])

    def test_empty_read_rejected(self):
        self.rejected('BOUND_FILE_BYTES', read_source=lambda _: b'')

    def test_reader_permission_error_rejected(self):
        def reader(_):
            raise PermissionError('합성 권한 오류')
        self.rejected('BOUND_FILE_UNREADABLE', read_source=reader)

    def test_g1_binding_forgery_rejected(self):
        self.value['g1'] = {name: '0'*64 for name in self.anchors}
        self.rejected('G1_BINDING')

    def test_g1_current_bytes_changed_rejected(self):
        self.g1[next(iter(self.g1))] = b'changed'
        self.rejected('G1_CHANGED')

    def test_duplicate_json_key_rejected(self):
        self.rejected('DUPLICATE_JSON_KEY', raw=b'{"schemaVersion":1,"schemaVersion":1}')

    def test_malformed_json_rejected(self):
        self.rejected('EVIDENCE_JSON', raw=b'{partial')

    def test_missing_evidence_rejected(self):
        self.rejected('EVIDENCE_BYTES', raw=b'')

    def test_nonmatching_scope_rejected(self):
        self.value['scope'] = 'PASS'
        self.rejected('EVIDENCE_SCOPE')

    def test_unrecognized_schema_rejected(self):
        self.value['trusted'] = True
        self.rejected('EVIDENCE_SCHEMA')

    def test_oversized_evidence_rejected(self):
        self.rejected('EVIDENCE_BYTES', raw=b' '*65537)

    def test_preflight_denial_prevents_setup_and_preserves_first_failure(self):
        verify = self.invoke
        self.context['now_ms'] = 31000
        class Owner(FakeOwner):
            def prepare(self, result):
                verify()
            def final_metadata(self, result):
                raise RuntimeError('합성 cleanup 오류')
        owner = Owner()
        row = run_controller(owner)
        self.assertEqual(row['status'], 'FAIL')
        self.assertEqual(row['firstFailure']['code'], 'STALE_OR_FUTURE_EVIDENCE')
        self.assertFalse(owner.job_open)
        self.assertIsNone(owner.creation_backend)
        self.assertTrue(row['secondaryErrors'])

    def test_change_before_creation_denies_backend_and_closes_empty_owned_job(self):
        verify, files = self.invoke, self.files
        class Owner(FakeOwner):
            def prepare(self, result):
                result['sourcePreflight'] = verify()
                super().prepare(result)
            def setup_job(self):
                verify()
                super().setup_job()
            def new_creation_backend(self):
                files['g2_safety_contract.py'] = b'changed'
                verify()
                return super().new_creation_backend()
        owner = Owner()
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['code'], 'SOURCE_CHANGED')
        self.assertIsNone(owner.creation_backend)
        self.assertFalse(row['resumed'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertEqual(row['exitCode'], 1)

    def test_expiry_before_creation_never_calls_backend(self):
        verify, context = self.invoke, self.context
        class Owner(FakeOwner):
            def prepare(self, result):
                result['sourcePreflight'] = verify()
                super().prepare(result)
            def new_creation_backend(self):
                context['now_ms'] = 31000
                verify()
                return super().new_creation_backend()
        owner = Owner()
        row = run_controller(owner)
        self.assertEqual(row['firstFailure']['code'], 'STALE_OR_FUTURE_EVIDENCE')
        self.assertIsNone(owner.creation_backend)
        self.assertEqual(row['exitCode'], 1)


def field_case(field, value, code):
    def test(self):
        self.value[field] = value
        self.rejected(code)
    return test


for field in ('headBefore', 'headAfter', 'sourceCommit'):
    setattr(SourceTests, 'test_wrong_'+field, field_case(field, '9'*40, 'HEAD_OR_SOURCE_OR_RUN_MISMATCH'))
for field in ('statusBefore', 'statusAfter'):
    setattr(SourceTests, 'test_dirty_'+field, field_case(field, ' M scripts/g2_safety_contract.py', 'DIRTY_OR_UNKNOWN_GIT_STATE'))


class SourceStaticTests(unittest.TestCase):
    import_assertions_reached = False

    def test_local_import_closure_and_collector_manifest_match(self):
        folder = Path(__file__).parent
        paths = {p.stem: p for p in folder.glob('*.py')}
        closure = set()
        def visit(name):
            if name in closure:
                return
            closure.add(name)
            tree = ast.parse(paths[name].read_text(encoding='utf-8'))
            for node in ast.walk(tree):
                if isinstance(node, ast.ImportFrom) and node.module in paths:
                    visit(node.module)
                if isinstance(node, ast.Import):
                    for alias in node.names:
                        if alias.name in paths:
                            visit(alias.name)
        visit('g2_single_helper')
        visit('g2_marker_helper')
        self.assertEqual({name+'.py' for name in closure}, set(contract.SOURCE_FILES)-{'prepare_g2_source_preflight.ps1'})
        ps = (folder/'prepare_g2_source_preflight.ps1').read_text(encoding='utf-8')
        block = ps.split('$files = @(', 1)[1].split(')', 1)[0]
        self.assertEqual(tuple(re.findall(r"'([^']+)'", block)), contract.SOURCE_FILES)
        self.assertIn('GIT_OPTIONAL_LOCKS', ps)
        self.assertIn('core.fsmonitor=false', ps)
        self.assertIn('core.untrackedCache=false', ps)
        self.assertNotRegex(ps, r'(?i)Start-Process|CreateProcess|AssignProcess|WinDLL|Invoke-Expression')

    def test_source_checks_before_native_and_no_git_subprocess_in_g2(self):
        folder = Path(__file__).parent
        runner = ast.parse((folder/'g2_single_helper.py').read_text(encoding='utf-8'))
        owner = methods(runner, 'G2ControllerOwner')
        prepare = ast.unparse(owner['prepare'])
        self.assertLess(prepare.index('self.source_checkpoint()'), prepare.index('G2Api('))
        self.assertLess(ast.unparse(owner['setup_job']).index('self.source_checkpoint()'),
                        ast.unparse(owner['setup_job']).index("'CreateJobObjectW'"))
        native = ast.parse((folder/'g2_job_list_native.py').read_text(encoding='utf-8'))
        invoke = ast.unparse(methods(native, 'NativeJobList')['invoke'])
        self.assertLess(invoke.index('self.source_guard()'), invoke.index('guarded_native('))
        for name in contract.SOURCE_FILES:
            if name.endswith('.py'):
                tree = ast.parse((folder/name).read_text(encoding='utf-8'))
                analysis = analyze_calls(tree)
                RUNTIME_CALL_SCAN[name] = analysis
                self.assertEqual(analysis['forbidden'], [], name)
        self.assertNotIn('g2_single_helper', sys.modules)
        self.assertNotIn('g2_job_list_native', sys.modules)
        self.assertNotIn('g2_marker_helper', sys.modules)
        type(self).import_assertions_reached = True


class CallScannerTests(unittest.TestCase):
    def test_original_system_variable_false_positive_reproduced(self):
        tree = ast.parse(Path(__file__).with_name('g1_empty_job.py').read_text(encoding='utf-8'))
        old_names = {n.id for n in ast.walk(tree) if isinstance(n, ast.Name)}
        old_names |= {n.attr for n in ast.walk(tree) if isinstance(n, ast.Attribute)}
        self.assertIn('system', old_names)
        self.assertFalse(analyze_calls(tree)['forbidden'])

    def test_dictionary_indirection_is_unresolved_not_safety_proof(self):
        row = analyze_calls(ast.parse("import os\ndispatch = {'runner': os.system}\ndispatch['runner']('x')"))
        self.assertTrue(row['unresolved'])
        self.assertFalse(row['completeSemanticProof'])
        # 컨테이너 값의 흐름까지 증명하지 않는다. 이 경우도 안전하다고 승인할 수 없다.
        self.assertFalse(row['forbidden'])

    def test_reassignment_cannot_erase_dangerous_alias(self):
        tree = ast.parse('import os\nrunner = os.system\nrunner = safe\nrunner("x")')
        self.assertTrue(analyze_calls(tree)['forbidden'])

    def test_analysis_bound_is_explicit_rejection(self):
        # 위험 namespace 유래의 무한 경로는 여전히 같은8회 상한으로 거부한다.
        row = analyze_calls(ast.parse('import os\nrunner = os\nrunner = runner.next\nrunner()'))
        self.assertTrue(row['aliasAnalysisTruncated'])
        self.assertTrue(row['forbidden'])


class AliasDomainTests(unittest.TestCase):
    def test_path_parent_data_does_not_enter_alias_domain(self):
        row = analyze_calls(ast.parse('item = path\nwhile item != item.parent:\n    item = item.parent'))
        self.assertEqual(row['forbidden'], [])
        self.assertFalse(row['aliasAnalysisTruncated'])
        self.assertEqual(row['trackedAliasCount'], 0)

    def test_actual_owner_path_walk_no_longer_hits_bound(self):
        tree = ast.parse(Path(__file__).with_name('g2_single_helper.py').read_text(encoding='utf-8'))
        row = analyze_calls(tree)
        self.assertEqual(row['forbidden'], [])
        self.assertFalse(row['aliasAnalysisTruncated'])
        self.assertEqual(row['aliasDomain'], 'DANGEROUS_NAMESPACE_OR_CALLABLE_ONLY')

    def test_imported_callable_result_is_not_namespace_alias(self):
        code = 'from pathlib import Path\nimport os\nitem = Path("x")\nitem = item.parent\npid = os.getpid()'
        row = analyze_calls(ast.parse(code))
        self.assertEqual(row['forbidden'], [])
        self.assertFalse(row['aliasAnalysisTruncated'])
        self.assertEqual(row['trackedAliasCount'], 1)

    def test_open_process_alias_from_unknown_receiver_is_rejected(self):
        row = analyze_calls(ast.parse('runner = kernel.OpenProcess\nrunner(0,False,1)'))
        self.assertTrue(row['forbidden'])

    def test_dangerous_callable_call_attribute_alias_is_rejected(self):
        row = analyze_calls(ast.parse('import os\nrunner = os.system.__call__\nrunner("x")'))
        self.assertTrue(row['forbidden'])

    def test_builtin_getattr_alias_and_subscript_chain_is_rejected(self):
        row = analyze_calls(ast.parse('import os as platform\nfrom builtins import getattr as access\na = platform.__dict__\nb = a["system"]\nrunner = b\nrunner("x")'))
        self.assertTrue(row['forbidden'])

    def test_unknown_returned_callable_is_unresolved(self):
        row = analyze_calls(ast.parse('make_callable()()'))
        self.assertFalse(row['forbidden'])
        self.assertTrue(row['unresolved'])
        self.assertFalse(row['completeSemanticProof'])

    def test_unknown_recursive_data_stays_unresolved_not_truncated(self):
        row = analyze_calls(ast.parse('runner = runner.next\nrunner()'))
        self.assertFalse(row['aliasAnalysisTruncated'])
        self.assertFalse(row['forbidden'])
        self.assertTrue(row['unresolved'])
        self.assertFalse(row['completeSemanticProof'])

    def test_dynamic_importlib_receiver_is_rejected(self):
        row = analyze_calls(ast.parse('import importlib as loader\ngetattr(loader,name)("x")'))
        self.assertTrue(row['forbidden'])


def call_case(code, forbidden):
    def test(self):
        row = analyze_calls(ast.parse(code))
        self.assertEqual(bool(row['forbidden']), forbidden, row)
        self.assertFalse(row['completeSemanticProof'])
    return test


# 코드는 문자열에서 AST로만 변환한다. eval/exec/import/프로세스 호출을 실행하지 않는다.
FORBIDDEN_CALL_CASES = {
    'bare_popen': 'Popen(["x"])',
    'os_system': 'import os\nos.system("x")',
    'module_alias': 'import os as platform\nplatform.system("x")',
    'from_alias': 'from os import system as runner\nrunner("x")',
    'assignment_alias': 'import os\nrunner = os.system\nrunner("x")',
    'alias_chain': 'import os as platform\na = platform\nb = a.system\nc = b\nc("x")',
    'attribute_chain': 'owner.platform.system("x")',
    'subprocess_alias': 'import subprocess as transport\ntransport.Popen(["x"])',
    'subprocess_run': 'import subprocess\nsubprocess.run(["x"])',
    'subprocess_from_alias': 'from subprocess import run as send\nsend(["x"])',
    'spawn': 'import os\nos.spawnv(0,"x",[])',
    'spawn_bare': 'spawn("x")',
    'multiprocessing': 'import multiprocessing as parallel\nparallel.Process(target=work)',
    'async_process': 'import asyncio\nasyncio.create_subprocess_exec("x")',
    'eval': 'eval("x")',
    'exec': 'exec("x")',
    'builtin_alias': 'import builtins as runtime\nrunner = runtime.eval\nrunner("x")',
    'eval_alias': 'runner = eval\nrunner("x")',
    'builtin_from': 'from builtins import exec as runner\nrunner("x")',
    'dynamic_import': '__import__("os")',
    'importlib': 'import importlib as loader\nloader.import_module("os")',
    'open_process': 'OpenProcess(0,False,1)',
    'open_process_attribute': 'kernel.OpenProcess(0,False,1)',
    'open_process_getattr': 'getattr(kernel,"OpenProcess")(0,False,1)',
    'system_getattr': 'import os\ngetattr(os,"system")("x")',
    'dynamic_os_getattr': 'import os\ngetattr(os, name)("x")',
    'getattr_alias': 'from builtins import getattr as access\nimport os\naccess(os,"system")("x")',
    'builtin_subscript': '__builtins__["eval"]("x")',
    'dynamic_builtin_subscript': '__builtins__[name]("x")',
    'open_process_dispatch': 'api.call("OpenProcess",0,False,1)',
    'open_process_export': 'C.WINFUNCTYPE(BOOL)(("OpenProcess",kernel))(1)',
    'open_process_subscript': 'functions["OpenProcess"](1)',
    'module_dict': 'import os\nos.__dict__["system"]("x")',
}
ALLOWED_DATA_CASES = {
    'affinity_variable': 'mask, system = C.c_size_t(), C.c_size_t()\nC.byref(system)',
    'data_names': 'system = 1\nPopen = 2\nOpenProcess = 3\nvalue = system',
    'attribute_data': 'value = metadata.system',
    'string_only': 'value = "os.system(ignored)"',
    'safe_os_call': 'import os\nos.getpid()',
    'safe_ctypes_call': 'C.c_size_t()',
    'ordinary_callback': 'runner = harmless\nrunner()',
}
for name, code in FORBIDDEN_CALL_CASES.items():
    setattr(CallScannerTests, 'test_reject_'+name, call_case(code, True))
for name, code in ALLOWED_DATA_CASES.items():
    setattr(CallScannerTests, 'test_allow_'+name, call_case(code, False))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls) for cls in
        (SourceTests, SourceStaticTests, CallScannerTests, AliasDomainTests, ControllerTests, StaticTests, ReviewTests, BudgetTests, CustodyTests))
    planned = suite.countTestCases()
    result = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult, failfast=True).run(suite)
    checks, paths = collect_checks()
    folder = Path(__file__).parent
    paths += [folder/name for name in contract.SOURCE_FILES]
    paths += [Path(__file__), folder/'check_g2_static.py', folder/'test_g2_controller_synthetic.py',
              folder/'test_g2_job_list_synthetic.py', folder/'test_g2_safety_review_synthetic.py',
              folder/'test_g2_budget_custody_synthetic.py']
    report = {'scope':'G2_SOURCE_PREFLIGHT_PURE_SYNTHETIC_ONLY', 'sourceCommit':args.source_commit,
        'runId':args.run_id, 'status':'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL',
        'tests':result.testsRun, 'failures':len(result.failures), 'errors':len(result.errors), 'skipped':len(result.skipped),
        'plannedTests':planned, 'notRun':planned-result.testsRun,
        'uniqueExecutedCaseCount':len({row['case'] for row in result.rows}),
        'cases':result.rows, 'astChecks':checks, 'sourceManifestNames':contract.SOURCE_FILES,
        'runtimeCallScan':RUNTIME_CALL_SCAN, 'importAbsenceAssertionsReached':SourceStaticTests.import_assertions_reached,
        'forbiddenCallCounterexamples':len(FORBIDDEN_CALL_CASES), 'allowedDataCounterexamples':len(ALLOWED_DATA_CASES),
        'aliasDomainCasesExecuted':sum('.AliasDomainTests.' in row['case'] for row in result.rows),
        'legacyRegressionExpected':178,
        'legacyRegressionExecuted':sum(any('.'+cls+'.' in row['case'] for cls in
            ('ControllerTests','StaticTests','ReviewTests','BudgetTests','CustodyTests')) for row in result.rows),
        'hashes':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
        'pythonVersion':list(sys.version_info[:3]), 'dontWriteBytecode':sys.dont_write_bytecode,
        'runtimeExecutableSha256':hashlib.sha256(Path(sys.executable).read_bytes()).hexdigest(),
        'g2Runs':0, 'nativeCalls':0, 'g1Runs':0, 'helperRuns':0, 'jvmRuns':0, 'junitRuns':0,
        'collectorExecuted':False,
        'nativeModulesImported':any(name in sys.modules for name in ('g2_single_helper','g2_job_list_native','g2_marker_helper')),
        'g2Execution':'BLOCKED',
        'fakeG1AnchorsInSourceCasesOnly':True, 'runtimeOrDllAttested':False, 'toctouEliminated':False}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status':report['status'],'tests':result.testsRun,'failures':len(result.failures),
        'errors':len(result.errors),'skipped':len(result.skipped),'astChecks':len(checks),
        'astPassed':sum(checks.values()),'rawSha256':hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
