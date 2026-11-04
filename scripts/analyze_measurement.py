"""기존 DB 스냅샷의 Job·Attempt 기록을 오프라인으로 요약한다."""

import argparse
from collections import Counter
from datetime import datetime
import json
from pathlib import Path


class InputError(ValueError):
    """측정 입력 계약을 위반한 경우를 나타낸다."""


def require(condition, message):
    if not condition:
        raise InputError(message)


def integer(value, label, minimum=1):
    require(type(value) is int and value >= minimum,
            f'{label}: {minimum} 이상의 정수가 필요합니다.')
    return value


# 시간대가 있는 기록만 허용해 서로 다른 실행 환경의 시각 차이가 지표에 섞이지 않게 한다.
def timestamp(value, label):
    if value is None:
        return None
    require(isinstance(value, str), f'{label}: 시간대가 있는 시각 문자열이 필요합니다.')
    try:
        result = datetime.fromisoformat(value.replace('Z', '+00:00'))
    except ValueError as error:
        raise InputError(f'{label}: 올바른 시각이 아닙니다.') from error
    require(result.tzinfo is not None, f'{label}: 시간대가 필요합니다.')
    return result


# 미수집 시각은 추정하지 않고 null로 유지하며 역전된 시간은 입력 오류로 구분한다.
def seconds(start, end, label):
    if start is None or end is None:
        return None
    result = (end - start).total_seconds()
    require(result >= 0, f'{label}: 종료 시각이 시작 시각보다 빠릅니다.')
    return result


def check_status(value, allowed, label):
    require(isinstance(value, str) and value in allowed, f'알 수 없는 {label} 상태입니다.')


# 행 ID 중복과 필수 필드 누락을 거부해 불완전한 스냅샷을 정상 측정으로 해석하지 않는다.
def rows(snapshot, table, fields):
    require(table in snapshot and isinstance(snapshot[table], list),
            f'{table}: 행 배열이 필요합니다.')
    result = {}
    for row in snapshot[table]:
        require(isinstance(row, dict) and fields <= row.keys(),
                f'{table}: 필수 필드가 누락되었습니다: {sorted(fields)}')
        row_id = integer(row['id'], f'{table}.id')
        require(row_id not in result, f'{table}: 중복 ID입니다: {row_id}')
        result[row_id] = row
    return result


# 스냅샷의 참조·상태·시간 순서를 검증한 뒤 관측 가능한 시간만 계산한다. DB나 서버 상태는 바꾸지 않는다.
def analyze(snapshot, job_id):
    require(isinstance(snapshot, dict), '입력 최상위는 객체여야 합니다.')
    integer(job_id, 'job_id')
    jobs = rows(snapshot, 'job', {'id', 'status', 'created_at', 'started_at', 'finished_at'})
    tasks = rows(snapshot, 'task', {'id', 'job_id', 'status', 'execution_round'})
    attempts = rows(snapshot, 'task_attempt', {
        'id', 'task_id', 'worker_id', 'execution_round', 'attempt_number', 'status',
        'assigned_at', 'started_at', 'finished_at', 'execution_duration_millis'})
    for task in tasks.values():
        require(integer(task['job_id'], 'task.job_id') in jobs,
                'Task가 참조한 Job이 누락되었습니다.')
    for attempt in attempts.values():
        require(integer(attempt['task_id'], 'attempt.task_id') in tasks,
                'Attempt가 참조한 Task가 누락되었습니다.')
    require(job_id in jobs, f'Job을 찾을 수 없습니다: {job_id}')
    selected_tasks = {key: row for key, row in tasks.items() if row['job_id'] == job_id}
    require(bool(selected_tasks), 'Job에 속한 Task가 없습니다.')
    job = jobs[job_id]
    check_status(job['status'], {'PENDING', 'RUNNING', 'COMPLETED', 'PARTIALLY_COMPLETED',
                                'FAILED', 'CANCELLING', 'CANCELLED'}, 'Job')
    for task in selected_tasks.values():
        integer(task['execution_round'], 'task.execution_round')
        check_status(task['status'], {'PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED'}, 'Task')
    if job['status'] == 'COMPLETED':
        require(all(task['status'] == 'COMPLETED' for task in selected_tasks.values()),
                'COMPLETED Job에 미완료 Task가 있습니다.')
    created = timestamp(job['created_at'], 'job.created_at')
    require(created is not None, 'job.created_at은 null일 수 없습니다.')
    started = timestamp(job['started_at'], 'job.started_at')
    finished = timestamp(job['finished_at'], 'job.finished_at')
    seconds(created, started, 'Job 시작')
    elapsed = seconds(created, finished, 'Job 종료')
    active_elapsed = seconds(started, finished, 'Job 실행')
    selected_attempts = [row for row in attempts.values() if row['task_id'] in selected_tasks]
    attempt_metrics = []
    groups = {}
    for attempt in selected_attempts:
        integer(attempt['worker_id'], 'attempt.worker_id')
        execution_round = integer(attempt['execution_round'], 'attempt.execution_round')
        require(execution_round <= selected_tasks[attempt['task_id']]['execution_round'],
                'Attempt 실행 주기가 현재 Task 실행 주기보다 큽니다.')
        integer(attempt['attempt_number'], 'attempt.attempt_number')
        check_status(attempt['status'], {'ASSIGNED', 'RUNNING', 'COMPLETED', 'FAILED',
                                        'CANCELLED', 'EXPIRED'}, 'Attempt')
        assigned = timestamp(attempt['assigned_at'], 'attempt.assigned_at')
        require(assigned is not None, 'attempt.assigned_at은 null일 수 없습니다.')
        attempt_started = timestamp(attempt['started_at'], 'attempt.started_at')
        attempt_finished = timestamp(attempt['finished_at'], 'attempt.finished_at')
        require((attempt['status'] in {'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'})
                == (attempt_finished is not None), 'Attempt 상태와 종료 시각이 일치하지 않습니다.')
        duration = attempt['execution_duration_millis']
        if duration is not None:
            integer(duration, 'attempt.execution_duration_millis', minimum=0)
        seconds(attempt_started, attempt_finished, 'Attempt 시작→종료')
        metric = {
            'attempt_id': attempt['id'], 'task_id': attempt['task_id'],
            'worker_id': attempt['worker_id'], 'execution_round': execution_round,
            'attempt_number': attempt['attempt_number'], 'status': attempt['status'],
            'assignment_to_start_seconds': seconds(assigned, attempt_started, '할당→시작'),
            'assignment_to_finish_seconds': seconds(assigned, attempt_finished, '할당→종료'),
            'execution_duration_millis': duration,
        }
        attempt_metrics.append(metric)
        groups.setdefault(attempt['task_id'], []).append((attempt, assigned, attempt_finished))
    # 이전 종료부터 다음 할당까지는 Backoff와 대기 시간이 합쳐진 값이다. 기록에 없는 구성 요소는 추정하지 않는다.
    gaps = []
    for task in selected_tasks.values():
        require(task['status'] == 'PENDING' or task['status'] == 'CANCELLED'
                or task['id'] in groups, '실행한 Task의 Attempt 이력이 누락되었습니다.')
    for task_id, history in sorted(groups.items()):
        history.sort(key=lambda item: item[0]['attempt_number'])
        numbers = [item[0]['attempt_number'] for item in history]
        require(len(numbers) == len(set(numbers)), 'Task 내 Attempt 순번이 중복되었습니다.')
        require(numbers == list(range(1, len(history) + 1)),
                'Task의 전체 Attempt 이력이 필요합니다. 순번이 누락되었습니다.')
        for previous, following in zip(history, history[1:]):
            old, _, old_finished = previous
            new, new_assigned, _ = following
            require(old_finished is not None, '다음 Attempt가 있지만 이전 종료 시각이 없습니다.')
            require(new['execution_round'] >= old['execution_round'],
                    'Attempt 실행 주기가 역전되었습니다.')
            gap = seconds(old_finished, new_assigned, '이전 종료→다음 할당')
            gaps.append({
                'task_id': task_id, 'previous_attempt_id': old['id'],
                'next_attempt_id': new['id'],
                'same_execution_round': old['execution_round'] == new['execution_round'],
                'finish_to_assignment_seconds': gap,
                'backoff_seconds': None, 'post_backoff_assignment_seconds': None,
            })
    completed = sum(task['status'] == 'COMPLETED' for task in selected_tasks.values())
    terminal = job['status'] in {'COMPLETED', 'PARTIALLY_COMPLETED', 'FAILED', 'CANCELLED'}
    require(terminal == (finished is not None), 'Job 상태와 종료 시각이 일치하지 않습니다.')
    return {
        'schema_version': 1, 'job_id': job_id, 'job_status': job['status'],
        'task_count': len(selected_tasks), 'completed_task_count': completed,
        'task_status_counts': dict(sorted(Counter(t['status'] for t in selected_tasks.values()).items())),
        'attempt_count': len(selected_attempts),
        'execution_duration_sample_count': sum(a['execution_duration_millis'] is not None
                                               for a in selected_attempts),
        'job_created_to_finished_seconds': elapsed,
        'job_started_to_finished_seconds': active_elapsed,
        'completed_tasks_per_second': completed / elapsed if elapsed and terminal else None,
        'attempts': sorted(attempt_metrics, key=lambda row: (row['task_id'], row['attempt_number'])),
        'attempt_gaps': gaps,
        'unavailable_metrics': [
            'fault_to_detection_seconds', 'detection_to_recovery_seconds',
            'fault_to_completion_seconds', 'historical_backoff_seconds',
            'post_backoff_assignment_seconds', 'cpu_time_weighted_utilization',
            'memory_time_weighted_utilization', 'output_hash_integrity',
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot', type=Path, help='audit_mvp.py와 같은 테이블별 JSON 스냅샷')
    parser.add_argument('--job-id', required=True, type=int, help='분석할 Job ID')
    args = parser.parse_args()
    try:
        snapshot = json.loads(args.snapshot.read_text(encoding='utf-8-sig'))
        result = analyze(snapshot, args.job_id)
    except (InputError, ValueError, OSError) as error:
        parser.exit(2, f'측정 입력 처리 실패: {error}\n')
    print(json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False))


if __name__ == '__main__':
    main()
