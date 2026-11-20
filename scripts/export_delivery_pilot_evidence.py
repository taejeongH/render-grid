"""#114 원본은 로컬에 두고 검산에 필요한 작은 예비 집계만 문서 폴더로 내보낸다."""

import argparse
import json
from pathlib import Path
from collections import Counter
from measure_delivery_pilot import save, digest, pilot_combinations, EXPECTED_HASHES, events


def read(path): return json.loads(path.read_text(encoding='utf-8'))


def write_evidence(path, value):
    """검산 자료는 실행별 한 줄로 보존해 원본 수백 개를 PR에 넣지 않는다."""
    lines = []
    for key, data in value.items():
        label = json.dumps(key, ensure_ascii=False)
        if isinstance(data, list):
            rows = ',\n'.join('    ' + json.dumps(row, ensure_ascii=False, separators=(',', ':')) for row in data)
            lines.append(f'  {label}: [\n{rows}\n  ]')
        else:
            lines.append(f'  {label}: ' + json.dumps(data, ensure_ascii=False, separators=(',', ':')))
    path.write_text('{\n' + ',\n'.join(lines) + '\n}\n', encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    runs = read(args.root / 'runs.json')
    expected = {row[0] for row in pilot_combinations()}
    completed = [row for row in runs if row['status'] == 'completed']
    assert Counter(row['name'] for row in completed) == Counter(expected), '성공 예비 실행 15개가 모두 있어야 최종 evidence를 만든다.'
    summary = read(args.root / 'summary.json')
    assert len(summary['results']) == 15
    results, jars, libraries, coverage = [], set(), set(), []
    expected_image = read(args.root / 'environment.json')['baseImage']
    for row in completed:
        folder = args.root / row.get('artifact', row['name'])
        result = next(value for value in summary['results'] if value['name'] == row['name'])
        manifest = read(folder / 'manifest.json')
        jars.add(manifest['serverJarSha256'])
        libraries.add(json.dumps(manifest['workerJars'], sort_keys=True))
        assert manifest['inputHashes'] == EXPECTED_HASHES
        database = read(folder / 'measurement-database.json')
        submissions = read(folder / 'measurement-submissions.json')
        frames = len(database['task'])
        required = ['assignment_to_receive', 'preparation', 'authorization', 'blend_load', 'render_including_save']
        if row['mode'] != 'A': required += ['receive_to_durable_receipt', 'receive_to_ack_commit', 'ack_response_to_durable_ack']
        coverage.append({'name': row['name'], 'frames': frames,
                         'completeStages': {name: result['stages'][name]['n'] for name in required}})
        assert all(result['stages'][name]['n'] == frames for name in required), '단계 계측 누락'
        assert len(database['task_attempt']) == frames
        assert all(attempt['status'] == 'COMPLETED' and attempt['attempt_number'] == 1 for attempt in database['task_attempt'])
        assert all(attempt['delivery_mode'] == ('PULL' if row['mode'] == 'A' else 'CENTRAL_LONG_POLL') for attempt in database['task_attempt'])
        if row['mode'] != 'A': assert all(attempt['received_at'] is not None for attempt in database['task_attempt'])
        for attempt in database['task_attempt']:
            native = events((folder / f'server/outputs/attempt-logs/{attempt["id"]}.log').read_text(encoding='utf-8'))
            assert sum(value['event'] == 'render_begin' for value in native) == 1
            assert sum(value['event'] == 'render_end' for value in native) == 1
        cpu_checks = []
        for index, cpu in enumerate(manifest['cores'], 1):
            resource = read(folder / f'worker-{index}-resources.json')
            assert resource['NanoCpus'] == cpu * 1_000_000_000
            assert not resource['State']['OOMKilled']
            assert resource['image'] == expected_image
            cpu_checks.append({'worker': index, 'cpuQuota': resource['NanoCpus'] / 1e9, 'memoryBytes': resource['Memory']})
        kernels = read(folder / 'kernel-clocks.json')
        assert len(set(kernels.values())) == 1
        result = {key: value for key, value in result.items() if key not in ['phases', 'selectionEvents']}
        source_snapshot = args.root / ('measurement-tool-resume-1.py' if 'artifact' in row else 'measurement-tool.py')
        source_protocol = args.root / ('protocol-resume-1.json' if 'artifact' in row else 'protocol.json')
        assert digest(source_snapshot) == read(source_protocol)['sourceSha256']
        condition_check = {'maxSubmissionLatenessSeconds': result['maxSubmissionLateness']}
        if row['name'].startswith('X-S3'):
            created = {r['jobId']: r['nano'] for r in events((folder / 'server.log').read_text(encoding='utf-8')) if r['event'] == 'job_committed'}
            finished = {r['jobId']: r['nano'] for r in events((folder / 'server.log').read_text(encoding='utf-8')) if r['event'] == 'job_completed'}
            gaps = [(created[b['jobId']] - finished[a['jobId']]) / 1e9 for a, b in zip(submissions, submissions[1:])]
            assert min(gaps) > 0
            condition_check['previousJobFinishedBeforeNextCommitSeconds'] = gaps
        if row['name'].startswith('X-S4'):
            job_frames = {r['jobId']: r['frames'] for r in submissions}
            attempt_ids = {r['id'] for r in database['task_attempt']}
            pending, maximum, minimum = 0, 0, 0
            trace = sorted(events((folder / 'server.log').read_text(encoding='utf-8')), key=lambda r: r['nano'])
            for event in trace:
                if event['event'] == 'job_committed' and event['jobId'] in job_frames: pending += job_frames[event['jobId']]
                if event['event'] == 'assignment_committed' and event['attemptId'] in attempt_ids: pending -= 1
                maximum, minimum = max(maximum, pending), min(minimum, pending)
            condition_check.update({'maximumPendingFramesFromCommitObservations': maximum, 'minimumPendingFrames': minimum})
        result.update({'rawFolder': folder.as_posix(), 'elapsedBeforeCleanupSeconds': row['elapsedSeconds'],
                       'driverSourceSnapshot': source_snapshot.as_posix(), 'driverSourceSha256': digest(source_snapshot),
                       'conditionCheck': condition_check,
                       'workerResourceChecks': cpu_checks, 'inputHashes': manifest['inputHashes'],
                       'allContainersShareKernel': True})
        results.append(result)
    assert len(jars) == 1, '실행 중 서버 바이너리가 변경되면 비교를 중단한다.'
    assert len(libraries) == 1, '실행 중 Worker 라이브러리가 변경되면 비교를 중단한다.'
    raw_files = []
    for path in sorted(args.root.rglob('*')):
        if not path.is_file() or path.name.endswith('-summary.json') or path.name in ['summary.json', 'raw-file-manifest.json', 'cost-estimate.json']: continue
        raw_files.append({'path': path.relative_to(args.root).as_posix(), 'bytes': path.stat().st_size, 'sha256': digest(path)})
    raw_manifest = args.root / 'raw-file-manifest.json'
    save(raw_manifest, raw_files)
    evidence = {'scope': '실제 Blender 예비 15회. 조건별 1회이며 본 실험·시뮬레이션 결과가 아니다.',
        'mainExperimentExecuted': False, 'productionDefault': 'PULL', 'issueCompleted': False,
        'serverJarSha256': next(iter(jars)), 'results': results, 'comparisons': summary['comparisons'],
        'stageCoverage': coverage, 'preparationFailures': [row for row in runs if row['status'] != 'completed'],
        'rawManifest': {'path': raw_manifest.as_posix(), 'sha256': digest(raw_manifest),
                        'fileCount': len(raw_files), 'totalBytes': sum(row['bytes'] for row in raw_files)}}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    write_evidence(args.output, evidence)
    print('예비 15회와 단계별 계측 및 CPU 제한 검산 완료')


if __name__ == '__main__': main()
