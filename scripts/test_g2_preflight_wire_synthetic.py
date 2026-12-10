"""PS 소스 문자열과 Python golden/fake 모델만 대조한다. PS/Git/OS/WinAPI는 호출하지 않는다."""
import sys
sys.dont_write_bytecode = True
import argparse
import hashlib
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

import g2_source_contract as contract
import test_g2_source_synthetic as regression
from test_g2_budget_custody_synthetic import EvidenceResult
from check_g2_static import collect_checks


ABC_SHA = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'
GOLDEN_NAMES = (
    'g1_empty_job.py', 'g2_controller_contract.py', 'g2_job_list_contract.py',
    'g2_job_list_native.py', 'g2_lifecycle_contract.py', 'g2_marker_helper.py',
    'g2_safety_contract.py', 'g2_single_helper.py', 'g2_source_contract.py',
    'prepare_g2_source_preflight.ps1', 'windows_job_model.py',
)


class FakeFiles:
    """CreateNew/불완전 쓰기의 좁은 byte 모델이며 실제 .NET/FS 수명 구현이 아니다."""
    def __init__(self, files=None):
        self.files = dict(files or {})
        self.events = []

    def create_new(self, name, data, fail_after=None):
        self.events.append('CREATE_NEW')
        if name in self.files:
            raise FileExistsError('합성 기존 파일 거부')
        self.files[name] = b''
        try:
            self.files[name] = data if fail_after is None else data[:fail_after]
            if fail_after is not None:
                raise OSError('합성 부분 쓰기 오류')
            self.events.append('FLUSH')
        finally:
            self.events.append('CLOSE_ATTEMPTED')


class WireTests(unittest.TestCase):
    def setUp(self):
        self.files = {name: b'abc' for name in GOLDEN_NAMES}
        self.g1 = {name: b'abc' for name in contract.G1_FILES}
        anchors = {name: ABC_SHA for name in self.g1}
        anchor_patch = patch.object(contract, 'G1_FILES', anchors)
        anchor_patch.start()
        self.addCleanup(anchor_patch.stop)
        manifest = {name: {'bytes': 3, 'sha256': ABC_SHA} for name in GOLDEN_NAMES}
        self.value = {'schemaVersion':1,'scope':'EXTERNAL_GIT_SNAPSHOT_NOT_EXECUTION_APPROVAL',
            'runId':'1'*32,'sourceCommit':'2'*40,'headBefore':'2'*40,'headAfter':'2'*40,
            'statusBefore':'','statusAfter':'','checkoutToken':'3'*64,
            'observedBeforeMs':1000,'observedAfterMs':1010,'expiresMs':31000,
            'pythonSha256':'4'*64,'windowsBuild':22631,'manifest':manifest,
            'manifestSha256':contract.manifest_digest(manifest),'g1':anchors}

    def verify(self, raw=None, expected_sha=None):
        raw = json.dumps(self.value, separators=(',', ':'), ensure_ascii=False).encode('utf-8') if raw is None else raw
        return contract.verify_source_evidence(raw, expected_sha=contract.sha(raw) if expected_sha is None else expected_sha,
            source='2'*40,run_id='1'*32,checkout_token='3'*64,runtime_sha='4'*64,
            windows_build=22631,now_ms=1020,read_source=self.files.__getitem__,read_g1=self.g1.__getitem__)

    def reject(self, code, raw=None, **kwargs):
        with self.assertRaises(contract.SourceEvidenceError) as caught:
            self.verify(raw, **kwargs)
        self.assertEqual(caught.exception.code, code)

    def test_literal_abc_hash_and_canonical_ascii_lf_model(self):
        self.assertEqual(contract.sha(b'abc'), ABC_SHA)
        reference = ''.join(name+':3:'+ABC_SHA+'\n' for name in GOLDEN_NAMES).encode('ascii')
        self.assertEqual(contract.SOURCE_FILES, GOLDEN_NAMES)
        self.assertTrue(reference.endswith(b'\n'))
        self.assertNotIn(b'\r', reference)
        self.assertEqual(contract.sha(reference), self.value['manifestSha256'])
        self.assertFalse(self.verify()['executionAuthorized'])

    def test_json_order_whitespace_are_distinct_bytes_not_distinct_semantics(self):
        compact = json.dumps(self.value,separators=(',',':')).encode('utf-8')
        pretty = json.dumps(self.value,sort_keys=True,indent=2).encode('utf-8')
        self.assertNotEqual(contract.sha(compact),contract.sha(pretty))
        self.assertEqual(self.verify(compact)['manifestSha256'],self.verify(pretty)['manifestSha256'])
        self.reject('EVIDENCE_DIGEST', pretty, expected_sha=contract.sha(compact))

    def test_utf8_escape_variant_model(self):
        compact = json.dumps(self.value,separators=(',',':'))
        raw = compact.replace('schemaVersion','\\u0073chemaVersion').encode('utf-8')
        self.assertNotEqual(raw,compact.encode('utf-8'))
        self.assertEqual(self.verify(raw)['sourceFileCount'],11)

    def test_utf8_bom_rejected(self):
        raw = b'\xef\xbb\xbf'+json.dumps(self.value).encode('utf-8')
        self.reject('EVIDENCE_JSON',raw)

    def test_nested_duplicate_key_rejected(self):
        raw = json.dumps(self.value,separators=(',',':')).replace('"bytes":3','"bytes":3,"bytes":3',1).encode('utf-8')
        self.reject('DUPLICATE_JSON_KEY',raw)

    def test_windows_build_float_old_equality_counterexample_and_rejection(self):
        self.assertTrue(22631.0 == 22631)
        self.assertIsNot(type(22631.0),int)
        self.value['windowsBuild'] = 22631.0
        self.reject('ENVIRONMENT_BINDING')

    def test_windows_build_string_rejected(self):
        self.value['windowsBuild'] = '22631'
        self.reject('ENVIRONMENT_BINDING')

    def test_windows_build_boolean_rejected(self):
        self.value['windowsBuild'] = True
        self.reject('ENVIRONMENT_BINDING')

    def test_integer_ticks_preserved_as_python_model(self):
        self.value.update(observedBeforeMs=1796900000000,observedAfterMs=1796900000001,expiresMs=1796900030000)
        raw = json.dumps(self.value).encode('utf-8')
        parsed = json.loads(raw)
        self.assertIs(type(parsed['observedBeforeMs']),int)
        self.assertEqual(parsed['observedBeforeMs'],1796900000000)

    def test_crlf_canonical_model_is_rejected(self):
        reference = ''.join(name+':3:'+ABC_SHA+'\r\n' for name in GOLDEN_NAMES).encode('ascii')
        self.value['manifestSha256'] = contract.sha(reference)
        self.reject('MANIFEST_DIGEST')

    def test_string_manifest_length_is_rejected(self):
        self.value['manifest']['g2_safety_contract.py']['bytes'] = '3'
        self.reject('MANIFEST_VALUE')

    def test_reversed_manifest_dictionary_still_uses_fixed_order(self):
        self.value['manifest'] = dict(reversed(list(self.value['manifest'].items())))
        self.assertEqual(self.verify()['manifestSha256'],self.value['manifestSha256'])

    def test_read_git_join_model_does_not_trim_or_change_case(self):
        # Python 설명 모델이다. 실제 native stdout 또는 PS 파이프 배열을 관측하지 않는다.
        join = lambda lines: '\n'.join(lines)
        self.assertEqual(join([]),'')
        self.assertEqual(join(['a'*40]),'a'*40)
        self.assertNotEqual(join([' A'*20]),'a'*40)
        self.value['headAfter'] = join(['2'*40,''])
        self.reject('HEAD_OR_SOURCE_OR_RUN_MISMATCH')

    def test_marker_race_legacy_truncation_and_create_new_refusal(self):
        legacy = {'marker':b'other-owner'}
        legacy['marker'] = b'new-owner'
        self.assertEqual(legacy['marker'],b'new-owner')
        current = FakeFiles({'marker':b'other-owner'})
        with self.assertRaises(FileExistsError):
            current.create_new('marker',b'new-owner')
        self.assertEqual(current.files['marker'],b'other-owner')
        self.assertNotIn('FLUSH',current.events)

    def test_partial_evidence_write_is_not_a_verified_receipt(self):
        raw = json.dumps(self.value).encode('utf-8')
        store = FakeFiles()
        with self.assertRaises(OSError):
            store.create_new('evidence',raw,fail_after=10)
        self.assertIn('CLOSE_ATTEMPTED',store.events)
        self.assertNotIn('FLUSH',store.events)
        self.reject('EVIDENCE_DIGEST',store.files['evidence'],expected_sha=contract.sha(raw))

    def test_reserve_before_read_rejects_old_g1_budget_overrun_model(self):
        # 작은 숫자는 MiB가 아닌 합성 budget 단위다. 실제 파일은 만들거나 읽지 않는다.
        legacy_consumed = sum((12,4,4))
        self.assertGreater(legacy_consumed,16)
        reserved, reads = 0, []
        for length in (12,4,4):
            if reserved+length+1 > 16:
                break
            reserved += length+1
            reads.append(length)
        self.assertEqual(reads,[12])
        self.assertLessEqual(reserved,16)

    def test_eof_probe_and_failed_read_remain_reserved_model(self):
        reserved = 15+1
        self.assertEqual(reserved,16)
        self.assertGreater(reserved+1+1,16)
        # 실제 읽기 오류가 나도 예약을 환불해 재시도 허가하는 모델을 사용하지 않는다.
        self.assertGreater(reserved+15+1,16)

    def test_ps_source_marker_and_budget_guards_are_static_only(self):
        text = Path(__file__).with_name('prepare_g2_source_preflight.ps1').read_text(encoding='utf-8')
        self.assertNotIn('[IO.File]::WriteAllText',text)
        marker = text.split('$markerStream = ',1)[1].split('\n',1)[0]
        self.assertIn('[IO.FileMode]::CreateNew',marker)
        self.assertIn('[IO.FileShare]::None',marker)
        bounded = text.split('function Read-Bounded',1)[1].split('function Byte-Sha',1)[0]
        self.assertLess(bounded.index('$readBudget.reservedBytes+$reservation'),bounded.index('$buffer = '))
        self.assertLess(bounded.index('$readBudget.reservedBytes += $reservation'),bounded.index('[IO.File]::Open'))
        self.assertIn('$reservation = [long]$length+1',bounded)

    def test_ps_canonical_and_json_source_rules_are_static_only(self):
        text = Path(__file__).with_name('prepare_g2_source_preflight.ps1').read_text(encoding='utf-8')
        self.assertIn('$canonical += "${name}:$($raw.Length):${hash}`n"',text)
        self.assertIn('[Text.Encoding]::ASCII.GetBytes($canonical)',text)
        self.assertIn('[Text.Encoding]::UTF8.GetBytes(($evidence | ConvertTo-Json -Depth 10 -Compress))',text)
        self.assertIn('return ,$buffer',text)
        self.assertIn('return ($lines -join "`n")',text)
        self.assertIn("$_.StartsWith('H ')",text)

    def test_checkout_reparse_guard_precedes_first_git_observation_in_source(self):
        text = Path(__file__).with_name('prepare_g2_source_preflight.ps1').read_text(encoding='utf-8')
        self.assertLess(text.index('$checkoutItem = Get-Item'),text.index('$gitRoot = '))
        self.assertLess(text.index("throw 'checkout 재분석 경로는 지원하지 않습니다.'"),text.index('$gitRoot = '))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit',required=True)
    parser.add_argument('--run-id',required=True)
    parser.add_argument('--output',type=Path,required=True)
    args = parser.parse_args()
    classes = (WireTests,regression.SourceTests,regression.SourceStaticTests,regression.CallScannerTests,
        regression.AliasDomainTests,regression.ControllerTests,regression.StaticTests,regression.ReviewTests,
        regression.BudgetTests,regression.CustodyTests)
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(cls) for cls in classes)
    planned = suite.countTestCases()
    result = unittest.TextTestRunner(stream=io.StringIO(),resultclass=EvidenceResult,failfast=True).run(suite)
    checks, paths = collect_checks()
    folder = Path(__file__).parent
    paths += [folder/name for name in contract.SOURCE_FILES]
    paths += [Path(__file__),folder/'test_g2_source_synthetic.py',folder/'check_g2_static.py',
        folder/'test_g2_job_list_synthetic.py',folder/'test_g2_controller_synthetic.py',
        folder/'test_g2_safety_review_synthetic.py',folder/'test_g2_budget_custody_synthetic.py']
    report = {'scope':'PS_PY_TEXT_AND_PURE_MODEL_ONLY','sourceCommit':args.source_commit,'runId':args.run_id,
        'status':'PASS_SYNTHETIC_ONLY' if result.wasSuccessful() else 'FAIL','tests':result.testsRun,
        'plannedTests':planned,'failures':len(result.failures),'errors':len(result.errors),'skipped':len(result.skipped),
        'notRun':planned-result.testsRun,'uniqueExecutedCaseCount':len({row['case'] for row in result.rows}),
        'cases':result.rows,'wireModelCasesExecuted':sum('.WireTests.' in row['case'] for row in result.rows),
        'baseline272Executed':sum('.WireTests.' not in row['case'] for row in result.rows),
        'astChecks':checks,'runtimeCallScan':regression.RUNTIME_CALL_SCAN,
        'importAbsenceAssertionsReached':regression.SourceStaticTests.import_assertions_reached,
        'hashes':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
        'goldenModel':{'fileBytesHex':'616263','fileSha256':ABC_SHA,'canonicalTerminator':'LF',
            'fileCount':len(GOLDEN_NAMES),'powershellExecuted':False,'crossLanguageRuntimeEquivalence':'NOT_TESTED'},
        'pythonVersion':list(sys.version_info[:3]),'dontWriteBytecode':sys.dont_write_bytecode,
        'runtimeExecutableSha256':hashlib.sha256(Path(sys.executable).read_bytes()).hexdigest(),
        'nativeModulesImported':any(name in sys.modules for name in ('g2_single_helper','g2_job_list_native','g2_marker_helper')),
        'collectorRuns':0,'powershellTestRuns':0,'gitPreflightRuns':0,'g2Runs':0,'nativeCalls':0,
        'helperRuns':0,'g1Runs':0,'jvmRuns':0,'junitRuns':0,'g2Execution':'BLOCKED',
        'toctouEliminated':False,'loadedRuntimeAttested':False,'fakeFileAndG1ModelsOnly':True}
    raw = (json.dumps(report,indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status':report['status'],'tests':result.testsRun,'failures':len(result.failures),
        'errors':len(result.errors),'skipped':len(result.skipped),'notRun':report['notRun'],
        'astChecks':len(checks),'astPassed':sum(checks.values()),'rawSha256':hashlib.sha256(raw).hexdigest()}))
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    raise SystemExit(main())
