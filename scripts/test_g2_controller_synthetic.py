"""실제 공유 orchestration을 fake IO로만 실행한다. G2/native/helper 모듈 import는 없다."""
import sys

sys.dont_write_bytecode = True
import argparse
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import struct
import unittest

from g2_controller_contract import run_controller
from test_g2_job_list_synthetic import FakeApi, request
from windows_job_model import decode_pid_list
from check_g2_static import collect_checks
from g2_safety_contract import CustodyLease


class CreationFake(FakeApi):
    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.last_create = 'NOT_ATTEMPTED'
        self.bridge_interrupt = False
        self.process_handle, self.thread_handle = 1001, 1002

    def create(self, value):
        self.last_create = 'UNKNOWN_NATIVE_BOUNDARY'
        result = super().create(value)
        self.last_create = 'SUCCESS_RETURN_OBSERVED' if result['ok'] else 'RETURNED_FALSE'
        if self.bridge_interrupt:
            raise KeyboardInterrupt()
        return result


class FakeOwner:
    origin = 'FAKE'

    def __init__(self, faults=None, changes=None, factory=None):
        self.faults, self.changes = faults or {}, changes or {}
        self.backend = factory or CreationFake()
        self.budget = self.backend.budget
        self.creation_backend = None
        self.affinity, self.request = 1, request()
        self.pid, self.creation, self.job_open, self.exited, self.terminated = 77, None, False, False, False
        self.calls, self.writes, self.close_attempts = [], {}, []
        self.resume_value = 1
        self.pinned = None
        self.receipt = None

    def step(self, name):
        self.calls.append(name)
        if name in self.faults:
            raise self.faults[name]

    def prepare(self, result):
        self.step('PREPARE')
        result.update(runId=self.request['runId'], sourceCommit=self.request['sourceCommit'])

    def setup_job(self):
        self.job_open = True
        self.step('SETUP_JOB')

    def new_creation_backend(self):
        self.step('NEW_BACKEND')
        assert self.creation_backend is None
        self.creation_backend = self.backend
        return self.backend

    def custody(self):
        self.step('CUSTODY')
        backend = self.creation_backend
        confirmed = bool(backend and backend.last_create == 'SUCCESS_RETURN_OBSERVED'
                         and backend.process_open and backend.thread_open)
        return {'confirmed': confirmed, 'pid': self.pid if confirmed else None,
                'createOutcome': backend.last_create if backend else 'NOT_ATTEMPTED',
                '_lease': CustodyLease(backend, backend.process_handle, backend.thread_handle, self.pid) if confirmed else None}

    def lease_current(self, lease):
        self.step('LEASE_CURRENT')
        return self.lease_identity(lease) and not set(self.close_attempts) & {'thread', 'process'}

    def lease_identity(self, lease):
        return (isinstance(lease, CustodyLease) and lease.valid_values() and lease.backend is self.creation_backend
                and self.creation_backend.last_create == 'SUCCESS_RETURN_OBSERVED'
                and (lease.process, lease.thread, lease.pid) == (self.backend.process_handle, self.backend.thread_handle, self.pid))

    def limits(self):
        return {'queryFailure': None, 'returnLengthBytes': 144, 'expectedBytes': 144, 'flags': 0x2218,
                'activeProcessLimit': 1, 'jobMemoryLimitBytes': 512*1024**2, 'affinityMask': 1, 'peakJobCommitBytes': 0}

    def accounting(self, phase):
        return {'queryFailure': None, 'returnLengthBytes': 48, 'expectedBytes': 48,
                'totalProcesses': 0 if phase == 'FRESH_EMPTY' else 1,
                'activeProcesses': 0 if phase in ('FRESH_EMPTY', 'EXIT_WITH_HANDLE', 'AFTER_HANDLES') else 1,
                'totalTerminatedProcesses': 0}

    def snapshot(self, phase):
        self.step('SNAPSHOT_'+phase)
        pids = [] if phase in ('FRESH_EMPTY', 'AFTER_HANDLES') else [self.pid]
        raw = struct.pack('<II', len(pids), len(pids))+b''.join(struct.pack('<Q', p) for p in pids)
        row = {'phase': phase, 'atomicSnapshot': False, 'pidList': decode_pid_list(raw, len(raw), True)}
        if phase == 'AFTER_HANDLES':
            row.update(accounting=self.accounting(phase), limits=self.limits())
        else:
            row.update(accountingBefore=self.accounting(phase), accountingAfter=self.accounting(phase),
                       limitsBefore=self.limits(), limitsAfter=self.limits())
        if phase not in ('FRESH_EMPTY', 'AFTER_HANDLES'):
            exited = phase == 'EXIT_WITH_HANDLE'
            row['actor'] = {'pid': self.pid, 'inOwnedJob': True, 'imageMatchesExpected': True,
                            'creationFileTime': 100, 'waitBefore': 0 if exited else 258,
                            'waitAfter': 0 if exited else 258, 'exitCode': 0 if exited else 259,
                            'exitTimeValid': exited, 'exitFileTime': 200 if exited else None}
        if phase in self.changes:
            self.changes[phase](row)
        return row, None

    def write(self, name, value):
        self.step('WRITE_'+name)
        self.writes[name] = deepcopy(value)

    def resume(self):
        self.step('RESUME')
        return self.resume_value

    def binding(self):
        return {'runId': self.request['runId'], 'sourceCommit': self.request['sourceCommit'], 'pid': self.pid,
                'pythonSha256': self.request['pythonSha256'], 'helperSha256': self.request['helperSha256']}

    def ready(self):
        self.step('READY')
        value = {**self.binding(), 'phase': 'READY', 'runtimeFlags': {'isolated': True, 'noSite': True, 'noBytecode': True}}
        if 'READY' in self.changes:
            self.changes['READY'](value)
        return value

    def release(self):
        self.step('RELEASE')
        self.writes['release.json'] = self.binding()
        return True

    def wait_exit(self, cleanup, lease=None):
        if lease is not None:
            assert self.lease_identity(lease)
        self.step('CLEANUP_EXIT_WAIT' if cleanup else 'EXIT_WAIT')
        self.exited = True
        return True

    def wait_now(self, lease=None):
        if lease is not None:
            assert self.lease_identity(lease)
        self.step('CLEANUP_WAIT')
        return 0 if self.exited else 258

    def helper_result(self):
        self.step('HELPER_RESULT')
        value = {**self.binding(), 'phase': 'RELEASED'}
        if 'HELPER_RESULT' in self.changes:
            self.changes['HELPER_RESULT'](value)
        return value

    def terminate(self, lease):
        assert self.lease_identity(lease)
        self.step('TERMINATE')
        self.terminated = True

    def exit_code(self, lease):
        assert self.lease_identity(lease)
        self.step('CLEANUP_EXIT_CODE')
        return 137 if self.terminated else 0

    def close_child_handle(self, role, lease):
        assert self.lease_identity(lease)
        assert role not in self.close_attempts
        self.close_attempts.append(role)
        self.step('CLOSE_'+role.upper())
        setattr(self.backend, role+'_open', False)

    def has_creation_backend(self):
        self.step('BACKEND_CUSTODY')
        return self.creation_backend is not None

    def has_job(self):
        self.step('JOB_CUSTODY')
        return self.job_open

    def pin_references(self):
        self.step('PIN_REFERENCES')
        self.pinned = self.creation_backend
        return True

    def helper_files(self, result):
        self.step('HELPER_FILES')

    def close_job(self):
        self.close_attempts.append('job')
        self.step('CLOSE_JOB')
        self.job_open = False

    def final_metadata(self, result):
        self.step('FINAL_METADATA')
        result['fakeCallSequence'] = list(self.calls)

    def write_receipt(self, result):
        self.step('RECEIPT')
        self.receipt = deepcopy(result)
        return hashlib.sha256(json.dumps(result, sort_keys=True).encode()).hexdigest()

    def check_final_deadline(self):
        self.step('FINAL_DEADLINE')


class ControllerTests(unittest.TestCase):
    def exercise(self, owner):
        row = run_controller(owner)
        for call in ('RESUME', 'RELEASE', 'TERMINATE', 'CLOSE_THREAD', 'CLOSE_PROCESS', 'CLOSE_JOB', 'RECEIPT'):
            self.assertLessEqual(owner.calls.count(call), 1, call)
        self.assertLessEqual(owner.backend.calls.count('CREATE'), 1)
        self.assertFalse(set(owner.calls+owner.backend.calls) & {'OpenProcess', 'ASSIGN', 'Popen', 'SPAWN'})
        return row

    def test_normal_full_shared_sequence(self):
        owner = FakeOwner()
        row = self.exercise(owner)
        self.assertEqual(row['exitCode'], 0)
        self.assertEqual(row['status'], 'PASS_SYNTHETIC_ONLY')
        self.assertEqual(row['firstFailure'], None)
        self.assertTrue(row['receiptFinalized'])
        self.assertEqual([r['phase'] for r in row['snapshots']],
                         ['FRESH_EMPTY', 'SUSPENDED', 'POST_RESUME', 'EXIT_WITH_HANDLE', 'AFTER_HANDLES'])
        self.assertLess(owner.calls.index('CLOSE_PROCESS'), owner.calls.index('SNAPSHOT_AFTER_HANDLES'))
        self.assertLess(owner.calls.index('CLOSE_JOB'), owner.calls.index('RECEIPT'))
        self.assertFalse(owner.job_open or owner.backend.process_open or owner.backend.thread_open)
        self.assertTrue(owner.receipt['cleanup']['jobHandleClosed'])

    def test_factory_false_never_resumes_or_controls_partial_handles(self):
        owner = FakeOwner(factory=CreationFake(replies={'CREATE': {'ok': False, 'error': 5, 'handlesComplete': True}}))
        row = self.exercise(owner)
        self.assertEqual(row['creation']['createOutcome'], 'RETURNED_FALSE')
        self.assertNotIn('RESUME', owner.calls)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_factory_incomplete_handles_no_guessed_control(self):
        owner = FakeOwner(factory=CreationFake(replies={'CREATE': {'ok': True, 'error': None, 'handlesComplete': False}}))
        row = self.exercise(owner)
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertTrue(row['cleanup']['referencesPinned'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_unknown_create_retains_backend_and_open_job(self):
        owner = FakeOwner(factory=CreationFake(after_faults={'CREATE': KeyboardInterrupt()}))
        row = self.exercise(owner)
        self.assertEqual(row['creation']['createOutcome'], 'UNKNOWN_NATIVE_BOUNDARY')
        self.assertIs(owner.pinned, owner.backend)
        self.assertTrue(owner.backend.storage_live)
        self.assertNotIn('CLOSE_JOB', owner.calls)
        self.assertTrue(owner.job_open)
        self.assertTrue(row['cleanup']['jobCloseDeferred'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertEqual(row['firstFailure']['type'], 'KeyboardInterrupt')

    def test_unknown_factory_receipt_cannot_gain_authority_in_finally(self):
        backend = CreationFake()
        backend.bridge_interrupt = True
        owner = FakeOwner(factory=backend)
        row = self.exercise(owner)
        self.assertTrue(row['cleanup']['custody']['confirmed'])
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertNotIn('CLOSE_PROCESS', owner.calls)
        self.assertFalse(row['cleanup']['initialLeaseAvailable'])
        self.assertNotIn('RESUME', owner.calls)
        self.assertEqual(row['exitCode'], 1)
        self.assertTrue(row['cleanup']['referencesPinned'])

    def test_delete_unknown_keeps_reference_even_after_exit(self):
        owner = FakeOwner(factory=CreationFake(faults={'DELETE': RuntimeError()}))
        row = self.exercise(owner)
        self.assertTrue(owner.backend.storage_live)
        self.assertIs(owner.pinned, owner.backend)
        self.assertEqual(row['firstFailure']['phase'], 'DELETE')
        self.assertNotIn('RESUME', owner.calls)
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertNotIn('CLOSE_JOB', owner.calls)
        self.assertTrue(owner.job_open)

    def test_initialize_unknown_keeps_storage_and_open_job(self):
        owner = FakeOwner(factory=CreationFake(after_faults={'INITIALIZE': KeyboardInterrupt()}))
        row = self.exercise(owner)
        self.assertEqual(row['creation']['attributeState'], 'INITIALIZATION_OUTCOME_UNKNOWN')
        self.assertTrue(owner.backend.storage_live)
        self.assertIs(owner.pinned, owner.backend)
        self.assertNotIn('CLOSE_JOB', owner.calls)
        self.assertTrue(owner.job_open)
        self.assertNotIn('CREATE', owner.backend.calls)
        self.assertNotIn('TERMINATE', owner.calls)

    def test_pin_failure_cannot_turn_unknown_cleanup_into_success(self):
        owner = FakeOwner(factory=CreationFake(after_faults={'CREATE': KeyboardInterrupt()}),
                          faults={'PIN_REFERENCES': RuntimeError()})
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['type'], 'KeyboardInterrupt')
        self.assertFalse(row['cleanup']['referencesPinned'])
        self.assertTrue(row['cleanup']['jobCloseDeferred'])
        self.assertNotIn('CLOSE_JOB', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_confirmed_false_released_attributes_may_close_job(self):
        owner = FakeOwner(factory=CreationFake(replies={'CREATE': {'ok': False, 'error': 5, 'handlesComplete': False}}))
        row = self.exercise(owner)
        self.assertTrue(row['creation']['storageReleased'])
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertNotIn('TERMINATE', owner.calls)
        self.assertEqual(row['exitCode'], 1)

    def test_ready_wrong_marker_cannot_release(self):
        owner = FakeOwner(changes={'READY': lambda value: value.update(runId='9'*32)})
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['code'], 'HELPER_BINDING_MISMATCH')
        self.assertNotIn('RELEASE', owner.calls)

    def test_wrong_result_binding_never_becomes_complete(self):
        owner = FakeOwner(changes={'HELPER_RESULT': lambda value: value.update(sourceCommit='9'*40)})
        row = self.exercise(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertFalse(row['normalSequenceComplete'])
        self.assertEqual(row['firstFailure']['code'], 'HELPER_BINDING_MISMATCH')

    def test_cleanup_exit_timeout_is_not_job_close_success(self):
        owner = FakeOwner(faults={'READY': TimeoutError(), 'CLEANUP_EXIT_WAIT': TimeoutError()})
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['phase'], 'READY')
        self.assertTrue(row['cleanup']['jobHandleClosed'])
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertTrue(row['cleanup']['referencesPinned'])
        self.assertEqual(row['exitCode'], 1)

    def test_pid2_first_anomaly_before_cleanup_and_writer_failure(self):
        def change(row):
            raw = struct.pack('<IIQQ', 2, 2, 77, 88)
            row['pidList'] = decode_pid_list(raw, len(raw), True)
        owner = FakeOwner(changes={'POST_RESUME': change}, faults={'WRITE_running.json': OSError()})
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['code'], 'UNEXPECTED_JOB_MEMBER_LIST')
        self.assertEqual(row['firstAnomaly']['pidList']['rawPids'], [77, 88])
        self.assertEqual(row['firstAnomaly']['phase'], 'POST_RESUME')
        self.assertNotIn('READY', owner.calls)
        self.assertTrue(any(r['phase'] == 'SNAPSHOT_WRITE' for r in row['secondaryErrors']))
        self.assertTrue(row['cleanup']['ownedHelperExitConfirmed'])

    def test_resume_count_mismatch_no_second_resume(self):
        owner = FakeOwner()
        owner.resume_value = 2
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['code'], 'UNEXPECTED_SUSPEND_COUNT')
        self.assertNotIn('READY', owner.calls)
        self.assertIn('TERMINATE', owner.calls)

    def test_normal_receipt_late_deadline_failure_invalidates_sha(self):
        owner = FakeOwner(faults={'FINAL_DEADLINE': TimeoutError()})
        row = self.exercise(owner)
        self.assertIsNotNone(owner.receipt)
        self.assertFalse(row['receiptFinalized'])
        self.assertIsNone(row['receiptSha256'])
        self.assertEqual(row['exitCode'], 1)

    def test_primary_handshake_and_multiple_cleanup_errors_retained(self):
        owner = FakeOwner(faults={'READY': TimeoutError(), 'TERMINATE': OSError(), 'CLOSE_THREAD': RuntimeError(),
                                  'CLOSE_JOB': OSError(), 'RECEIPT': ValueError()})
        row = self.exercise(owner)
        self.assertEqual(row['firstFailure']['phase'], 'READY')
        self.assertFalse(row['cleanup']['ownedHelperExitConfirmed'])
        self.assertFalse(row['receiptFinalized'])
        self.assertGreaterEqual(len(row['cleanupErrors']), 3)
        self.assertIn('CLOSE_PROCESS', owner.calls)
        self.assertEqual(row['exitCode'], 1)


def phase_case(phase):
    def test(self):
        owner = FakeOwner(faults={phase: RuntimeError()})
        row = self.exercise(owner)
        self.assertEqual(row['status'], 'FAIL')
        self.assertEqual(row['exitCode'], 1)
        self.assertIsNotNone(row['firstFailure'])
        if phase in ('READY', 'RELEASE', 'EXIT_WAIT'):
            self.assertEqual(row['firstFailure']['phase'], phase)
    return test


for phase in ('PREPARE', 'SETUP_JOB', 'NEW_BACKEND', 'SNAPSHOT_FRESH_EMPTY', 'WRITE_empty.json',
              'SNAPSHOT_SUSPENDED', 'WRITE_suspended.json', 'RESUME', 'SNAPSHOT_POST_RESUME', 'WRITE_running.json',
              'READY', 'RELEASE', 'EXIT_WAIT', 'SNAPSHOT_EXIT_WITH_HANDLE', 'HELPER_RESULT',
              'CUSTODY', 'CLEANUP_WAIT', 'CLEANUP_EXIT_CODE', 'CLOSE_THREAD', 'CLOSE_PROCESS', 'CLOSE_JOB',
              'BACKEND_CUSTODY', 'JOB_CUSTODY', 'HELPER_FILES', 'SNAPSHOT_AFTER_HANDLES', 'WRITE_after-handles.json',
              'FINAL_METADATA', 'RECEIPT'):
    setattr(ControllerTests, 'test_fault_'+phase.lower().replace('.', '_').replace('-', '_'), phase_case(phase))


def factory_case(stage):
    def test(self):
        owner = FakeOwner(factory=CreationFake(faults={stage: RuntimeError()}))
        row = self.exercise(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertEqual(row['firstFailure']['phase'], stage)
        self.assertNotIn('RESUME', owner.calls)
    return test


for stage in ('PRECHECK', 'SIZE_QUERY', 'ALLOCATE', 'INITIALIZE', 'UPDATE', 'CREATE', 'MEMBERSHIP', 'DELETE', 'RELEASE_STORAGE'):
    setattr(ControllerTests, 'test_factory_fault_'+stage.lower(), factory_case(stage))


def snapshot_case(name, phase, edit):
    def test(self):
        owner = FakeOwner(changes={phase: edit})
        row = self.exercise(owner)
        self.assertEqual(row['exitCode'], 1)
        self.assertEqual(row['firstAnomaly']['phase'], phase)
        self.assertEqual(row['firstFailure']['phase'], phase)
    return test


for name, phase, edit in (
    ('accounting_length', 'POST_RESUME', lambda r: r['accountingBefore'].update(returnLengthBytes=47)),
    ('accounting_two', 'POST_RESUME', lambda r: r['accountingAfter'].update(activeProcesses=2)),
    ('limits_length', 'SUSPENDED', lambda r: r['limitsAfter'].update(returnLengthBytes=143)),
    ('membership', 'POST_RESUME', lambda r: r['actor'].update(inOwnedJob=False)),
    ('creation', 'POST_RESUME', lambda r: r['actor'].update(creationFileTime=101)),
    ('image', 'SUSPENDED', lambda r: r['actor'].update(imageMatchesExpected=False)),
    ('exit_time_live', 'SUSPENDED', lambda r: r['actor'].update(exitTimeValid=True)),
    ('exit_time_missing', 'EXIT_WITH_HANDLE', lambda r: r['actor'].update(exitTimeValid=False)),
    ('after_accounting_transient', 'AFTER_HANDLES', lambda r: r['accounting'].update(activeProcesses=1)),
):
    setattr(ControllerTests, 'test_snapshot_'+name, snapshot_case(name, phase, edit))


class StaticTests(unittest.TestCase):
    def test_shared_controller_ast_boundaries(self):
        checks, _ = collect_checks()
        self.assertTrue(all(checks.values()), {name: value for name, value in checks.items() if not value})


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
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls) for cls in (ControllerTests, StaticTests))
    result = unittest.TextTestRunner(stream=io.StringIO(), resultclass=EvidenceResult).run(suite)
    checks, paths = collect_checks()
    paths += [Path(__file__), Path(__file__).with_name('check_g2_static.py'),
              Path(__file__).with_name('test_g2_job_list_synthetic.py'), Path(__file__).with_name('windows_job_model.py')]
    report = {'scope': 'ACTUAL_SHARED_CONTROLLER_WITH_FAKE_IO_NOT_NATIVE_EXECUTION', 'runId': args.run_id,
              'sourceCommit': args.source_commit, 'status': 'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL',
              'tests': result.testsRun, 'failures': len(result.failures), 'errors': len(result.errors),
              'skipped': len(result.skipped), 'cases': result.rows, 'astChecks': checks,
              'pythonVersion': list(sys.version_info[:3]), 'dontWriteBytecode': sys.dont_write_bytecode,
              'hashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
              'g2ControllerImported': False, 'nativeAdapterImported': False, 'g2Runs': 0, 'nativeCalls': 0,
              'helperRuns': 0, 'g1Runs': 0, 'jvmRuns': 0, 'junit17': 'NOT_TESTED',
              'cleanup': 'ONLY_FAKE_RESOURCES_AND_MEMORY_WRITER', 'actualAbi': 'NOT_TESTED', 'g2Execution': 'BLOCKED'}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'tests': result.testsRun, 'failures': len(result.failures),
                      'errors': len(result.errors), 'astChecks': len(checks), 'astPassed': sum(checks.values()),
                      'rawSha256': hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
