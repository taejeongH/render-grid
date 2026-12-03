"""합성 projection과 자기 임시 파일만 사용한다. 실제 DB/S3/저널을 읽지 않는다."""
from contextlib import redirect_stdout
from copy import deepcopy
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0,str(Path(__file__).resolve().parent))
from diagnose_held_s3_gc import classify, main, read_projection, MAX_BYTES, MAX_REFERENCES
from diagnose_file_ownership import DiagnosticError

NOW='2026-12-04T00:00:00Z'


def projection():
    return {'schemaVersion':1,'capturedAt':'2026-12-03T00:00:00Z',
        'held':{'transfer_id':'fixture-transfer','job_id':1,'project_id':2,'state':'HELD','reason':'DOMAIN_DELETION','snapshot_schema_version':1,
            'source_snapshot':{'id':'fixture-transfer','task_id':3,'attempt_id':4,'execution_round':1,'bucket':'private-fixture-bucket','object_key':'attempt-results/4/transfers/private-key','version_id':'version-one',
                'state':'VERIFIED','purpose':'NORMAL','upload_mode':'PUT','upload_authorized_until':'2026-12-02T00:00:00Z'}},
        'liveOutputs':[],'liveTransfers':[]}


def live_output(source):
    return {'storage_backend':'S3','storage_bucket':source['bucket'],'storage_object_key':source['object_key'],'storage_version_id':source['version_id']}


class HeldGcDiagnosticTest(unittest.TestCase):
    def test_exact_live_output_is_protected_even_if_handoff_conflicts(self):
        p=projection();p['liveOutputs']=[live_output(p['held']['source_snapshot'])];p['held']['transfer_id']='conflicting'
        r=classify(p,NOW);self.assertEqual('PROTECTED',r['classification']);self.assertFalse(r['canDelete'])

    def test_same_key_different_versions_have_distinct_identity_and_no_approval(self):
        a=projection();b=deepcopy(a);b['held']['source_snapshot']['version_id']='version-two';a['liveOutputs']=[live_output(b['held']['source_snapshot'])]
        x,y=classify(a,NOW),classify(b,NOW);self.assertNotEqual(x['locatorFingerprint'],y['locatorFingerprint']);self.assertFalse(x['canDelete']);self.assertFalse(y['canDelete'])

    def test_absent_refs_old_age_expired_ttl_and_new_round_never_authorize(self):
        p=projection();p['capturedAt']='2000-01-01T00:00:00Z';p['held']['source_snapshot']['execution_round']=999
        r=classify(p,NOW);self.assertEqual('BLOCKED',r['classification']);self.assertIn('URL_EXPIRY_ALONE_NOT_DISPOSAL_PROOF',r['reasons']);self.assertIn('NONATOMIC_REFERENCE_VIEW_UNPROVEN',r['reasons']);self.assertFalse(r['canDelete'])

    def test_input_permission_claim_is_not_a_gate_pass(self):
        p=projection();p['permissionApproved']=True
        r=classify(p,NOW);self.assertFalse(r['canDelete']);self.assertEqual(['INVALID_OR_UNSUPPORTED_PROJECTION'],r['reasons'])

    def test_unknown_or_missing_version_and_creating_completing_are_held(self):
        for version in [None,'','null']:
            for operation in ['CREATING','COMPLETING']:
                with self.subTest(version=version,operation=operation):
                    p=projection();s=p['held']['source_snapshot'];s.update(version_id=version,state='ISSUED',upload_mode='MULTIPART',multipart_operation=operation)
                    r=classify(p,NOW);self.assertEqual('NOT_ENOUGH_EVIDENCE',r['classification']);self.assertFalse(r['canDelete'])

    def test_detached_confirmed_output_is_not_a_live_ref_or_delete_permission(self):
        p=projection();s=p['held']['source_snapshot'];s['confirmed_output']={**live_output(s),'result_transfer_id':s['id'],'task_id':3,'attempt_id':4}
        r=classify(p,NOW);self.assertEqual('BLOCKED',r['classification']);self.assertIn('DETACHED_CONFIRMED_OUTPUT_REQUIRES_RETENTION_REVIEW',r['reasons'])

    def test_conflicting_confirmed_output_is_blocked(self):
        p=projection();s=p['held']['source_snapshot'];s['confirmed_output']={**live_output(s),'result_transfer_id':s['id'],'task_id':3,'attempt_id':4};s['confirmed_output']['storage_version_id']='other'
        self.assertIn('CONFIRMED_OUTPUT_IDENTITY_CONFLICT',classify(p,NOW)['reasons'])

    def test_late_complete_receipt_does_not_fill_missing_source_version(self):
        p=projection();s=p['held']['source_snapshot'];s['version_id']=None;s['late_multipart_receipt']={'operation':'COMPLETE','versionId':'late-version','disposition':'UNKNOWN'}
        r=classify(p,NOW);self.assertIsNone(r['locatorFingerprint']);self.assertIn('LATE_RECEIPT_REQUIRES_RECONCILIATION',r['reasons']);self.assertFalse(r['canDelete'])

    def test_live_transfer_and_missing_live_output_version_are_conservative(self):
        p=projection();s=p['held']['source_snapshot'];p['liveTransfers']=[{'id':s['id']}]
        self.assertEqual('PROTECTED',classify(p,NOW)['classification']);p['liveTransfers']=[];p['liveOutputs']=[{**live_output(s),'storage_version_id':None}]
        self.assertIn('LIVE_REFERENCE_VERSION_UNKNOWN',classify(p,NOW)['reasons'])

    def test_candidate_and_open_or_unknown_url_window_cannot_promote(self):
        for expiry in [None,'2027-01-01T00:00:00Z','2026-12-03T00:00:00']:
            p=projection();p['held']['source_snapshot'].update(purpose='CANDIDATE',upload_authorized_until=expiry)
            r=classify(p,NOW);self.assertFalse(r['canDelete']);self.assertIn('CANDIDATE_DOMAIN_DECISION_UNPROVEN',r['reasons'])

    def test_schema_timezone_bounds_and_unknown_origin_fail_closed(self):
        cases=[]
        for field,value in [('schemaVersion',True),('capturedAt','no-zone'),('liveOutputs',[{}]*(MAX_REFERENCES+1))]:
            p=projection();p[field]=value;cases.append(p)
        p=projection();p['held']['reason']='MANUAL_ASSERTION';cases.append(p)
        for p in cases:self.assertEqual('BLOCKED',classify(p,NOW)['classification']);self.assertFalse(classify(p,NOW)['canDelete'])

    def test_private_locator_and_source_fields_are_not_output(self):
        p=projection();p['held']['source_snapshot']['private_note']='sensitive-unused'
        report=json.dumps(classify(p,NOW));self.assertNotIn('private-fixture-bucket',report);self.assertNotIn('private-key',report);self.assertNotIn('sensitive-unused',report)

    def test_untrusted_url_or_private_path_locator_is_not_fingerprinted(self):
        for key in ['https://example.invalid/?X-Amz-Signature=private','C:/private/data','../outside']:
            p=projection();p['held']['source_snapshot']['object_key']=key;report=classify(p,NOW)
            self.assertIsNone(report['locatorFingerprint']);self.assertNotIn(key,json.dumps(report));self.assertFalse(report['canDelete'])

    def test_shared_snapshot_reader_rejects_duplicate_fields_and_oversize(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'projection.json';path.write_text('{"schemaVersion":1,"schemaVersion":1}')
            with self.assertRaises(DiagnosticError):read_projection(path)
            path.write_bytes(b' '*(MAX_BYTES+1))
            with self.assertRaises(DiagnosticError):read_projection(path)

    def test_cli_error_does_not_print_private_path_or_exception(self):
        with patch.object(sys,'argv',['diagnostic','private-missing-input']),redirect_stdout(io.StringIO()) as output:
            self.assertEqual(2,main())
        self.assertNotIn('private-missing-input',output.getvalue());self.assertFalse(json.loads(output.getvalue())['canDelete'])


if __name__=='__main__':unittest.main()
