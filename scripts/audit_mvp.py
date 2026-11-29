"""정지한 격리 환경의 DB 불변식과 실제 Worker 원본 해시를 검사한다."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess


# 정지한 격리 환경을 전제로 DB 스냅샷을 비교하고 확정 결과와 실제 Worker 원본의 해시를 대조한다.
def require_disk_outputs(outputs):
    """S3 위치를 로컬 경로로 추정하지 않고 기존 DISK 전용 진단을 중단한다."""
    if any(row.get('storage_backend', 'DISK') != 'DISK' or not row.get('storage_path') for row in outputs):
        raise ValueError('이 진단은 DISK 결과만 지원합니다. S3 또는 불명확한 위치는 별도 진단이 필요합니다.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path('data/issue17'))
    parser.add_argument('--compare', action='store_true')
    args = parser.parse_args()
    root = args.root.resolve()
    tables = ('project', 'job', 'task', 'task_attempt', 'render_output', 'worker')
    selects = ', '.join(f"'{table}', (SELECT coalesce(json_agg(row_to_json(r) ORDER BY r.id), '[]'::json) FROM {table} r)" for table in tables)
    result = subprocess.check_output(['docker', 'compose', '--env-file', str(root / 'isolated.env'), '-p', 'rendergrid-issue17', 'exec', '-T', 'postgres', 'psql', '-U', 'rendergrid', '-d', 'rendergrid', '-tA', '-c', f'SELECT json_build_object({selects})'], text=True, encoding='utf-8')
    database = json.loads(result)
    require_disk_outputs(database['render_output'])
    snapshot = root / 'database-before-recreate.json'
    if args.compare:
        assert database == json.loads(snapshot.read_text(encoding='utf-8')), 'DB 재생성 후 저장 상태가 변경되었습니다.'
    else:
        snapshot.write_text(json.dumps(database, ensure_ascii=False, indent=2), encoding='utf-8')
    attempts = {a['id']: a for a in database['task_attempt']}
    tasks = {t['id']: t for t in database['task']}
    outputs = {o['task_id']: o for o in database['render_output']}
    matches, protocol = [], []
    for task in tasks.values():
        if task['current_attempt_id'] is not None:
            assert attempts[task['current_attempt_id']]['task_id'] == task['id']
        assert (task['status'] == 'COMPLETED') == (task['id'] in outputs)
    for task_id, output in outputs.items():
        attempt = attempts[output['attempt_id']]
        assert tasks[task_id]['current_attempt_id'] == attempt['id'] and attempt['status'] == 'COMPLETED'
        original = root / 'outputs' / output['storage_path']
        assert original.is_file() and original.stat().st_size == output['file_size'] > 0
        digest = hashlib.sha256(original.read_bytes()).hexdigest()
        local = [p for service in ('worker-1', 'worker-2') for p in (root / service).glob(f'attempt-{attempt["id"]}-*/output/result.*')]
        # 로컬 원본이 없는 프로토콜 제출은 실제 Worker 렌더 일치 증거와 구분한다.
        if local:
            assert len(local) == 1 and hashlib.sha256(local[0].read_bytes()).hexdigest() == digest
            matches.append({'attemptId': attempt['id'], 'sha256': digest})
        else:
            protocol.append(attempt['id'])
    for job in database['job']:
        states = [t['status'] for t in tasks.values() if t['job_id'] == job['id']]
        assert states
        if job['status'] == 'COMPLETED':
            assert all(s == 'COMPLETED' for s in states)
        elif job['status'] == 'FAILED':
            assert all(s == 'FAILED' for s in states)
        elif job['status'] == 'PARTIALLY_COMPLETED':
            assert set(states) == {'COMPLETED', 'FAILED'}
        elif job['status'] == 'CANCELLED':
            assert set(states) <= {'COMPLETED', 'CANCELLED'}
        elif job['status'] == 'CANCELLING':
            assert 'RUNNING' in states and 'PENDING' not in states
        else:
            raise AssertionError(f'감사 전에 모든 실행을 정지해야 합니다: {job}')
    evidence = {'rowCounts': {table: len(database[table]) for table in tables},
                'workerOriginalMatches': matches, 'protocolOnlyAttemptIds': protocol,
                'databasePreserved': args.compare}
    (root / ('audit-after.json' if args.compare else 'audit-before.json')).write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    print(f'DB 불변식·실제 Worker 원본 {len(matches)}개 일치·프로토콜 제출 {len(protocol)}개 확인')


if __name__ == '__main__':
    main()
