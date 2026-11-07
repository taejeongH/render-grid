"""Worker 수 확대 측정의 비공개 원본에서 공개 요약을 만든다."""

import argparse
from pathlib import Path
from statistics import median

import measure_local as common
from measure_claim94 import events
from summarize_claim94 import compact_resources


def span(values):
    values = [value for value in values if value is not None]
    return {'n': len(values), 'min': min(values), 'median': median(values), 'max': max(values)} if values else {'n': 0}


def idle_row(directory):
    data = common.read(directory / 'summary.json')
    window = common.timestamp(data['db_after']['at']) - common.timestamp(data['db_before']['at'])
    delta = data['db_delta']
    return {'expected_claims': data['expected_claims'], 'requests': data['requests'],
            'expected_worker_ids': sorted(data['registrations'].values()),
            'observed_worker_ids': data['observed_worker_ids'],
            'db_counter_window_seconds': window, 'db_delta': delta,
            'transactions_per_second': (delta['xact_commit'] + delta['xact_rollback']) / window if window > 0 else None,
            'server': compact_resources(data['resources'], 'server'),
            'postgres': compact_resources(data['resources'], 'postgres'),
            'collector_errors': len(data['resources']['errors'])}


def render_row(directory, idle_dir):
    data = common.read(directory / 'claim-scale.json')
    resource = common.read(directory / 'analysis.json')['resources']
    snapshot = common.read(directory / 'database.json')
    created = common.timestamp(snapshot['job'][0]['created_at'])
    rows = events(idle_dir) + events(directory)
    empty = [row for row in rows if row.get('status') == 204 and row['path'].endswith('/tasks/claim')]
    anchor = next((row for row in empty if row['started_at'] == data['phase']['anchor_claim_started_at']), None)
    preceding = [created - common.timestamp(row['started_at']) for row in empty if anchor
                 and row.get('worker_id') == anchor['worker_id'] and common.timestamp(row['started_at']) <= created]
    return {key: data[key] for key in ('requests', 'expired_attempts', 'waits', 'job_seconds', 'verified_outputs')} | {
        'job_id': snapshot['job'][0]['id'], 'target_phase': data['phase']['target_fraction'],
        'since_anchor_worker_last_empty_claim_seconds': min(preceding, default=None),
        'server': compact_resources(resource, 'server'), 'postgres': compact_resources(resource, 'postgres'),
        'collector_errors': len(data['resource_errors'])}


def by_condition(rows):
    groups = {}
    for row in rows:
        key = f'{row["workers"]}x{row["interval_ms"]}'
        groups.setdefault(key, []).append(row)
    output = {}
    for key, group in groups.items():
        idle = [row['idle'] for row in group if 'idle' in row]
        render = [row['render'] for row in group if 'render' in row]
        output[key] = {
            'idle_count': len(idle), 'render_count': len(render),
            'empty_claims': [row['requests']['claim']['204']['n'] for row in idle],
            'empty_claim_response_medians_ms': span(row['requests']['claim']['204']['median_ms'] for row in idle),
            'successful_claim_response_medians_ms': span(row['requests']['claim']['200']['median_ms'] for row in render),
            'assignment_wait_seconds': span(wait['task_created_to_assigned_seconds'] for row in render
                                             for wait in row['waits'] if wait['slot_shortage_excluded']),
            'assignments_excluded': sum(not wait['slot_shortage_excluded'] for row in render for wait in row['waits']),
            'transactions_per_second': span(row['transactions_per_second'] for row in idle),
            'idle_server_cpu': span(row['server']['cpu_percent_one_logical_cpu'] for row in idle),
            'idle_postgres_cpu': span(row['postgres']['cpu_percent_one_logical_cpu'] for row in idle),
        }
    return output


def summarize(root):
    plan = common.read(root / 'plan.json')
    rows = []
    for index, condition in enumerate(plan['conditions'], 1):
        idle_dir = root / 'idle' / f'{index:02d}'
        render_dir = root / 'runs' / f'{index:02d}-normal'
        row = {'index': index, **condition}
        if (idle_dir / 'summary.json').exists():
            idle = common.read(idle_dir / 'summary.json')
            if 'observed_worker_ids' in idle:
                row['idle'] = idle_row(idle_dir)
        if (render_dir / 'claim-scale.json').exists():
            row['render'] = render_row(render_dir, idle_dir)
        rows.append(row)
    logs = root / 'postgres.log'
    waits_logged = None if not logs.exists() else sum('still waiting for' in line and 'lock' in line.lower()
        for line in logs.read_text(encoding='utf-8').splitlines())
    return {key: plan[key] for key in ('product_sha', 'input_sha256', 'images', 'collector_mode', 'collector_services',
                                      'tools', 'previous_plan_sha256')} | {
        'session': common.read(root / 'session-end.json'), 'archive': common.read(root / 'archive.json'),
        'cleanup': common.read(root / 'resource-cleanup.json') if (root / 'resource-cleanup.json').exists() else None,
        'stopped_on_error': (root / 'error.txt').exists(), 'postgres_logged_lock_waits': waits_logged,
        'conditions': by_condition(rows), 'runs': rows}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    common.write(args.output, summarize(args.root))
