"""제공된 오프라인 projection만 분류한다. 삭제 허가·DB/S3 연결·재처리는 구현하지 않는다."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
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
        if held.get('state')!='HELD' or held.get('reason')!='DOMAIN_DELETION' or type(held.get('snapshot_schema_version')) is not int or held['snapshot_schema_version']!=1 or not text(held.get('transfer_id')) or held['transfer_id']!=source.get('id'):
            return result('BLOCKED',['UNSUPPORTED_OR_CONFLICTING_HANDOFF'],identity)
        if any(type(held.get(field)) is not int or held[field]<1 for field in ('job_id','project_id')) or any(type(source.get(field)) is not int or source[field]<1 for field in ('task_id','attempt_id','execution_round')):
            return result('BLOCKED',['MISSING_DOMAIN_OWNERSHIP'],identity)
        confirmed=source.get('confirmed_output')
        if confirmed is not None:
            if not isinstance(confirmed,dict) or identity is None or output_locator(confirmed)!=identity or confirmed.get('result_transfer_id')!=source['id'] or confirmed.get('task_id')!=source['task_id'] or confirmed.get('attempt_id')!=source['attempt_id']:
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
        if 'late_multipart_receipt' in source:reasons.append('LATE_RECEIPT_REQUIRES_RECONCILIATION');incomplete=True
        if source.get('purpose')=='CANDIDATE':reasons.append('CANDIDATE_DOMAIN_DECISION_UNPROVEN');incomplete=True
        if any(row.get('storage_backend')=='S3' and row.get('storage_bucket')==source.get('bucket') and row.get('storage_object_key')==source.get('object_key') and output_locator(row) is None for row in outputs):
            reasons.append('LIVE_REFERENCE_VERSION_UNKNOWN');incomplete=True
        if confirmed is not None:reasons.append('DETACHED_CONFIRMED_OUTPUT_REQUIRES_RETENTION_REVIEW')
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
