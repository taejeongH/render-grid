"""외부 clean Git 관측과 고정 byte manifest의 순수 계약. OS/Git/프로세스 호출은 없다."""
import hashlib
import json


# 직접·전이 로컬 import와 고정 helper/외부 수집기까지 명시한다. stdlib/DLL 증명은 아니다.
SOURCE_FILES = (
    'g1_empty_job.py', 'g2_controller_contract.py', 'g2_job_list_contract.py',
    'g2_job_list_native.py', 'g2_lifecycle_contract.py', 'g2_marker_helper.py',
    'g2_safety_contract.py', 'g2_single_helper.py', 'g2_source_contract.py',
    'prepare_g2_source_preflight.ps1', 'windows_job_model.py',
)
G1_FILES = {
    'g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json':
        'ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e',
    'g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-summary.json':
        'bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0',
}
MAX_EVIDENCE_BYTES = 65536
MAX_FILE_BYTES = 4 * 1024**2
MAX_TOTAL_BYTES = 12 * 1024**2
MAX_AGE_MS = 30000


class SourceEvidenceError(Exception):
    def __init__(self, code):
        super().__init__('G2 실행 전 소스 증거를 확인하지 못했습니다.')
        self.code = code


def require(value, code):
    if not value:
        raise SourceEvidenceError(code)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def hexadecimal(value, size):
    return isinstance(value, str) and len(value) == size and all(c in '0123456789abcdef' for c in value)


def manifest_digest(manifest):
    # PS와 공통인 ASCII 고정 파일명·길이·소문자 SHA만 사용한다. 마지막 LF도 포함한다.
    require(type(manifest) is dict and set(manifest) == set(SOURCE_FILES), 'MANIFEST_FILE_SET')
    rows = []
    for name in SOURCE_FILES:
        row = manifest[name]
        require(type(row) is dict and set(row) == {'bytes', 'sha256'}, 'MANIFEST_ROW')
        require(type(row['bytes']) is int and 0 < row['bytes'] <= MAX_FILE_BYTES
                and hexadecimal(row['sha256'], 64), 'MANIFEST_VALUE')
        rows.append(f"{name}:{row['bytes']}:{row['sha256']}\n")
    require(sum(row['bytes'] for row in manifest.values()) <= MAX_TOTAL_BYTES, 'MANIFEST_TOTAL_BYTES')
    return sha(''.join(rows).encode('ascii'))


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'DUPLICATE_JSON_KEY')
        result[key] = value
    return result


def verify_source_evidence(raw, *, expected_sha, source, run_id, checkout_token,
                           runtime_sha, windows_build, now_ms, read_source, read_g1):
    """callback은 byte 읽기만 한다. 증거와 현재 byte를 비교하며 실행 허가는 반환하지 않는다."""
    require(type(raw) is bytes and 0 < len(raw) <= MAX_EVIDENCE_BYTES, 'EVIDENCE_BYTES')
    require(hexadecimal(expected_sha, 64) and sha(raw) == expected_sha, 'EVIDENCE_DIGEST')
    require(hexadecimal(source, 40) and hexadecimal(run_id, 32)
            and hexadecimal(checkout_token, 64) and hexadecimal(runtime_sha, 64), 'EXPECTED_BINDING')
    try:
        value = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_object)
    except SourceEvidenceError:
        raise
    except (ValueError, UnicodeError) as error:
        raise SourceEvidenceError('EVIDENCE_JSON') from error
    required = {'schemaVersion', 'scope', 'runId', 'sourceCommit', 'headBefore', 'headAfter',
                'statusBefore', 'statusAfter', 'checkoutToken', 'observedBeforeMs', 'observedAfterMs',
                'expiresMs', 'pythonSha256', 'windowsBuild', 'manifest', 'manifestSha256', 'g1'}
    require(type(value) is dict and set(value) == required, 'EVIDENCE_SCHEMA')
    require(type(value['schemaVersion']) is int and value['schemaVersion'] == 1
            and value['scope'] == 'EXTERNAL_GIT_SNAPSHOT_NOT_EXECUTION_APPROVAL', 'EVIDENCE_SCOPE')
    require(value['runId'] == run_id and value['sourceCommit'] == value['headBefore'] == value['headAfter'] == source,
            'HEAD_OR_SOURCE_OR_RUN_MISMATCH')
    require(value['statusBefore'] == value['statusAfter'] == '', 'DIRTY_OR_UNKNOWN_GIT_STATE')
    require(value['checkoutToken'] == checkout_token and value['pythonSha256'] == runtime_sha
            and type(windows_build) is int and type(value['windowsBuild']) is int
            and value['windowsBuild'] == windows_build, 'ENVIRONMENT_BINDING')
    times = [value[k] for k in ('observedBeforeMs', 'observedAfterMs', 'expiresMs')] + [now_ms]
    require(all(type(t) is int and t > 0 for t in times), 'TIME_UNKNOWN')
    before, after, expires, now = times
    require(before <= after <= now < expires and expires - before <= MAX_AGE_MS, 'STALE_OR_FUTURE_EVIDENCE')
    require(manifest_digest(value['manifest']) == value['manifestSha256'], 'MANIFEST_DIGEST')
    require(value['g1'] == G1_FILES, 'G1_BINDING')
    total = 0
    # 두 sweep 사이 관측 가능한 변경도 거부한다. 두 번 읽어도 ABA/마지막 읽기 후 변경은 막지 못한다.
    for _ in range(2):
        for names, reader, expected in ((SOURCE_FILES, read_source, value['manifest']),
                                        (tuple(G1_FILES), read_g1, None)):
            for name in names:
                try:
                    data = reader(name)
                except Exception as error:
                    raise SourceEvidenceError('BOUND_FILE_UNREADABLE') from error
                require(type(data) is bytes and 0 < len(data) <= MAX_FILE_BYTES, 'BOUND_FILE_BYTES')
                total += len(data)
                require(total <= MAX_TOTAL_BYTES, 'BOUND_READ_BUDGET')
                if expected is not None:
                    require(len(data) == expected[name]['bytes'] and sha(data) == expected[name]['sha256'], 'SOURCE_CHANGED')
                else:
                    require(sha(data) == G1_FILES[name], 'G1_CHANGED')
    return {'status': 'SOURCE_SNAPSHOT_MATCH_ONLY', 'evidenceSha256': expected_sha,
            'manifestSha256': value['manifestSha256'], 'sourceCommit': source, 'runId': run_id,
            'manifest': {name: dict(value['manifest'][name]) for name in SOURCE_FILES},
            'sourceFileCount': len(SOURCE_FILES), 'readBytes': total, 'expiresMs': expires,
            'gitObservation': 'EXTERNAL_NONATOMIC_SNAPSHOT', 'executionAuthorized': False,
            'loadedModuleOrDllAttestation': False, 'toctouEliminated': False}
