"""제공된 오프라인 projection만 분류한다. 삭제 허가·DB/S3 연결·재처리는 구현하지 않는다."""
import argparse
from base64 import b64decode, b64encode
from datetime import datetime, timezone
import hashlib
import json
import re
from pathlib import Path
import sys

from diagnose_file_ownership import DiagnosticError, read_snapshot

MAX_BYTES=256*1024
MAX_REFERENCES=256
ENVELOPE={'schemaVersion','capturedAt','held','liveOutputs','liveTransfers'}


def instant(value):
    if not isinstance(value,str):raise DiagnosticError('시각은 timezone이 있는 문자열이어야 합니다.')
    try:parsed=datetime.fromisoformat(value.replace('Z','+00:00'))
    except ValueError as failure:raise DiagnosticError('시각 형식이 유효하지 않습니다.') from failure
    if parsed.tzinfo is None or parsed.utcoffset() is None:raise DiagnosticError('시각에는 timezone이 필요합니다.')
    return parsed


def text(value):
    return isinstance(value,str) and 0<len(value)<=2048 and not any(ord(c)<32 for c in value)


def locator(bucket,key,version):
    """원문은 반환·로그하지 않는다. 키를 파일 경로로 열거나 정규화하지 않는다."""
    if not all(text(v) for v in (bucket,key,version)) or version.strip() in {'','null'}:return None
    if any(marker in v.lower() for v in (bucket,key,version) for marker in ('x-amz-','http://','https://')):return None
    if any(c in key for c in ('\\',':','?')) or key.startswith('/') or '..' in key.split('/'):return None
    return bucket,key,version


def output_locator(row):
    if row.get('storage_backend')!='S3':return None
    return locator(row.get('storage_bucket'),row.get('storage_object_key'),row.get('storage_version_id'))


def result(classification,reasons,identity=None):
    return {'schemaVersion':1,'mode':'READ_ONLY_DIAGNOSTIC','classification':classification,'canDelete':False,
        'reasons':list(dict.fromkeys(reasons)),
        'locatorFingerprint':hashlib.sha256(json.dumps(identity,ensure_ascii=False,separators=(',',':')).encode()).hexdigest() if identity else None,
        'fingerprintScope':'EXACT_BUCKET_KEY_VERSION_WITHIN_PROVIDED_NAMESPACE',
        'inputClaimsVerified':False,'deletionImplementationPresent':False}


RECEIPTS = {'PUT': ('late_put_receipt', 'version_id'),
            'MULTIPART': ('late_multipart_receipt', 'versionId')}
OPERATIONS = {'CREATING': 'CREATE', 'COMPLETING': 'COMPLETE', 'ABORTING': 'ABORT'}


def present(value):
    return text(value) and value.strip() not in ('', 'null')


def positive(value):
    return type(value) is int and value > 0


def sha_bytes(value):
    if isinstance(value, str) and re.fullmatch('[a-f0-9]{64}', value):
        return bytes.fromhex(value)


def compare(issues, field, actual, expected, valid=present):
    if not valid(actual) or not valid(expected):
        issues.append(field + '_MISSING')
    elif actual != expected:
        issues.append(field + '_CONFLICT')


def stored_object(raw):
    """삭제 전에 TEXT로 저장된 JSON만 읽는다. 중첩된 중복 키도 거부한다."""
    def unique_fields(pairs):
        fields = dict(pairs)
        if len(fields) != len(pairs):
            raise ValueError('Multipart 기록에 중복 필드가 있습니다.')
        return fields

    def invalid_constant(value):
        raise ValueError('Multipart 기록에 잘못된 숫자가 있습니다.')

    if not isinstance(raw, str):
        return None
    try:
        parsed = json.loads(raw, object_pairs_hook=unique_fields, parse_constant=invalid_constant)
    except (ValueError, RecursionError):
        return None
    return parsed if isinstance(parsed, dict) else None


def normalized_etag(value):
    # Java strip과 동일하게 비분리 공백은 유지하고 바깥 큰따옴표 한 쌍만 벗긴다.
    if not isinstance(value, str) or re.search(r'[\x00-\x1f\x7f-\x9f]', value):
        return None
    spaces = ' \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000'
    value = value.strip(spaces)
    if len(value) > 1 and value.startswith('"') and value.endswith('"'):
        value = value[1:-1]
    return value if value.strip(spaces) else None


def listed_sha(value):
    if isinstance(value, str) and len(value) == 44:
        try:
            digest = b64decode(value, validate=True)
        except ValueError:
            return None
        if len(digest) == 32 and b64encode(digest).decode() == value:
            return digest


def part_size(value):
    return value if positive(value) and value <= 5 * 1024**3 else None


def check_manifest(source, planned, listed, issues):
    raw = source.get('multipart_completion_manifest')
    manifest = stored_object(raw)
    parts = manifest.get('parts') if manifest is not None else None
    if raw is None or (manifest is not None and parts is None):
        issues.append('MANIFEST_MISSING')
        return
    if not isinstance(parts, list) or not 1 <= len(parts) <= 10000 or not all(isinstance(p, dict) for p in parts):
        issues.append('MANIFEST_INVALID')
        return
    if (planned and len(planned) != len(parts)) or (listed and len(listed) != len(parts)):
        issues.append('MANIFEST_PART_COUNT_CONFLICT')

    def read(row, key, label, normalize):
        if row.get(key) is None:
            issues.append(label + '_MISSING')
            return None
        value = normalize(row[key])
        if value is None:
            issues.append(label + '_INVALID')
        return value

    for index, part in enumerate(parts):
        plan = planned[index] if index < len(planned) else None
        observed = listed[index] if index < len(listed) else None
        for key, label, normalize in (
                ('partNumber', 'PART_NUMBER', lambda n: n if positive(n) and n <= 10000 else None),
                ('size', 'SIZE', part_size),
                ('sha256', 'SHA256', sha_bytes), ('etag', 'ETAG', normalized_etag)):
            values = [read(part, key, 'MANIFEST_' + label, normalize)]
            if key == 'partNumber':
                values.append(index + 1)
            if plan is not None and key != 'etag':
                values.append(read(plan, key, 'PLAN_' + label, normalize))
            if observed is not None:
                if key != 'sha256':
                    values.append(read(observed, key, 'LISTED_' + label, normalize))
                elif 'checksumSHA256' not in observed or observed['checksumSHA256'] is not None:
                    values.append(read(observed, 'checksumSHA256', 'LISTED_SHA256', listed_sha))
            if len({v for v in values if v is not None}) > 1:
                issues.append('MANIFEST_' + label + '_CONFLICT')


def multipart_parts(source, receipt, issues):
    plan = stored_object(source.get('multipart_plan'))
    parts = plan.get('parts') if plan else None
    listed = receipt.get('listParts') if receipt else None
    if receipt is None:
        listed = []
    elif not isinstance(listed, list) or not listed or not all(isinstance(p, dict) for p in listed):
        issues.append('LISTED_PARTS_MISSING' if listed is None else 'LISTED_PARTS_INVALID')
        issues.append('SIZE_MISSING')
        listed = []
    elif not all(positive(part.get('size')) for part in listed):
        issues.append('SIZE_MISSING')
    else:
        compare(issues, 'SIZE', sum(part['size'] for part in listed), source.get('expected_size'), positive)
    if not isinstance(parts, list) or not parts or not all(isinstance(p, dict) for p in parts):
        issues.append('PLAN_MISSING_OR_INVALID')
        check_manifest(source, [], listed, issues)
        return
    check_manifest(source, parts, listed, issues)
    metadata = plan.get('metadata')
    if isinstance(metadata, dict):
        for key, field in [('purpose', 'purpose'), ('inputFingerprint', 'input_fingerprint'), ('fileFormat', 'file_format')]:
            compare(issues, 'OWNERSHIP', metadata.get(key), source.get(field))
        compare(issues, 'OWNERSHIP', metadata.get('executionRound'), source.get('execution_round'), positive)
        file_size = metadata.get('fileSize')
        compare(issues, 'SIZE', file_size, source.get('expected_size'), positive)
        if not positive(file_size):
            issues.append('PLAN_TOTAL_SIZE_MISSING' if file_size is None else 'PLAN_TOTAL_SIZE_INVALID')
        for key, label in [('inputFingerprint', 'INPUT_FINGERPRINT'), ('sha256', 'WHOLE_SHA256')]:
            if metadata.get(key) is not None and sha_bytes(metadata[key]) is None:
                issues.append('PLAN_' + label + '_INVALID')
        compare(issues, 'WHOLE_SHA256', metadata.get('sha256'), source.get('worker_whole_sha256'))
    else:
        issues.append('PLAN_METADATA_MISSING')
        file_size = None
    if listed and len(parts) != len(listed):
        issues.append('PART_COUNT_CONFLICT')
    digest = hashlib.sha256()
    planned_total = 0
    for number, part in enumerate(parts, 1):
        compare(issues, 'PART_NUMBER', part.get('partNumber'), number, positive)
        size = part_size(part.get('size'))
        if size is None:
            issues.append('PLAN_SIZE_MISSING' if part.get('size') is None else 'PLAN_SIZE_INVALID')
            planned_total = None
        else:
            if number < len(parts) and size < 5 * 1024**2:
                issues.append('PLAN_SIZE_INVALID')
            if planned_total is not None:
                planned_total += size
        checksum = sha_bytes(part.get('sha256'))
        if checksum is None:
            issues.append('PLAN_CHECKSUM_MISSING')
        else:
            digest.update(checksum)
        if number <= len(listed):
            observed = listed[number - 1]
            compare(issues, 'PART_NUMBER', observed.get('partNumber'), number, positive)
            compare(issues, 'SIZE', observed.get('size'), part.get('size'), positive)
            if 'checksumSHA256' not in observed:
                issues.append('PART_CHECKSUM_MISSING')
            elif observed['checksumSHA256'] is not None:
                actual = listed_sha(observed['checksumSHA256'])
                if actual is None:
                    issues.append('PART_CHECKSUM_INVALID')
                elif checksum and actual != checksum:
                    issues.append('PART_CHECKSUM_CONFLICT')
    if planned_total is not None and positive(file_size) and planned_total != file_size:
        issues.append('PLAN_TOTAL_SIZE_CONFLICT')
    if receipt is not None and 'PLAN_CHECKSUM_MISSING' not in issues:
        composite = b64encode(digest.digest()).decode() + '-' + str(len(parts))
        compare(issues, 'CHECKSUM', receipt.get('checksum'), composite)


def receipt_issues(source, mode, receipt, *, stored=False):
    issues = []
    compare(issues, 'MODE', source.get('upload_mode'), mode)
    if any(not present(source.get(key)) for key in (
            'bucket', 'object_key', 'purpose', 'input_fingerprint', 'file_format', 'storage_target_fingerprint')):
        issues.append('OWNERSHIP_MISSING')
    for field in ('input_fingerprint', 'storage_target_fingerprint', 'worker_whole_sha256'):
        if sha_bytes(source.get(field)) is None:
            issues.append(field.upper() + ('_MISSING' if source.get(field) is None else '_INVALID'))
    if not isinstance(receipt, dict) or not receipt:
        return issues + ['RECEIPT_MISSING_OR_INVALID']
    if mode == 'PUT':
        if 'multipart_upload_id' not in source:
            issues.append('OWNERSHIP_MISSING')
        if source.get('multipart_upload_id') is not None or source.get('multipart_operation') is not None:
            issues.append('OWNERSHIP_CONFLICT')
        compare(issues, 'SIZE', receipt.get('content_length'), source.get('expected_size'), positive)
        checksum = receipt.get('storage_checksum_value')
        whole = sha_bytes(source.get('worker_whole_sha256'))
        compare(issues, 'CHECKSUM', checksum, b64encode(whole).decode() if whole else None)
        compare(issues, 'CHECKSUM_ALGORITHM', receipt.get('storage_checksum_algorithm'), 'SHA256')
        checksum_type = receipt.get('storage_checksum_type')
        proof = receipt.get('verification_proof')
        if 'storage_checksum_type' not in receipt:
            issues.append('CHECKSUM_TYPE_MISSING')
            if not present(proof):
                issues.append('PROOF_MISSING')
        else:
            if checksum_type is not None:
                compare(issues, 'CHECKSUM_TYPE', checksum_type, 'FULL_OBJECT')
            compare(issues, 'PROOF', proof, 'AUTHORIZED_SINGLE_PUT' if checksum_type is None else 'STORAGE_CHECKSUM')
    else:
        operation = receipt.get('operation')
        original = source.get('multipart_operation')
        if not present(original) or not present(operation):
            issues.append('OPERATION_MISSING')
        elif stored and original in ('COMPLETED', 'ABORTED'):
            if operation != {'COMPLETED': 'COMPLETE', 'ABORTED': 'ABORT'}[original]:
                issues.append('OPERATION_CONFLICT')
        elif OPERATIONS.get(original) != operation:
            issues.append('OPERATION_CONFLICT')
        if operation == 'CREATE' and 'multipart_upload_id' in source and source['multipart_upload_id'] is None:
            issues.append('SOURCE_UPLOAD_ID_UNCONFIRMED')
            if not present(receipt.get('uploadId')):
                issues.append('OWNERSHIP_MISSING')
        else:
            compare(issues, 'OWNERSHIP', receipt.get('uploadId'), source.get('multipart_upload_id'))
        if operation != 'COMPLETE' and original != 'COMPLETING':
            return issues
        multipart_parts(source, receipt, issues)
        checksum = receipt.get('checksum')
        checksum_type = receipt.get('checksumType')
        proof = 'STORAGE_CHECKSUM'
        compare(issues, 'CHECKSUM_TYPE', checksum_type, 'COMPOSITE')
    version = receipt.get(RECEIPTS[mode][1])
    if not present(version):
        issues.append('VERSION_MISSING')
    if not present(checksum):
        issues.append('CHECKSUM_MISSING')
    # 미확정 원본을 후속 관측으로 채우지 않는다. 원본에 있는 값은 각각 대조한다.
    for field, value, label in (
            ('version_id', version, 'VERSION'), ('storage_checksum_value', checksum, 'CHECKSUM'),
            ('storage_checksum_algorithm', 'SHA256', 'CHECKSUM_ALGORITHM'),
            ('verification_proof', proof, 'PROOF')):
        if not present(source.get(field)):
            pending = field in source and source[field] is None and source.get('state') in ('ISSUED', 'HELD')
            status = 'UNCONFIRMED' if pending else 'MISSING'
            issues.append('SOURCE_' + label + '_' + status)
        elif present(value):
            compare(issues, label, value, source[field])
    type_key = 'storage_checksum_type' if mode == 'PUT' else 'checksumType'
    if 'storage_checksum_type' not in source:
        issues.append('SOURCE_CHECKSUM_TYPE_MISSING')
    elif source['storage_checksum_type'] is not None or source.get('verification_proof') == 'AUTHORIZED_SINGLE_PUT':
        if type_key in receipt and (mode == 'PUT' or present(checksum_type)) and source['storage_checksum_type'] != checksum_type:
            issues.append('CHECKSUM_TYPE_CONFLICT')
    elif source.get('state') in ('ISSUED', 'HELD'):
        issues.append('SOURCE_CHECKSUM_TYPE_UNCONFIRMED')
    else:
        issues.append('SOURCE_CHECKSUM_TYPE_MISSING')
    return issues


def classify(projection,observed_at=None):
    """모든 분기에서 삭제를 불허한다. 입력의 완비성이나 권한 주장을 권위 있는 증명으로 보지 않는다."""
    try:
        if not isinstance(projection,dict) or set(projection)!=ENVELOPE or type(projection.get('schemaVersion')) is not int or projection['schemaVersion']!=1:raise DiagnosticError('지원하지 않는 projection 형식입니다.')
        captured=instant(projection['capturedAt']);now=instant(observed_at) if observed_at is not None else datetime.now(timezone.utc)
        held=projection['held'];outputs=projection['liveOutputs'];transfers=projection['liveTransfers']
        if not isinstance(held,dict) or not isinstance(held.get('source_snapshot'),dict):raise DiagnosticError('HELD 근거가 없습니다.')
        if any(not isinstance(rows,list) or len(rows)>MAX_REFERENCES or any(not isinstance(row,dict) for row in rows) for rows in (outputs,transfers)):raise DiagnosticError('참조 목록이 유효하지 않습니다.')
        source=held['source_snapshot'];identity=locator(source.get('bucket'),source.get('object_key'),source.get('version_id'))
        # 명시적인 생존 참조는 불완전한 삭제 이력보다 우선해 보호한다.
        if identity and any(output_locator(row)==identity for row in outputs):return result('PROTECTED',['LIVE_EXACT_OUTPUT_REFERENCE'],identity)
        stored = stored_object(source.get('multipart_receipt'))
        if stored and stored.get('operation') == 'COMPLETE':
            observed = locator(source.get('bucket'), source.get('object_key'), stored.get('versionId'))
            if observed and any(output_locator(row) == observed for row in outputs):
                return result('PROTECTED', ['LIVE_EXACT_OUTPUT_REFERENCE', 'LIVE_STORED_RECEIPT_REFERENCE'], identity)
        for field, version_key in RECEIPTS.values():
            receipt = source.get(field)
            if isinstance(receipt, dict) and (field == "late_put_receipt" or receipt.get("operation") == "COMPLETE"):
                observed = locator(source.get('bucket'), source.get('object_key'), receipt.get(version_key))
                if observed and any(output_locator(row) == observed for row in outputs):
                    return result('PROTECTED', ['LIVE_EXACT_OUTPUT_REFERENCE', 'LIVE_LATE_RECEIPT_REFERENCE'], identity)
        if held.get('state')!='HELD' or held.get('reason')!='DOMAIN_DELETION' or type(held.get('snapshot_schema_version')) is not int or held['snapshot_schema_version']!=1 or not text(held.get('transfer_id')) or held['transfer_id']!=source.get('id'):
            return result('BLOCKED',['UNSUPPORTED_OR_CONFLICTING_HANDOFF'],identity)
        if any(type(held.get(field)) is not int or held[field]<1 for field in ('job_id','project_id')) or any(type(source.get(field)) is not int or source[field]<1 for field in ('task_id','attempt_id','execution_round')):
            return result('BLOCKED',['MISSING_DOMAIN_OWNERSHIP'],identity)
        confirmed=source.get('confirmed_output')
        if confirmed is not None:
            if (not isinstance(confirmed, dict) or identity is None or output_locator(confirmed) != identity
                    or confirmed.get('result_transfer_id') != source['id']
                    or any(not positive(confirmed.get(key)) or confirmed[key] != source[key]
                           for key in ('task_id', 'attempt_id'))):
                return result('BLOCKED',['CONFIRMED_OUTPUT_IDENTITY_CONFLICT'],identity)
        if any(row.get('id')==source['id'] or row.get('bucket')==source.get('bucket') and row.get('object_key')==source.get('object_key') for row in transfers):
            return result('PROTECTED',['LIVE_TRANSFER_OR_INFLIGHT_REFERENCE'],identity)
        reasons=['NONATOMIC_REFERENCE_VIEW_UNPROVEN','WRITER_DRAIN_NOT_PROVEN','PLATFORM_PERMISSION_VERSION_GATE_BLOCKED','NO_DURABLE_GC_DECISION_PROTOCOL']
        incomplete=identity is None
        if incomplete:reasons.append('EXACT_VERSION_OR_LOCATOR_MISSING')
        if captured>now:reasons.append('SNAPSHOT_CAPTURE_IN_FUTURE');incomplete=True
        try:
            expiry=instant(source.get('upload_authorized_until'))
            reasons.append('AUTHORIZED_URL_WINDOW_OPEN' if expiry>now else 'URL_EXPIRY_ALONE_NOT_DISPOSAL_PROOF')
        except DiagnosticError:reasons.append('AUTHORIZED_URL_EXPIRY_UNKNOWN');incomplete=True
        if source.get('state')!='VERIFIED':reasons.append('TRANSFER_OUTCOME_UNRESOLVED');incomplete=True
        if source.get('upload_mode')=='MULTIPART' and source.get('multipart_operation')!='COMPLETED':reasons.append('MULTIPART_OUTCOME_UNRESOLVED');incomplete=True
        # 이전 v1 축약 입력에서 생략된 값은 요구하지 않는다.
        if source.get('multipart_receipt') is None and not any(key in source for key, _ in RECEIPTS.values()):
            for key in ('input_fingerprint', 'storage_target_fingerprint', 'worker_whole_sha256'):
                if source.get(key) is not None and sha_bytes(source[key]) is None:
                    reasons.append('SOURCE_' + key.upper() + '_INVALID')
                    incomplete = True
        if source.get('multipart_receipt') is not None:
            reasons.append('STORED_MULTIPART_RECEIPT_PRESENT')
            issues = receipt_issues(source, 'MULTIPART', stored, stored=True)
            reasons.extend('STORED_MULTIPART_' + issue for issue in issues)
            incomplete = incomplete or bool(issues)
        late = source.get('late_multipart_receipt')
        if source.get('multipart_operation') == 'COMPLETING' and not stored and not (isinstance(late, dict) and late):
            issues = []
            multipart_parts(source, None, issues)
            reasons.extend('MULTIPART_' + issue for issue in issues)
        if (stored and stored.get('operation') == 'COMPLETE' and isinstance(late, dict)
                and late.get('operation') == 'COMPLETE' and present(stored.get('versionId'))
                and present(late.get('versionId')) and stored['versionId'] != late['versionId']):
            reasons.append('MULTIPART_RECEIPT_VERSION_CONFLICT')
        for mode, (field, _) in RECEIPTS.items():
            if field not in source:
                continue
            incomplete = True
            reasons.extend(['LATE_RECEIPT_REQUIRES_RECONCILIATION', 'LATE_' + mode + '_RECEIPT_PRESENT'])
            reasons.extend('LATE_' + mode + '_' + issue for issue in receipt_issues(source, mode, source[field]))
        if source.get('purpose')=='CANDIDATE':reasons.append('CANDIDATE_DOMAIN_DECISION_UNPROVEN');incomplete=True
        if any(row.get('storage_backend')=='S3' and row.get('storage_bucket')==source.get('bucket') and row.get('storage_object_key')==source.get('object_key') and output_locator(row) is None for row in outputs):
            reasons.append('LIVE_REFERENCE_VERSION_UNKNOWN');incomplete=True
        if confirmed is not None:reasons.append('DETACHED_CONFIRMED_OUTPUT_REQUIRES_RETENTION_REVIEW')
        reasons.extend(['INFLIGHT_WRITE_COMPLETION_UNPROVEN', 'RESTART_RECOVERY_UNPROVEN', 'DB_COMMIT_OUTCOME_UNPROVEN'])
        if source.get('multipart_operation') == 'COMPLETING':
            reasons.append('MULTIPART_COMPLETE_OUTCOME_UNKNOWN')
        return result('NOT_ENOUGH_EVIDENCE' if incomplete else 'BLOCKED',reasons,identity)
    except (DiagnosticError,ValueError,TypeError,KeyError,RecursionError):return result('BLOCKED',['INVALID_OR_UNSUPPORTED_PROJECTION'])


def read_projection(path):
    return read_snapshot(Path(path).absolute(),max_bytes=MAX_BYTES)


def main():
    parser=argparse.ArgumentParser(description='HELD S3 오프라인 읽기 진단: 모든 결과 canDelete=false')
    parser.add_argument('projection',type=Path);parser.add_argument('--observed-at');args=parser.parse_args()
    try:report=classify(read_projection(args.projection),args.observed_at)
    except (OSError,DiagnosticError,ValueError,RecursionError):report=result('BLOCKED',['INPUT_UNREADABLE_OR_INVALID'])
    print(json.dumps(report,ensure_ascii=False,indent=2))
    return 2 if report['reasons']==['INPUT_UNREADABLE_OR_INVALID'] else 0


if __name__=='__main__':sys.exit(main())
