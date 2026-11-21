"""#114 실제 Blender 원본에서 commit 이벤트와 렌더 로그를 연결해 집계한다."""

import argparse
from collections import Counter
import json
import math
import re
from pathlib import Path
import statistics

from measure_delivery_pilot import events, epoch, save


def distribution(values):
    if not values: return {'n': 0, 'median': None, 'p95': None}
    values = sorted(values)
    return {'n': len(values), 'mean': statistics.mean(values), 'median': statistics.median(values),
            'p95': values[math.ceil(.95 * len(values)) - 1], 'min': values[0], 'max': values[-1]}


def load(path): return json.loads(path.read_text(encoding='utf-8'))


def analyze(folder, label='measurement', transaction_control_ids=()):
    manifest = load(folder / 'manifest.json')
    submissions = load(folder / f'{label}-submissions.json')
    database = load(folder / f'{label}-database.json')
    window = load(folder / f'{label}-window.json')
    initial_clocks = load(folder / 'clock-before.json')
    final_clocks = load(folder / f'clock-{label}-after.json')
    clocks = initial_clocks + final_clocks
    offset = statistics.median([(r['offsetLow'] + r['offsetHigh']) / 2 for r in clocks])
    clock_low, clock_high = max(r['offsetLow'] for r in clocks), min(r['offsetHigh'] for r in clocks)
    begin = window['beginEpoch'] + statistics.median([(r['offsetLow'] + r['offsetHigh']) / 2 for r in initial_clocks])
    end = window['endEpoch'] + statistics.median([(r['offsetLow'] + r['offsetHigh']) / 2 for r in final_clocks])
    server_events = events((folder / 'server.log').read_text(encoding='utf-8', errors='replace'))
    job_ids = {r['jobId'] for r in submissions}
    committed = {r['jobId']: epoch(r['at']) for r in server_events if r['event'] == 'job_committed' and r['jobId'] in job_ids}
    completed = {r['jobId']: epoch(r['at']) for r in server_events if r['event'] == 'job_completed' and r['jobId'] in job_ids}
    commit_nanos = {r['jobId']: r['nano'] for r in server_events if r['event'] == 'job_committed' and r['jobId'] in job_ids}
    complete_nanos = {r['jobId']: r['nano'] for r in server_events if r['event'] == 'job_completed' and r['jobId'] in job_ids}
    database_committed = {r['id']: epoch(r['created_at']) for r in database['job']}
    database_completed = {r['id']: epoch(r['finished_at']) for r in database['job']}
    database_flows = {r['logicalJob']: database_completed[r['jobId']] - database_committed[r['jobId']] for r in submissions}
    if manifest['instrument']:
        assert job_ids == set(committed) == set(completed), 'Job commit 계측 누락'
    else:
        # on/off 비교는 양쪽 모두 아래 databaseFlow/databaseMakespan만 사용한다.
        committed = database_committed
        completed = database_completed
    use_database_timing = not manifest['instrument'] or label == 'overhead'
    flows = database_flows if use_database_timing else {r['logicalJob']:
        (complete_nanos[r['jobId']] - commit_nanos[r['jobId']]) / 1e9 for r in submissions}
    attempt_ids = {r['id'] for r in database['task_attempt']}
    worker_events = []
    for path in folder.glob('worker-*.log'):
        worker_events.extend(events(path.read_text(encoding='utf-8', errors='replace')))
    phases = {attempt: {} for attempt in attempt_ids}
    phase_nanos = {attempt: {} for attempt in attempt_ids}
    for row in server_events + worker_events:
        if row.get('attemptId') in attempt_ids:
            phases[row['attemptId']][row['event']] = epoch(row['at'])
            phase_nanos[row['attemptId']][row['event']] = row['nano']
    for attempt in attempt_ids:
        path = folder / f'server/outputs/attempt-logs/{attempt}.log'
        if path.exists():
            for row in events(path.read_text(encoding='utf-8', errors='replace')):
                phases[attempt][row['event']] = row['epochNanos'] / 1e9
                phase_nanos[attempt][row['event']] = row['nano']
    comparisons = [('assignment_to_receive', 'assignment_committed', 'worker_received'),
                   ('receive_to_durable_receipt', 'worker_received', 'receipt_stored'),
                   ('receive_to_ack_commit', 'worker_received', 'receipt_committed'),
                   ('ack_commit_to_ack_response', 'receipt_committed', 'ack_response'),
                   ('ack_response_to_durable_ack', 'ack_response', 'ack_stored'),
                   ('receive_to_preparation', 'worker_received', 'preparation_begin'),
                   ('preparation', 'preparation_begin', 'preparation_end'),
                   ('authorization', 'preparation_end', 'start_authorized'),
                   ('authorization_to_blend_load', 'start_authorized', 'blend_load_begin'),
                   ('authorization_to_render', 'start_authorized', 'render_begin'),
                   ('receive_to_render', 'worker_received', 'render_begin'),
                   ('blend_load', 'blend_load_begin', 'blend_load_end'),
                   ('blend_loaded_to_render', 'blend_load_end', 'render_begin'),
                   ('render_including_save', 'render_begin', 'render_end')]
    same_process = {'receive_to_durable_receipt', 'ack_response_to_durable_ack', 'receive_to_preparation', 'preparation', 'authorization', 'blend_load',
                    'blend_loaded_to_render', 'render_including_save'}
    stages = {name: distribution([(phase_nanos[key][b] - phase_nanos[key][a]) / 1e9 if name in same_process else p[b] - p[a]
                                 for key, p in phases.items() if a in p and b in p])
              for name, a, b in comparisons}
    worker_names = {r['id']: r['name'] for r in load(folder / 'workers.json')}
    task_job = {r['id']: r['job_id'] for r in database['task']}
    task_frames = {r['id']: r['frame_number'] for r in database['task']}
    job_labels = {r['jobId']: r['logicalJob'] for r in submissions}
    order = []
    for row in sorted(database['task_attempt'], key=lambda r: r['assigned_at']):
        p = phases[row['id']]
        order.append({'attemptId': row['id'], 'jobId': task_job[row['task_id']],
                      'logicalJob': job_labels[task_job[row['task_id']]], 'frameNumber': task_frames[row['task_id']],
                      'worker': worker_names[row['worker_id']],
                      'assignedEpoch': p.get('assignment_committed', epoch(row['assigned_at'])),
                      'renderBegin': p.get('render_begin'), 'renderEnd': p.get('render_end')})
    selection = [r for r in server_events if r['event'] == 'selection' and r['attemptId'] in attempt_ids]
    worker_cores = {r['id']: r['cpu_cores'] for r in load(folder / 'workers.json')}
    http_events = [r for r in server_events if r['event'] == 'http_begin' and begin <= epoch(r['at']) <= end]
    http_completed = [r for r in server_events if r['event'] == 'http_end' and begin <= epoch(r['at']) <= end]
    transactions = [r for r in server_events if r['event'] == 'assignment_transaction' and begin <= epoch(r['at']) <= end]
    cpu_rows = []
    resource_file = folder / 'resources.jsonl'
    if resource_file.exists():
        cpu_rows = [row for line in resource_file.read_text(encoding='utf-8').splitlines()
                    if window['beginEpoch'] <= (row := json.loads(line))['at'] <= window['endEpoch']]
    cpu_usage = {}
    for index, cores in enumerate(manifest['cores'], 1):
        samples = [float(r['CPUPerc'].rstrip('%')) / (cores * 100) for sample in cpu_rows for r in sample.get('rows', [])
                   if r['Name'].endswith(f'worker-{index}-1')]
        render_seconds = sum(max(0, min(end, r['renderEnd']) - max(begin, r['renderBegin']))
            for r in order if r['worker'] == f'pilot-{index}' and r['renderBegin'] is not None and r['renderEnd'] is not None)
        cpu_usage[f'worker-{index}'] = {'cpuQuotaUtilSamples': distribution(samples),
            'renderBusySeconds': render_seconds if manifest['instrument'] else None,
            'renderUtilization': render_seconds / (end - begin) if manifest['instrument'] else None}
    sql_rows = load(folder / f'{label}-queries.json')
    raw_sql_calls = sum(r['calls'] for r in sql_rows)
    control_calls = sum(r['calls'] for r in sql_rows if r['queryid'] in transaction_control_ids)
    result = {'name': folder.name, 'mode': manifest['mode'], 'instrument': manifest['instrument'],
        'flow': distribution(list(flows.values())), 'jobFlows': flows,
        'primaryTimingDefinition': 'DB created_at→finished_at' if use_database_timing else '서버 commit 관측 monotonic clock',
        'databaseFlow': distribution(list(database_flows.values())), 'databaseJobFlows': database_flows,
        'databaseMakespan': max(database_completed.values()) - min(database_committed.values()),
        'databaseTimingDefinition': 'Job.created_at부터 finished_at까지의 DB 저장 시각 차이; on/off 동일 정의이며 commit 관측과 다름',
        'observationSeconds': end - begin,
        'makespan': (max(complete_nanos.values()) - min(commit_nanos.values())) / 1e9 if not use_database_timing
                    else max(database_completed.values()) - min(database_committed.values()),
        'jobCreationOrder': [next(s['logicalJob'] for s in submissions if s['jobId'] == job) for job in sorted(committed)],
        'commitObservationOrder': [next(s['logicalJob'] for s in submissions if s['jobId'] == job) for job in sorted(committed, key=committed.get)],
        'firstAssignmentWait': distribution([min(r['assignedEpoch'] for r in order if r['jobId'] == j) - committed[j] for j in job_ids]),
        'jobCreationRequestSeconds': distribution([r['responseEpoch'] - r['requestEpoch'] for r in submissions]),
        'requestToJobCommitEstimate': distribution([committed[r['jobId']] - r['requestEpoch'] - offset for r in submissions]),
        'clientToCompletionEstimate': distribution([completed[r['jobId']] - r['requestEpoch'] - offset for r in submissions]),
        'stages': stages, 'phases': phases, 'assignmentOrder': order,
        'multipleCandidateChoices': sum(len(r['candidates']) > 1 for r in selection) if manifest['mode'] != 'A' else None,
        'heterogeneousCandidateChoices': sum(len({worker_cores[w] for w in r['candidates']}) > 1 for r in selection) if manifest['mode'] != 'A' else None,
        'selectionEvents': selection, 'httpBegins': dict(Counter(r['method'] + ' ' + re.sub(r'/\d+(?=/|$)', '/{id}', r['path']) for r in http_events)),
        'httpResponses': dict(Counter(str(r['status']) for r in http_completed)),
        'http204': sum(r['status'] == 204 for r in http_completed),
        'idle204': sum(r['status'] == 204 and r['path'].endswith(('/tasks/claim', '/tasks/receive')) for r in http_completed),
        'httpRequestCount': len(http_events),
        'httpRequestsPerSecond': len(http_events) / (end - begin),
        'assignmentTransactionSeconds': distribution([r['durationNanos'] / 1e9 for r in transactions]),
        'assignedTransactionSeconds': distribution([r['durationNanos'] / 1e9 for r in transactions if r['success'] and not r.get('empty')]),
        'emptyTransactionSeconds': distribution([r['durationNanos'] / 1e9 for r in transactions if r['success'] and r.get('empty')]),
        'emptyTransactions': sum(r.get('empty', False) for r in transactions),
        'dbStatementCalls': raw_sql_calls - control_calls,
        'dbRawSnapshotCalls': raw_sql_calls, 'transactionControlCallsExcluded': control_calls,
        'workerUsage': cpu_usage, 'maxSubmissionLateness': max(r['requestLateness'] for r in submissions),
        'clock': {'offsetEstimateSeconds': offset,
                  'tightestRoundtripSeconds': min(r['receivedEpoch'] - r['sentEpoch'] for r in clocks),
                  'offsetLow': clock_low, 'offsetHigh': clock_high, 'constantOffsetIntersectionValid': clock_low <= clock_high,
                  'midpointOffsetRangeSeconds': max((r['offsetLow'] + r['offsetHigh']) / 2 for r in clocks)
                        - min((r['offsetLow'] + r['offsetHigh']) / 2 for r in clocks)},
        'metricLimitations': ['DB 집계 구간은 통계 reset부터 완료 확인 직후까지로 제출 목표 구간보다 약간 넓다.',
             'HTTP는 MVC 접수 기준이며 인증 필터 이전 실패는 포함하지 않는다.',
             'Worker 슬롯 점유율 및 정확한 커넥션 획득/Lock 대기 분해는 미측정이다.',
             'CPU 사용률은 docker stats 표본 평균이며 정확한 코어·초 적분이 아니다.',
             '후보 수는 DB 후보 조회 시점이며 모든 후보의 최종 Lock 재검사를 뜻하지 않는다.']}
    save(folder / f'{label}-summary.json', result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--calibration', action='store_true')
    parser.add_argument('--overhead', action='store_true')
    args = parser.parse_args()
    label = 'overhead' if args.overhead else 'calibration' if args.calibration else 'measurement'
    control_file = args.root / 'transaction-control-statements.json'
    control_ids = {r['queryid'] for r in load(control_file)['rows']} if control_file.exists() else set()
    results = [analyze(path.parent, label, control_ids) for path in sorted(args.root.rglob(f'{label}-database.json'))]
    comparisons = []
    if not (args.calibration or args.overhead):
        for condition in sorted({r['name'].rsplit('-', 1)[0] for r in results}):
            modes = {r['mode']: r for r in results if r['name'].rsplit('-', 1)[0] == condition}
            if len(modes) != 3: continue
            for mode, reference in [('B', 'A'), ('C', 'A'), ('C', 'B')]:
                a, b = modes[mode], modes[reference]
                changes = {job: a['jobFlows'][job] - b['jobFlows'][job] for job in a['jobFlows']}
                a_frames = {(r['logicalJob'], r['frameNumber']): r['worker'] for r in a['assignmentOrder']}
                b_frames = {(r['logicalJob'], r['frameNumber']): r['worker'] for r in b['assignmentOrder']}
                placement_changes = [{'job': key[0], 'frame': key[1], 'referenceWorker': b_frames[key], 'selectedWorker': worker}
                                     for key, worker in a_frames.items() if b_frames[key] != worker]
                comparisons.append({'condition': condition, 'contrast': mode + '-' + reference,
                    'meanFlowDelta': a['flow']['mean'] - b['flow']['mean'], 'p95Delta': a['flow']['p95'] - b['flow']['p95'],
                    'makespanDelta': a['makespan'] - b['makespan'], 'maximumJobDelay': max(changes.values()),
                    'jobChanges': changes, 'sameJobCreationOrder': a['jobCreationOrder'] == b['jobCreationOrder'],
                    'workerPlacementChanges': placement_changes})
    save(args.root / 'summary.json', {'scope': '계측 on/off 진단이며 양쪽 모두 DB 저장 시각 정의다.' if args.overhead else '실제 Blender 예비 실험이며 반복 유의성 검정 대상이 아니다.',
         'results': results, 'comparisons': comparisons})
    print('분석 완료', len(results), '회', flush=True)


if __name__ == '__main__': main()
