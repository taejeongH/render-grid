"""OS/WinAPI/Job/실물 프로세스 없이 합성 버퍼와 오류 상태만 한 번 검증한다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ast
import builtins
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import time
import unittest

# 순수 모듈을 import할 때 금지된 OS helper/실행 의존성을 불러오면 즉시 실패한다.
original_import = builtins.__import__
imported_roots = []
FORBIDDEN = {'ctypes', 'subprocess', 'socket', 'windows_e2e_scope', 'windows_job_diagnostics', 'test_source_session_jupiter'}


def checked_import(name, *args, **kwargs):
    root = name.split('.')[0]
    imported_roots.append(root)
    if root in FORBIDDEN: raise AssertionError('순수 모듈이 금지된 OS/실행 의존성을 import했습니다.')
    return original_import(name, *args, **kwargs)


try:
    builtins.__import__ = checked_import
    import windows_job_model as model
finally:
    builtins.__import__ = original_import


def raw(*pids, assigned=None, listed=None):
    return struct.pack('<II', len(pids) if assigned is None else assigned,
                       len(pids) if listed is None else listed) + b''.join(struct.pack('<Q', pid) for pid in pids)


# 모든 숫자는 합성 PID다. 큰 listed는 헤더 숫자일 뿐 큰 배열을 만들지 않는다.
VECTORS = [
    ('one_pid', raw(101), 16, True, {}, True, True, True, [101]),
    ('two_pids', raw(101, 202), 24, True, {}, True, True, True, [101, 202]),
    ('empty_job', raw(), 8, True, {}, True, True, True, []),
    ('max_dword_pid', raw(0xffffffff), 16, True, {}, True, True, True, [0xffffffff]),
    ('short_return', raw(101), 7, True, {}, False, False, False, []),
    ('negative_return', raw(101), -1, True, {}, False, False, False, []),
    ('return_beyond_buffer', raw(101), 17, True, {}, False, False, False, []),
    ('partial_array', raw(101), 15, True, {}, False, False, False, []),
    ('empty_raw', b'', 0, True, {}, False, False, False, []),
    ('short_header', b'\x01'*7, 7, True, {}, False, False, False, []),
    ('huge_listed', raw(101, assigned=0xffffffff, listed=0xffffffff), 16, True, {}, False, False, False, []),
    ('array_beyond_64k', struct.pack('<II', 8192, 8192)+bytes(65528), 65536, True, {}, False, False, False, []),
    ('assigned_more', raw(101, assigned=2), 16, True, {}, True, False, False, [101]),
    ('assigned_less', raw(101, 202, assigned=1), 24, True, {}, True, False, False, [101, 202]),
    ('duplicate_pid', raw(101, 101), 24, True, {}, True, True, False, [101, 101]),
    ('zero_pid', raw(0), 16, True, {}, True, True, False, [0]),
    ('pid_above_dword', raw(0x100000000), 16, True, {}, True, True, False, [0x100000000]),
    ('failed_api_with_raw', raw(101), 16, False, {}, True, False, False, [101]),
    ('more_data_api', raw(101, assigned=2), 16, False, {'winerror': 234}, True, False, False, [101]),
    ('failed_no_return', bytes(16), 0, False, {'winerror': 5}, False, False, False, []),
    ('pointer32_mismatch', struct.pack('<III', 1, 1, 101), 12, True, {'pointer_bytes': 4}, False, False, False, []),
    ('pointer16_mismatch', raw(101), 16, True, {'pointer_bytes': 16}, False, False, False, []),
    ('dword64_mismatch', raw(101), 16, True, {'dword_bytes': 8}, False, False, False, []),
    ('offset_mismatch', raw(101)+bytes(8), 24, True, {'pid_offset': 16}, False, False, False, []),
    ('malformed_ff', b'\xff'*16, 16, True, {}, False, False, False, []),
    ('malformed_nonuniform', bytes(range(16)), 16, True, {}, False, False, False, []),
    ('return_dword_overflow', raw(101), 0x100000000, True, {}, False, False, False, []),
    ('boolean_return', raw(101), True, True, {}, False, False, False, []),
    ('non_bytes_input', bytearray(raw(101)), 16, True, {}, False, False, False, []),
]


class DecoderCases(unittest.TestCase):
    pass


def decoder_case(vector):
    def test(self):
        name, data, length, success, options, bounded, complete, allowed, pids = vector
        decoded = model.decode_pid_list(data, length, success, **options)
        self.assertEqual(bounded, decoded['bounded'])
        self.assertEqual(complete, decoded['complete'])
        self.assertEqual(pids, decoded['rawPids'])
        self.assertEqual(allowed, decoded['processQueriesAllowed'])
        self.assertEqual(allowed, model.process_queries_allowed(decoded))
        self.assertEqual(data[:8].hex() if isinstance(data, bytes) else '', decoded['rawHeaderHex'])
        if isinstance(data, bytes) and len(data) >= 8:
            self.assertEqual(struct.unpack_from('<II', data),
                             (decoded['numberOfAssignedProcesses'], decoded['numberOfProcessIdsInList']))
        else: self.assertIsNone(decoded['numberOfAssignedProcesses'])
        # 이 가짜 후속 조회는 메모리 list append뿐이다. 실제 OpenProcess를 호출하지 않는다.
        fake_queries = []
        if model.process_queries_allowed(decoded): fake_queries.extend(decoded['rawPids'])
        self.assertEqual(pids if allowed else [], fake_queries)
        if name in ('huge_listed', 'malformed_ff'):
            self.assertEqual(8 + 0xffffffff*8, decoded['requiredBytes'])
        if name == 'pointer32_mismatch': self.assertEqual(12, decoded['requiredBytes'])
        if 'winerror' in options: self.assertEqual(options['winerror'], decoded['winerror'])
        self.observed = {key: decoded[key] for key in ('bounded', 'complete', 'processQueriesAllowed',
                            'numberOfAssignedProcesses', 'numberOfProcessIdsInList', 'rawPids', 'requiredBytes')}
    return test


for vector in VECTORS:
    setattr(DecoderCases, 'test_decode_'+vector[0], decoder_case(vector))


def good_observation(pids=(101,), active=1):
    data = raw(*pids)
    return {'errors': [], 'pidList': model.decode_pid_list(data, len(data), True),
            'limitsAfter': {'layoutMatches': True}, 'accountingAfter': {'layoutMatches': True, 'activeProcesses': active}}


def state():
    return {'runId': 'SYNTHETIC', 'status': 'NOT_RUN', 'jobDiagnostics': []}


def throw(failure):
    raise failure


class StateCases(unittest.TestCase):
    def test_real_wrappers_reference_tested_model_without_import(self):
        folder = Path(__file__).parent
        diagnostic = ast.parse((folder/'windows_job_diagnostics.py').read_text(encoding='utf-8'))
        query = next(n for n in diagnostic.body if isinstance(n, ast.FunctionDef) and n.name == 'query_pid_list')
        self.assertEqual(1, sum(isinstance(n, ast.Call) and isinstance(n.func, ast.Name)
                                and n.func.id == 'decode_pid_list' for n in ast.walk(query)))
        self.assertEqual(1, sum(isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute)
                                and n.func.attr == 'QueryInformationJobObject' for n in ast.walk(query)))
        runner = ast.parse((folder/'test_source_session_jupiter.py').read_text(encoding='utf-8'))
        names = {n.func.id for n in ast.walk(runner) if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)}
        self.assertTrue({'capture_diagnostic', 'observation_is_acceptable', 'failure_state', 'run_cleanup_preserving'} <= names)

    def test_import_has_no_os_execution_dependency(self):
        self.assertFalse(set(imported_roots) & FORBIDDEN)
        self.assertTrue(sys.dont_write_bytecode)
        tree = ast.parse(Path(model.__file__).read_text(encoding='utf-8'))
        self.assertFalse(any(isinstance(n, ast.Import) and any(a.name.split('.')[0] in FORBIDDEN for a in n.names) for n in ast.walk(tree)))

    def test_normal_single_observation_accepted(self):
        self.assertTrue(model.observation_is_acceptable(good_observation()))

    def test_two_valid_pids_preserved_but_active1_action_denied(self):
        observed = good_observation((101, 202), 2)
        self.assertTrue(observed['pidList']['processQueriesAllowed'])
        self.assertFalse(model.observation_is_acceptable(observed))
        self.assertEqual([101, 202], observed['pidList']['rawPids'])

    def test_incomplete_missing_sections_fail_closed(self):
        for observed in ({}, {'pidList': {}}, {'diagnosticFailure': {'failureType': 'OSError'}}):
            self.assertFalse(model.observation_is_acceptable(observed))

    def test_layout_error_and_budget_failure_reject(self):
        for key in ('limitsAfter', 'accountingAfter'):
            observed = good_observation(); observed[key]['layoutMatches'] = False
            self.assertFalse(model.observation_is_acceptable(observed))
        self.assertFalse(model.observation_is_acceptable({'notQueried': 'TOTAL_TIME_BUDGET_REACHED'}))

    def test_failed_and_incomplete_decode_cannot_authorize(self):
        observed = good_observation()
        observed['pidList'] = model.decode_pid_list(raw(101), 15, True)
        self.assertFalse(model.observation_is_acceptable(observed))
        self.assertFalse(model.process_queries_allowed({'complete': True, 'rawPids': [101]}))

    def test_raw_and_legacy_difference_not_hidden(self):
        observed = good_observation(); legacy = {'pids': [101, 202], 'peakCommitBytes': 1, 'workingSetBytes': 2}
        combined = model.with_trigger_usage(observed, legacy)
        self.assertEqual([101], combined['pidList']['rawPids'])
        self.assertEqual([101, 202], combined['triggerUsage']['pids'])
        legacy['pids'].clear()
        self.assertEqual([101, 202], combined['triggerUsage']['pids'])
        self.assertNotIn('triggerUsage', observed)

    def test_primary_failure_is_immutable_and_not_overwritten(self):
        original = state(); first = model.failure_state(original, 'RESOURCE', 'RuntimeError')
        later = model.failure_state(first, 'LATER', 'OSError')
        self.assertEqual({'phase': 'RESOURCE', 'failureType': 'RuntimeError'}, later['primaryFailure'])
        self.assertEqual('NOT_RUN', original['status']); self.assertEqual('FAIL', later['status'])

    def test_anomaly_snapshot_is_first_and_deeply_preserved(self):
        observed = good_observation(); first = model.anomaly_state(state(), observed)
        observed['pidList']['rawPids'].clear()
        later = model.anomaly_state(first, {'replacement': True})
        self.assertEqual([101], later['firstJobAnomaly']['pidList']['rawPids'])

    def test_secondary_and_cleanup_cannot_replace_primary(self):
        first = model.failure_state(state(), 'RESOURCE', 'RuntimeError')
        later = model.failure_state(first, 'DIAGNOSTIC', 'OSError', 'secondary')
        later = model.failure_state(later, 'CLEANUP', 'ValueError', 'cleanup')
        self.assertEqual(first['primaryFailure'], later['primaryFailure'])
        self.assertEqual('OSError', later['secondaryDiagnosticErrors'][0]['failureType'])
        self.assertEqual('ValueError', later['cleanupFailures'][0]['failureType'])
        self.assertEqual('FAIL', later['status'])

    def test_fake_writer_success_cannot_mutate_first_snapshot(self):
        writes = []
        def write(payload): writes.append(deepcopy(payload)); payload['firstJobAnomaly'].clear()
        result = model.capture_diagnostic(state(), 'ANOMALY', good_observation, write, True)
        self.assertIsNone(result['failure']); self.assertEqual(1, len(writes))
        self.assertEqual([101], result['state']['firstJobAnomaly']['pidList']['rawPids'])

    def test_fake_snapshot_failure_stored_and_denied(self):
        result = model.capture_diagnostic(state(), 'QUERY', lambda: throw(OSError('합성 오류')), lambda payload: None, True)
        self.assertEqual('OSError', result['observation']['diagnosticFailure']['failureType'])
        self.assertFalse(model.observation_is_acceptable(result['observation']))
        self.assertEqual(result['observation'], result['state']['firstJobAnomaly'])

    def test_fake_writer_failure_keeps_original_exception(self):
        failure = OSError('합성 저장 실패')
        primary = model.failure_state(state(), 'RESOURCE', 'RuntimeError')
        result = model.capture_diagnostic(primary, 'WRITE', good_observation, lambda payload: throw(failure), True)
        self.assertIs(failure, result['failure'])
        self.assertEqual(primary['primaryFailure'], result['state']['primaryFailure'])
        self.assertEqual('OSError', result['state']['diagnosticWriteErrors'][0]['failureType'])
        self.assertEqual('FAIL', result['state']['status'])

    def test_unknown_complete_result_never_reclassified_pass(self):
        failed = model.failure_state(state(), 'FIRST', 'RuntimeError')
        result = model.capture_diagnostic(failed, 'LATER_OK', good_observation, lambda payload: None)
        self.assertEqual('FAIL', result['state']['status'])
        self.assertEqual(failed['primaryFailure'], result['state']['primaryFailure'])

    def test_snapshot_cap_preserves_first_anomaly(self):
        current = state()
        for index in range(14): current, observed = model.observation_state(current, str(index), {'index': index}, True)
        self.assertEqual(12, len(current['jobDiagnostics']))
        self.assertEqual(2, current['diagnosticSnapshotsDropped'])
        self.assertEqual(0, current['firstJobAnomaly']['index'])

    def test_cleanup_failure_rethrows_same_object_and_preserves_primary(self):
        current = model.failure_state(state(), 'RESOURCE', 'RuntimeError'); failure = OSError('합성 정리 실패')
        with self.assertRaises(OSError) as caught:
            model.run_cleanup_preserving(current, 'CLOSE', lambda: throw(failure))
        self.assertIs(failure, caught.exception)
        self.assertEqual('RESOURCE', current['primaryFailure']['phase'])
        self.assertEqual('FAIL', current['status'])

    def test_cleanup_only_failure_cannot_keep_pass(self):
        current = state(); current['status'] = 'PASS_NARROW_ONLY'
        with self.assertRaises(ValueError): model.run_cleanup_preserving(current, 'CLOSE', lambda: throw(ValueError('합성 오류')))
        self.assertEqual('FAIL', current['status']); self.assertEqual('CLOSE', current['primaryFailure']['phase'])

    def test_interrupt_and_system_exit_are_not_converted_to_success(self):
        for failure in (KeyboardInterrupt(), SystemExit(7)):
            with self.assertRaises(type(failure)) as caught:
                model.capture_diagnostic(state(), 'INTERRUPT', lambda: throw(failure), lambda payload: None)
            self.assertIs(failure, caught.exception)
            result = model.capture_diagnostic(state(), 'WRITE', good_observation, lambda payload: throw(failure))
            self.assertIs(failure, result['failure']); self.assertEqual('FAIL', result['state']['status'])


class EvidenceResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.cases = []

    def startTest(self, test):
        self.began = time.perf_counter()
        super().startTest(test)

    def record(self, test, status, failure_type=None):
        self.cases.append({'case': test.id().split('.')[-1], 'status': status, 'failureType': failure_type,
                           'elapsedMs': (time.perf_counter()-self.began)*1000,
                           'observed': getattr(test, 'observed', None)})

    def addSuccess(self, test): super().addSuccess(test); self.record(test, 'PASS_SYNTHETIC_ONLY')
    def addFailure(self, test, err): super().addFailure(test, err); self.record(test, 'FAIL', err[0].__name__)
    def addError(self, test, err): super().addError(test, err); self.record(test, 'ERROR', err[0].__name__)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--parent', type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch('[0-9a-f]{40}', args.source_commit) or not re.fullmatch('[0-9a-f]{32}', args.run_id):
        raise ValueError('실행 소스 또는 합성 run 식별자가 다릅니다.')
    root = args.parent/('job-model-'+args.run_id)
    root.mkdir(exist_ok=False)
    sources = [Path(__file__), Path(model.__file__), Path(__file__).parent/'windows_job_diagnostics.py',
               Path(__file__).parent/'test_source_session_jupiter.py']
    suite = unittest.TestSuite([unittest.defaultTestLoader.loadTestsFromTestCase(DecoderCases),
                               unittest.defaultTestLoader.loadTestsFromTestCase(StateCases)])
    discovered = suite.countTestCases()
    log = io.StringIO()
    started = time.perf_counter()
    result = unittest.TextTestRunner(stream=log, resultclass=EvidenceResult, failfast=True, verbosity=2).run(suite)
    elapsed = time.perf_counter()-started
    passed = result.wasSuccessful() and result.testsRun == discovered and elapsed <= 120
    report = {'schemaVersion': 1, 'runId': args.run_id, 'sourceCommit': args.source_commit,
              'kind': 'PURE_PYTHON_SYNTHETIC_ONLY', 'status': 'PASS_SYNTHETIC_ONLY' if passed else 'FAIL',
              'exitCode': 0 if passed else 1, 'pythonImplementation': sys.implementation.name,
              'pythonVersion': list(sys.version_info[:3]), 'dontWriteBytecode': sys.dont_write_bytecode,
              'sourceBinding': 'CONTROLLER_PINNED_NO_GIT_SUBPROCESS_IN_TEST',
              'sourceHashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sources},
              'discovered': discovered, 'testsRun': result.testsRun, 'failures': len(result.failures),
              'errors': len(result.errors), 'skipped': len(result.skipped), 'elapsedSeconds': elapsed,
              'cases': result.cases, 'decoderVectors': len(VECTORS), 'stateCases': discovered-len(VECTORS),
              'syntheticInputBytes': sum(len(v[1]) for v in VECTORS), 'syntheticMaxInputBytes': max(len(v[1]) for v in VECTORS),
              'payloadFileReadBytes': 0, 'osJobProbeRuns': 0, 'jvmRuns': 0, 'junitRuns': 0,
              'subprocessCallsInTest': 0, 'networkCallsInTest': 0, 'reruns': 0,
              'boundaryEvidence': 'IMPORT_GUARD_AND_SOURCE_REVIEW_NOT_OS_TELEMETRY',
              'controllerMode': 'ONE_PYTHON_TEST_PROCESS_NO_CHILDREN',
              'budgetPlan': {'hostBytes': 16*1024**2, 'logicalReadBytes': 16*1024**2, 'seconds': 120,
                             'existingJobActiveLimit': 1, 'existingJobMemoryBytes': 512*1024**2,
                             'existingJobCpuCores': 1, 'jobOrJavaInvoked': False},
              'jobLimitsTested': False, 'processRssBytes': None, 'cpuAffinityMeasured': None,
              'limitsUnchanged': True, 'newRuntimeResourcesCreated': 0,
              'cleanup': 'NO_OS_JOB_PROCESS_OR_FIXTURE_RESOURCES_CREATED',
              'priorFailureRun': '75af3dbad86c4788b9039c21064abf25', 'priorFailureReclassified': False}
    if not passed:
        raw_log = log.getvalue().encode('utf-8')
        (root/'unit-private.log').write_bytes(raw_log)
        report['privateLogSha256'] = hashlib.sha256(raw_log).hexdigest()
    payload = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    (root/'evidence.json').write_bytes(payload)
    print(json.dumps({'runId': args.run_id, 'status': report['status'], 'exitCode': report['exitCode'],
                      'testsRun': result.testsRun, 'discovered': discovered, 'rawSha256': hashlib.sha256(payload).hexdigest()}))
    return report['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
