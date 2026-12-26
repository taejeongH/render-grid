"""합성 projection과 자기 임시 파일만 사용한다. 실제 DB/S3/저널을 읽지 않는다."""
from contextlib import redirect_stdout
from base64 import b64encode
from hashlib import sha256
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


def late_projection(mode='PUT'):
    p = projection()
    source = p['held']['source_snapshot']
    whole = sha256(b'abc')
    source.update(upload_mode=mode, expected_size=3, file_format='PNG', input_fingerprint='a'*64,
                  storage_target_fingerprint='b'*64, worker_whole_sha256=whole.hexdigest(),
                  multipart_upload_id=None, state='ISSUED', version_id=None, verification_proof=None,
                  storage_checksum_type=None, storage_checksum_algorithm=None, storage_checksum_value=None)
    if mode == 'PUT':
        source['late_put_receipt'] = dict(version_id='private-version', content_length=3,
            storage_checksum_algorithm='SHA256', storage_checksum_type=None,
            storage_checksum_value=b64encode(whole.digest()).decode(), verification_proof='AUTHORIZED_SINGLE_PUT')
    else:
        metadata = dict(purpose='NORMAL', inputFingerprint='a'*64, executionRound=1,
                        fileSize=3, fileFormat='PNG', sha256=whole.hexdigest())
        parts = [dict(partNumber=1, size=3, sha256=whole.hexdigest())]
        source.update(multipart_operation='COMPLETING', multipart_upload_id='private-upload',
                      multipart_plan=json.dumps(dict(metadata=metadata, parts=parts)),
                      multipart_completion_manifest=json.dumps({'parts':[dict(parts[0], etag='private-etag')]}))
        source['late_multipart_receipt'] = dict(operation='COMPLETE', uploadId='private-upload',
            versionId='private-version', checksumType='COMPOSITE',
            checksum=b64encode(sha256(whole.digest()).digest()).decode()+'-1',
            listParts=[dict(partNumber=1, size=3, etag='private-etag', checksumSHA256=None)])
    return p


class LateReceiptTest(unittest.TestCase):
    def diagnose(self, p, classification='NOT_ENOUGH_EVIDENCE'):
        original = deepcopy(p)
        report = classify(p, NOW)
        self.assertEqual(original, p)
        self.assertEqual(classification, report['classification'])
        self.assertIs(False, report['canDelete'])
        self.assertNotIn('private-', json.dumps(report))
        return report['reasons']

    def test_pending_source_is_neither_filled_nor_conflicting(self):
        for mode in ('PUT', 'MULTIPART'):
            p = late_projection(mode)
            reasons = self.diagnose(p)
            self.assertIn(f'LATE_{mode}_SOURCE_VERSION_UNCONFIRMED', reasons)
            self.assertIn(f'LATE_{mode}_SOURCE_CHECKSUM_UNCONFIRMED', reasons)
            self.assertFalse(any(r.endswith(('_MISSING', '_CONFLICT')) and r.startswith('LATE_') for r in reasons))
            self.assertIsNone(classify(p, NOW)['locatorFingerprint'])
            self.assertIn('WRITER_DRAIN_NOT_PROVEN', reasons)

    def test_verified_put_both_proofs_and_source_conflicts(self):
        for checksum_type, proof in [(None, 'AUTHORIZED_SINGLE_PUT'), ('FULL_OBJECT', 'STORAGE_CHECKSUM')]:
            p = late_projection()
            source = p['held']['source_snapshot']
            receipt = source['late_put_receipt']
            receipt.update(storage_checksum_type=checksum_type, verification_proof=proof)
            source.update({k:v for k,v in receipt.items() if k != 'content_length'})
            source['state'] = 'VERIFIED'
            self.assertEqual({'LATE_PUT_RECEIPT_PRESENT'}, {r for r in self.diagnose(p) if r.startswith('LATE_PUT_')})
            source.update(version_id='different', storage_checksum_value='different')
            reasons = self.diagnose(p)
            self.assertIn('LATE_PUT_VERSION_CONFLICT', reasons)
            self.assertIn('LATE_PUT_CHECKSUM_CONFLICT', reasons)

    def test_put_missing_and_conflicting_evidence(self):
        for key, label, wrong in [('version_id','VERSION','other'), ('content_length','SIZE',4),
                                 ('storage_checksum_type','CHECKSUM_TYPE','COMPOSITE'),
                                 ('storage_checksum_algorithm','CHECKSUM_ALGORITHM','CRC32'),
                                 ('storage_checksum_value','CHECKSUM','wrong'), ('verification_proof','PROOF','wrong')]:
            with self.subTest(key=key):
                p = late_projection()
                source = p['held']['source_snapshot']
                source['version_id'] = 'private-version'
                receipt = source['late_put_receipt']
                del receipt[key]
                self.assertIn(f'LATE_PUT_{label}_MISSING', self.diagnose(p))
                receipt[key] = wrong
                self.assertIn(f'LATE_PUT_{label}_CONFLICT', self.diagnose(p))

    def test_mode_and_ownership(self):
        p = late_projection()
        source = p['held']['source_snapshot']
        source.update(upload_mode=None, storage_target_fingerprint=None)
        self.assertIn('LATE_PUT_MODE_MISSING', self.diagnose(p))
        self.assertIn('LATE_PUT_OWNERSHIP_MISSING', self.diagnose(p))
        source.update(upload_mode='MULTIPART', multipart_upload_id='other')
        self.assertIn('LATE_PUT_MODE_CONFLICT', self.diagnose(p))
        self.assertIn('LATE_PUT_OWNERSHIP_CONFLICT', self.diagnose(p))

    def test_complete_conflicts_and_lost_response(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        receipt = source['late_multipart_receipt']
        source.update(version_id='other', multipart_operation='ABORTING')
        receipt.update(uploadId='other', checksum='other', checksumType='FULL_OBJECT')
        receipt['listParts'][0].update(size=4, checksumSHA256=b64encode(bytes(32)).decode())
        reasons = self.diagnose(p)
        for field in ('VERSION', 'OPERATION', 'OWNERSHIP', 'SIZE', 'CHECKSUM', 'CHECKSUM_TYPE', 'PART_CHECKSUM'):
            self.assertIn(f'LATE_MULTIPART_{field}_CONFLICT', reasons)
        source.update(multipart_operation='COMPLETING', late_multipart_receipt=dict(
            operation='COMPLETE', uploadId=None, disposition=None, failureType='private-error'))
        reasons = self.diagnose(p)
        for field in ('VERSION', 'OWNERSHIP', 'SIZE', 'CHECKSUM', 'CHECKSUM_TYPE'):
            self.assertIn(f'LATE_MULTIPART_{field}_MISSING', reasons)
        self.assertIn('MULTIPART_COMPLETE_OUTCOME_UNKNOWN', reasons)

    def two_part_projection(self, source_size):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        receipt = source['late_multipart_receipt']
        plan = json.loads(source['multipart_plan'])
        first, second = bytes(32), sha256(b'abc').digest()
        plan['parts'][0]['partNumber'] = 2
        plan['parts'].insert(0, dict(partNumber=1, size=source_size, sha256=first.hex()))
        plan['metadata']['fileSize'] = source['expected_size'] = source_size + 3
        source['multipart_plan'] = json.dumps(plan)
        manifest = {'parts':[dict(plan['parts'][0], etag='private-first'), dict(plan['parts'][1], etag='private-etag')]}
        source['multipart_completion_manifest'] = json.dumps(manifest)
        receipt['checksum'] = b64encode(sha256(first + second).digest()).decode() + '-2'
        receipt['listParts'][0]['partNumber'] = 2
        receipt['listParts'].insert(0, dict(partNumber=1, size=source_size, etag='private-first',
                                            checksumSHA256=b64encode(first).decode()))
        return p

    def test_plan_minimum_size_with_matching_manifest_and_observation(self):
        minimum = 5 * 1024**2
        p = self.two_part_projection(minimum - 1)
        reasons = self.diagnose(p)
        self.assertIn('LATE_MULTIPART_PLAN_SIZE_INVALID', reasons)
        self.assertFalse(any(r.endswith('_CONFLICT') for r in reasons))
        del p['held']['source_snapshot']['late_multipart_receipt']
        self.assertIn('MULTIPART_PLAN_SIZE_INVALID', self.diagnose(p))

        # 두 파트 중 마지막과 단일 파트는 모두 3바이트다.
        for valid in (self.two_part_projection(minimum), late_projection('MULTIPART')):
            self.assertFalse(any('SIZE' in r for r in self.diagnose(valid)))

    def test_plan_total_without_observation(self):
        p = self.two_part_projection(5 * 1024**2)
        source = p['held']['source_snapshot']
        del source['late_multipart_receipt']
        plan = json.loads(source['multipart_plan'])
        plan['metadata']['fileSize'] += 1
        source['expected_size'] = plan['metadata']['fileSize']
        source['multipart_plan'] = json.dumps(plan)
        self.assertIn('MULTIPART_PLAN_TOTAL_SIZE_CONFLICT', self.diagnose(p))
        for value, status in ((None, 'MISSING'), (True, 'INVALID'), ('3', 'INVALID')):
            with self.subTest(value=value):
                plan['metadata']['fileSize'] = value
                source['multipart_plan'] = json.dumps(plan)
                reasons = self.diagnose(p)
                self.assertIn('MULTIPART_PLAN_TOTAL_SIZE_' + status, reasons)
                self.assertNotIn('MULTIPART_PLAN_TOTAL_SIZE_CONFLICT', reasons)

    def test_plan_size_without_manifest_or_observation(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        del source['late_multipart_receipt'], source['multipart_completion_manifest']
        plan = json.loads(source['multipart_plan'])
        part = plan['parts'][0]
        del part['size']
        source['multipart_plan'] = json.dumps(plan)
        self.assertIn('MULTIPART_PLAN_SIZE_MISSING', self.diagnose(p))
        for size in (True, '3', 3.0, [], {}, 0, -1, 5 * 1024**3 + 1):
            with self.subTest(size=size):
                part['size'] = size
                source['multipart_plan'] = json.dumps(plan)
                reasons = self.diagnose(p)
                self.assertIn('MULTIPART_PLAN_SIZE_INVALID', reasons)
                self.assertNotIn('MULTIPART_PLAN_TOTAL_SIZE_CONFLICT', reasons)

    def test_part_boundaries_and_ordered_composite(self):
        p = self.two_part_projection(5 * 1024**2)
        source = p['held']['source_snapshot']
        receipt = source['late_multipart_receipt']
        manifest = json.loads(source['multipart_completion_manifest'])
        self.assertFalse(any(r.endswith('_CONFLICT') for r in self.diagnose(p)))
        manifest['parts'].reverse()
        source['multipart_completion_manifest'] = json.dumps(manifest)
        self.assertIn('LATE_MULTIPART_MANIFEST_PART_NUMBER_CONFLICT', self.diagnose(p))
        manifest['parts'].reverse()
        source['multipart_completion_manifest'] = json.dumps(manifest)
        receipt['listParts'][0]['size'] += 1
        receipt['listParts'][1]['size'] -= 1
        self.assertIn('LATE_MULTIPART_SIZE_CONFLICT', self.diagnose(p))

    def test_malformed_receipts_and_duplicate_plan_fields(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        source.update(multipart_plan='{"parts":[],"parts":[]}', late_put_receipt=None)
        reasons = self.diagnose(p)
        self.assertIn('LATE_MULTIPART_PLAN_MISSING_OR_INVALID', reasons)
        self.assertIn('LATE_PUT_RECEIPT_MISSING_OR_INVALID', reasons)
        self.assertIn('LATE_PUT_MODE_CONFLICT', reasons)

    def test_stored_complete_protection_does_not_rebind_source(self):
        for version in (None, 'original-version'):
            p = late_projection('MULTIPART')
            source = p['held']['source_snapshot']
            source.update(version_id=version, state='HELD')
            receipt = source.pop('late_multipart_receipt')
            fingerprint = classify(p, NOW)['locatorFingerprint']
            source['multipart_receipt'] = json.dumps(receipt)
            reasons = self.diagnose(p)
            self.assertIn('STORED_MULTIPART_RECEIPT_PRESENT', reasons)
            self.assertNotIn('LATE_RECEIPT_REQUIRES_RECONCILIATION', reasons)
            self.assertEqual(version is not None, 'STORED_MULTIPART_VERSION_CONFLICT' in reasons)
            p['held']['transfer_id'] = 'different'
            p['liveOutputs'] = [dict(live_output(source), storage_version_id=receipt['versionId'])]
            self.assertIn('LIVE_STORED_RECEIPT_REFERENCE', self.diagnose(p, 'PROTECTED'))
            self.assertEqual(fingerprint, classify(p, NOW)['locatorFingerprint'])

    def test_stored_completed_verified_keeps_classification(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        receipt = source.pop('late_multipart_receipt')
        source.update(state='VERIFIED', multipart_operation='COMPLETED', multipart_receipt=json.dumps(receipt),
                      version_id=receipt['versionId'], storage_checksum_algorithm='SHA256',
                      storage_checksum_value=receipt['checksum'], storage_checksum_type='COMPOSITE',
                      verification_proof='STORAGE_CHECKSUM')
        self.assertEqual(['STORED_MULTIPART_RECEIPT_PRESENT'],
                         [r for r in self.diagnose(p, 'BLOCKED') if r.startswith('STORED_')])

    def test_invalid_stored_receipt_cannot_select_a_version(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        del source['late_multipart_receipt']
        p['liveOutputs'] = [dict(live_output(source), storage_version_id='private-version')]
        for raw in ('{', '[]', {}, [], '{"operation":"COMPLETE","versionId":"other","versionId":"private-version"}',
                    '{"operation":"COMPLETE","versionId":"private-version","nested":{"x":1,"x":2}}'):
            source['multipart_receipt'] = raw
            self.assertIn('STORED_MULTIPART_RECEIPT_MISSING_OR_INVALID', self.diagnose(p))
        source['multipart_receipt'] = json.dumps(dict(operation='ABORT', versionId='private-version'))
        self.assertIn('STORED_MULTIPART_OPERATION_CONFLICT', self.diagnose(p))

    def test_stored_and_late_versions_disagree(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        source['multipart_receipt'] = json.dumps(dict(source['late_multipart_receipt'], versionId='private-before'))
        self.assertIn('MULTIPART_RECEIPT_VERSION_CONFLICT', self.diagnose(p))
        for version, prefix in [('private-before','STORED'), ('private-version','LATE')]:
            p['liveOutputs'] = [dict(live_output(source), storage_version_id=version)]
            self.assertEqual(['LIVE_EXACT_OUTPUT_REFERENCE', f'LIVE_{prefix}_RECEIPT_REFERENCE'],
                             self.diagnose(p, 'PROTECTED'))

    def test_optional_legacy_fields_and_invalid_observation(self):
        p = projection()
        self.diagnose(p, 'BLOCKED')
        p['held']['source_snapshot']['input_fingerprint'] = {}
        self.assertIn('SOURCE_INPUT_FINGERPRINT_INVALID', self.diagnose(p))
        p = late_projection('MULTIPART')
        p['held']['source_snapshot'].update(late_multipart_receipt=['invalid'], multipart_completion_manifest='{')
        self.assertIn('MULTIPART_MANIFEST_INVALID', self.diagnose(p))

    def test_manifest_fields_missing_invalid_and_conflicting(self):
        for field, label, invalid, other in [('partNumber','PART_NUMBER',True,2), ('size','SIZE',{},5),
                                             ('sha256','SHA256','bad','0'*64), ('etag','ETAG','""','other')]:
            with self.subTest(field=field):
                p = late_projection('MULTIPART')
                source = p['held']['source_snapshot']
                manifest = json.loads(source['multipart_completion_manifest'])
                part = manifest['parts'][0]
                for status, value in [('MISSING',None), ('INVALID',invalid), ('CONFLICT',other)]:
                    if value is None:
                        del part[field]
                    else:
                        part[field] = value
                    source['multipart_completion_manifest'] = json.dumps(manifest)
                    reasons = self.diagnose(p)
                    self.assertIn(f'LATE_MULTIPART_MANIFEST_{label}_{status}', reasons)
                    self.assertEqual(status == 'CONFLICT', f'LATE_MULTIPART_MANIFEST_{label}_CONFLICT' in reasons)

    def test_manifest_json_damage_and_absent_observation(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        for raw in ('{"parts":[],"parts":[{}]}', '[]', '{"parts":[true]}', {}, 'bad'):
            source['multipart_completion_manifest'] = raw
            self.assertIn('LATE_MULTIPART_MANIFEST_INVALID', self.diagnose(p))
        del source['multipart_completion_manifest']
        self.assertIn('LATE_MULTIPART_MANIFEST_MISSING', self.diagnose(p))
        del source['late_multipart_receipt']
        self.assertIn('MULTIPART_MANIFEST_MISSING', self.diagnose(p))

    def test_listed_etag_and_checksum(self):
        p = late_projection('MULTIPART')
        source = p['held']['source_snapshot']
        part = source['late_multipart_receipt']['listParts'][0]
        part['etag'] = '  "private-etag"  '
        self.assertFalse(any('ETAG' in r for r in self.diagnose(p)))
        part['etag'] = '""private-etag""'
        self.assertIn('LATE_MULTIPART_MANIFEST_ETAG_CONFLICT', self.diagnose(p))
        part.update(etag=[], checksumSHA256='bad')
        self.assertIn('LATE_MULTIPART_LISTED_ETAG_INVALID', self.diagnose(p))
        self.assertIn('LATE_MULTIPART_LISTED_SHA256_INVALID', self.diagnose(p))
        self.assertNotIn('LATE_MULTIPART_PART_CHECKSUM_CONFLICT', self.diagnose(p))
        del part['etag']
        del part['checksumSHA256']
        self.assertIn('LATE_MULTIPART_LISTED_ETAG_MISSING', self.diagnose(p))
        self.assertIn('LATE_MULTIPART_LISTED_SHA256_MISSING', self.diagnose(p))

    def test_fingerprints_and_whole_hash_are_lowercase_hex(self):
        for mode in ('PUT','MULTIPART'):
            for field in ('input_fingerprint','storage_target_fingerprint','worker_whole_sha256'):
                for value in ('a'*63, 'G'*64, 'A'*64, [], {}, True):
                    p = late_projection(mode)
                    p['held']['source_snapshot'][field] = value
                    self.assertIn(f'LATE_{mode}_{field.upper()}_INVALID', self.diagnose(p))

    def test_bool_is_not_a_confirmed_output_owner(self):
        for field in ('task_id','attempt_id'):
            p = projection()
            source = p['held']['source_snapshot']
            source[field] = 1
            confirmed = dict(live_output(source), result_transfer_id=source['id'],
                             task_id=source['task_id'], attempt_id=source['attempt_id'])
            source['confirmed_output'] = confirmed
            for value in (True, 1.0, [], {}):
                confirmed[field] = value
                self.assertEqual(['CONFIRMED_OUTPUT_IDENTITY_CONFLICT'], self.diagnose(p, 'BLOCKED'))

    def test_pending_checksum_type_and_malformed_fields(self):
        for mode in ('PUT','MULTIPART'):
            p = late_projection(mode)
            source = p['held']['source_snapshot']
            self.assertIn(f'LATE_{mode}_SOURCE_CHECKSUM_TYPE_UNCONFIRMED', self.diagnose(p))
            del source['storage_checksum_type']
            self.assertIn(f'LATE_{mode}_SOURCE_CHECKSUM_TYPE_MISSING', self.diagnose(p))
            for value in ([], {}):
                source.update(upload_mode=value, multipart_operation=value, version_id=value)
                self.assertIn(f'LATE_{mode}_MODE_MISSING', self.diagnose(p))

    def test_create_and_abort_do_not_require_complete_fields(self):
        for operation, original, upload_id in [('CREATE','CREATING',None), ('ABORT','ABORTING','private-upload')]:
            p = late_projection('MULTIPART')
            source = p['held']['source_snapshot']
            source.update(multipart_operation=original, multipart_upload_id=upload_id,
                late_multipart_receipt=dict(operation=operation, uploadId='private-upload',
                                            disposition=None, failureType='private-error'))
            reasons = self.diagnose(p)
            self.assertFalse(any(r.startswith('LATE_') and r.endswith(('_MISSING','_CONFLICT')) for r in reasons))
            self.assertIn('MULTIPART_OUTCOME_UNRESOLVED', reasons)

    def test_expired_window_cannot_resolve_inflight_or_recovery(self):
        for p in (projection(), late_projection(), late_projection('MULTIPART')):
            reasons = self.diagnose(p, 'BLOCKED' if p['held']['source_snapshot']['state']=='VERIFIED' else 'NOT_ENOUGH_EVIDENCE')
            for reason in ('URL_EXPIRY_ALONE_NOT_DISPOSAL_PROOF', 'INFLIGHT_WRITE_COMPLETION_UNPROVEN',
                           'RESTART_RECOVERY_UNPROVEN', 'DB_COMMIT_OUTCOME_UNPROVEN'):
                self.assertIn(reason, reasons)

    def test_live_observed_version_protected_before_handoff_checks(self):
        for mode in ('PUT', 'MULTIPART'):
            p = late_projection(mode)
            p['held']['transfer_id'] = 'other'
            p['liveOutputs'] = [dict(live_output(p['held']['source_snapshot']), storage_version_id='private-version')]
            self.assertIn('LIVE_EXACT_OUTPUT_REFERENCE', self.diagnose(p, 'PROTECTED'))
            self.assertIsNone(classify(p, NOW)['locatorFingerprint'])


if __name__=='__main__':unittest.main()
