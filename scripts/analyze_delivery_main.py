"""#114 본 실험의 대응 블록과 계측 진단을 예비 표본 없이 집계한다."""

import argparse
from collections import Counter
import json
import random
import statistics
from pathlib import Path

from analyze_delivery_pilot import analyze, distribution, load
from export_delivery_pilot_evidence import write_evidence
from measure_delivery_pilot import main_combinations, digest, save, events, epoch, EXPECTED_HASHES


def paired_interval(values):
    """Job을 독립 반복으로 늘리지 않고 실행 블록의 대응 차이만 재표본화한다."""
    randomizer = random.Random(1142026)
    bootstrap = sorted(statistics.mean(randomizer.choices(values, k=len(values))) for _ in range(10000))
    return {**distribution(values), 'bootstrap95': [bootstrap[249], bootstrap[9749]],
            'improvedBlocks': sum(value < 0 for value in values), 'raw': values}


def auxiliary_summary(results, root, runs):
    """동일 실행 가중치로 자원·비용을 집계하고 원본 시각 통제 상태를 함께 남긴다."""
    summaries = []
    for scenario in ('X-S3', 'X-S4', 'X-S5'):
        for mode in 'ABC':
            selected = [row for row in results if row['scenario'] == scenario and row['mode'] == mode]
            flows = [row['flow']['mean'] for row in selected]
            summaries.append({'scenario': scenario, 'mode': mode,
                'meanFlowAcrossRuns': {**distribution(flows), 'stdev': statistics.stdev(flows),
                    'cv': statistics.stdev(flows) / statistics.mean(flows), 'raw': flows},
                'httpPerJob': statistics.mean(row['httpRequestCount'] / len(row['jobFlows']) for row in selected),
                'sqlPerFrame': statistics.mean(row['dbStatementCalls'] / len(row['assignmentOrder']) for row in selected),
                'idle204Mean': statistics.mean(row['idle204'] for row in selected),
                'emptyTransactionsMean': statistics.mean(row['emptyTransactions'] for row in selected),
                'assignedTransactionMedianMs': statistics.mean(row['assignedTransactionSeconds']['median'] * 1000 for row in selected),
                'assignedTransactionP95Ms': statistics.mean(row['assignedTransactionSeconds']['p95'] * 1000 for row in selected),
                'emptyTransactionMedianMs': statistics.mean(row['emptyTransactionSeconds']['median'] * 1000 for row in selected),
                'workers': {str(index): {'renderUtilizationMean': statistics.mean(row['workerUsage'][f'worker-{index}']['renderUtilization'] for row in selected),
                    'cpuQuotaUtilizationMean': statistics.mean(row['workerUsage'][f'worker-{index}']['cpuQuotaUtilSamples']['mean'] for row in selected),
                    'heavyFrames': sum(frame['logicalJob'].endswith('heavy') and frame['worker'] == f'pilot-{index}' for row in selected for frame in row['assignmentOrder']),
                    'lightFrames': sum(frame['logicalJob'].endswith('light') and frame['worker'] == f'pilot-{index}' for row in selected for frame in row['assignmentOrder'])} for index in (1, 2, 3)}})
    responses = Counter()
    for row in results: responses.update(row['httpResponses'])
    return {'byMode': summaries, 'jobCount': sum(len(row['jobFlows']) for row in results),
        'httpResponses': dict(responses),
        'maximumSubmissionLatenessSeconds': max(row['maxSubmissionLateness'] for row in results),
        'maximumMidpointClockRangeSeconds': max(row['clock']['midpointOffsetRangeSeconds'] for row in results),
        'invalidConstantClockIntersections': sum(not row['clock']['constantOffsetIntersectionValid'] for row in results),
        'observedWallSeconds': (root / 'runs.json').stat().st_mtime - epoch(load(root / 'environment.json')['recordedAt']),
        'sumTrialSecondsBeforeCleanup': sum(row['elapsedSeconds'] for row in runs if row['status'] == 'completed'),
        'spareConditionObservedRuns': sum(row['conditionCheck'].get('spareConditionObserved', False) for row in results),
        'sameCreationOrderComparisons': sum(row['jobCreationOrder'] == next(ref['jobCreationOrder'] for ref in results
            if ref['scenario'] == row['scenario'] and ref['round'] == row['round'] and ref['mode'] == 'A') for row in results)}


def diagnostic_examples(results, root):
    """대표 악화 사례의 숫자는 정책 입력이 아니라 완료된 로그의 해석에만 쓴다."""
    sparse = next(row for row in results if row['name'] == 'X-S3-r03-C')
    first = sparse['assignmentOrder'][0]
    choice = next(row for row in sparse['selectionEvents'] if row['attemptId'] == first['attemptId'])
    folder = root / sparse['name']
    workers = load(folder / 'workers.json')
    fastest = max(workers, key=lambda row: row['cpu_cores'])
    registrations = [row for row in events((folder / 'server.log').read_text(encoding='utf-8'))
                     if row['event'] == 'receive_registered' and row['workerId'] == fastest['id']]
    before = [row for row in registrations if row['nano'] < choice['nano']]
    after = [row for row in registrations if row['nano'] > choice['nano']]
    sparse_case = {'name': sparse['name'], 'selectedWorker': first['worker'],
        'selectedCores': sparse['workerCores'][first['worker']], 'fastestWorker': fastest['name'],
        'candidateCores': [next(worker['cpu_cores'] for worker in workers if worker['id'] == wid) for wid in choice['candidates']],
        'fastestPreviousRegistrationSeconds': (before[-1]['nano'] - choice['nano']) / 1e9,
        'fastestNextRegistrationSeconds': (after[0]['nano'] - choice['nano']) / 1e9}
    examples = [sparse_case]
    for condition, jobs in [('X-S4-r04', ('1-heavy', '3-heavy', '5-heavy', '9-heavy')), ('X-S5-r05', ('1-heavy',))]:
        modes = []
        for mode in 'BC':
            run = next(row for row in results if row['name'] == condition + '-' + mode)
            origin = run['assignmentOrder'][0]['assignedEpoch']
            modes.append({'mode': mode, 'jobFlows': {job: run['jobFlows'][job] for job in jobs},
                'frames': [{**frame, 'cores': run['workerCores'][frame['worker']],
                    'assignedOffset': frame['assignedEpoch'] - origin,
                    'renderSeconds': frame['renderEnd'] - frame['renderBegin']}
                    for frame in run['assignmentOrder'] if frame['logicalJob'] in jobs]})
        examples.append({'name': condition, 'modes': modes})
    return examples


def summarize(root):
    runs = load(root / 'runs.json')
    expected = {row[0] for row in main_combinations()}
    completed = [row for row in runs if row['status'] == 'completed']
    assert Counter(row['name'] for row in completed) == Counter(expected), '54개 본 실험을 중복 없이 모두 완료해야 합니다.'
    results, binary_hashes, coverage = [], set(), []
    expected_image = load(root / 'environment.json')['baseImage']
    expected_source = load(root / 'protocol.json')['sourceSha256']
    assert digest(root / 'measurement-tool.py') == expected_source
    for run in completed:
        folder = root / run.get('artifact', run['name'])
        manifest = load(folder / 'manifest.json')
        binary_hashes.add((manifest['serverJarSha256'], json.dumps(manifest['workerJars'], sort_keys=True)))
        assert manifest['inputHashes'] == EXPECTED_HASHES
        assert manifest['measurementToolSha256'] == expected_source
        value = analyze(folder)
        value['name'] = run['name']
        value['scenario'] = '-'.join(run['name'].split('-')[:2])
        value['round'] = int(run['name'].split('-')[2][1:])
        database = load(folder / 'measurement-database.json')
        frame_count = len(database['task'])
        assert len(database['task_attempt']) == frame_count
        assert all(row['attempt_number'] == 1 and row['status'] == 'COMPLETED' for row in database['task_attempt'])
        required = ['assignment_to_receive', 'preparation', 'authorization', 'blend_load', 'render_including_save']
        if run['mode'] != 'A': required += ['receive_to_durable_receipt', 'receive_to_ack_commit', 'ack_response_to_durable_ack']
        assert all(value['stages'][stage]['n'] == frame_count for stage in required), '단계 계측 누락'
        for index, cpu in enumerate(manifest['cores'], 1):
            resource = load(folder / f'worker-{index}-resources.json')
            assert resource['NanoCpus'] == cpu * 1_000_000_000 and not resource['State']['OOMKilled']
            assert resource['image'] == expected_image
        for attempt in database['task_attempt']:
            native = events((folder / f'server/outputs/attempt-logs/{attempt["id"]}.log').read_text(encoding='utf-8'))
            assert sum(event['event'] == 'render_begin' for event in native) == 1
            assert sum(event['event'] == 'render_end' for event in native) == 1
        assert len(set(load(folder / 'kernel-clocks.json').values())) == 1
        server_events = events((folder / 'server.log').read_text(encoding='utf-8'))
        submissions = load(folder / 'measurement-submissions.json')
        commits = {row['jobId']: row['nano'] for row in server_events if row['event'] == 'job_committed'}
        finishes = {row['jobId']: row['nano'] for row in server_events if row['event'] == 'job_completed'}
        if value['scenario'] == 'X-S3':
            gaps = [(commits[b['jobId']] - finishes[a['jobId']]) / 1e9 for a, b in zip(submissions, submissions[1:])]
            value['conditionCheck'] = {'previousJobFinishedBeforeNextCommitSeconds': gaps, 'spareConditionObserved': min(gaps) > 0}
        else:
            pending, maximum = 0, 0
            frames = {row['jobId']: row['frames'] for row in submissions}
            attempt_ids = {row['id'] for row in database['task_attempt']}
            for event in sorted(server_events, key=lambda row: row['nano']):
                if event['event'] == 'job_committed' and event['jobId'] in frames: pending += frames[event['jobId']]
                if event['event'] == 'assignment_committed' and event['attemptId'] in attempt_ids: pending -= 1
                maximum = max(maximum, pending)
            value['conditionCheck'] = {'maximumPendingFramesFromCommitObservations': maximum}
        value['elapsedBeforeCleanupSeconds'] = run['elapsedSeconds']
        value['workerStartOrder'] = manifest['workerStartOrder']
        value['workerCores'] = {row['name']: row['cpu_cores'] for row in load(folder / 'workers.json')}
        value['rawFolder'] = folder.as_posix()
        coverage.append({'name': run['name'], 'frames': frame_count, 'stageCounts': {stage: value['stages'][stage]['n'] for stage in required}})
        results.append(value)
    assert len(binary_hashes) == 1, '본 실험 중 실행 바이너리가 바뀌었습니다.'
    comparisons, aggregates = [], []
    for scenario in ('X-S3', 'X-S4', 'X-S5'):
        for mode, reference in (('B', 'A'), ('C', 'A'), ('C', 'B')):
            paired = []
            for round_index in range(1, 7):
                a = next(row for row in results if row['scenario'] == scenario and row['round'] == round_index and row['mode'] == mode)
                b = next(row for row in results if row['scenario'] == scenario and row['round'] == round_index and row['mode'] == reference)
                changes = {job: a['jobFlows'][job] - b['jobFlows'][job] for job in a['jobFlows']}
                placements = lambda run: {(row['logicalJob'], row['frameNumber']): row['worker'] for row in run['assignmentOrder']}
                left, right = placements(a), placements(b)
                paired.append({'scenario': scenario, 'round': round_index, 'contrast': mode + '-' + reference,
                    'meanFlowDelta': a['flow']['mean'] - b['flow']['mean'], 'p95Delta': a['flow']['p95'] - b['flow']['p95'],
                    'makespanDelta': a['makespan'] - b['makespan'], 'maximumJobDelay': max(changes.values()),
                    'jobChanges': changes, 'sameJobCreationOrder': a['jobCreationOrder'] == b['jobCreationOrder'],
                    'httpDelta': a['httpRequestCount'] - b['httpRequestCount'], 'sqlDelta': a['dbStatementCalls'] - b['dbStatementCalls'],
                    'workerPlacementChanges': [{'job': key[0], 'frame': key[1], 'selectedWorker': left[key], 'referenceWorker': right[key]} for key in left if left[key] != right[key]]})
            comparisons.extend(paired)
            aggregates.append({'scenario': scenario, 'contrast': mode + '-' + reference,
                'metrics': {key: paired_interval([row[key] for row in paired]) for key in ('meanFlowDelta', 'p95Delta', 'makespanDelta', 'httpDelta', 'sqlDelta')},
                'worstIndividualJobDelay': max(row['maximumJobDelay'] for row in paired),
                'jobKindChanges': {kind: paired_interval([statistics.mean(delta for job, delta in row['jobChanges'].items() if job.endswith(kind)) for row in paired]) for kind in ('heavy', 'light')},
                'unchangedPlacementBlocks': [row['round'] for row in paired if not row['workerPlacementChanges']],
                'worstJob': max(({'round': row['round'], 'job': job, 'delta': delta} for row in paired for job, delta in row['jobChanges'].items()), key=lambda row: row['delta'])})
    compact = [{key: value for key, value in row.items() if key not in ('phases', 'selectionEvents')} for row in results]
    report = {'scope': '실제 Blender 본 실험 54회; 예비 및 계측 진단 제외',
        'rawRoot': root.as_posix(), 'results': compact, 'comparisons': comparisons, 'aggregates': aggregates,
        'coverage': coverage, 'diagnostics': diagnostic_examples(results, root), 'auxiliary': auxiliary_summary(results, root, runs), 'binaryHashes': list(binary_hashes), 'failedRuns': [row for row in runs if row['status'] != 'completed']}
    save(root / 'main-summary.json', report)
    raw = [{'path': path.relative_to(root).as_posix(), 'bytes': path.stat().st_size, 'sha256': digest(path)}
           for path in sorted(root.rglob('*')) if path.is_file() and path.name != 'raw-file-manifest.json']
    save(root / 'raw-file-manifest.json', {'files': raw, 'count': len(raw), 'bytes': sum(row['bytes'] for row in raw)})
    report['rawManifestSha256'] = digest(root / 'raw-file-manifest.json')
    return report


def overhead_summary(root):
    runs = load(root / 'runs.json')
    results = [analyze(root / row.get('artifact', row['name']), 'overhead') for row in runs if row['status'] == 'completed']
    assert len(results) == 12
    values = []
    for mode in 'ABC':
        selected = [row for row in results if row['mode'] == mode]
        on = [row['databaseFlow']['mean'] for row in selected if row['instrument']]
        off = [row['databaseFlow']['mean'] for row in selected if not row['instrument']]
        delta = statistics.mean(on) - statistics.mean(off)
        values.append({'mode': mode, 'on': on, 'off': off, 'onMean': statistics.mean(on), 'offMean': statistics.mean(off),
                       'deltaSeconds': delta, 'deltaPercent': delta / statistics.mean(off) * 100,
                       'definition': '동일 DB Job.created_at → finished_at'})
    save(root / 'overhead-summary.json', {'scope': '계측 비용 진단; 모드별 on/off 각 2회, 본 실험 표본 제외', 'modes': values})
    return values


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--overhead-root', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    report = summarize(args.root)
    if args.overhead_root: report['overhead'] = overhead_summary(args.overhead_root)
    write_evidence(args.output, report)
    print('본 실험 54회 집계 완료')


if __name__ == '__main__': main()
