"""#94 실측 원본에서 공개할 비교 요약을 만든다."""

import argparse
from pathlib import Path
import statistics

import measure_local as common
from measure_claim94 import ORDERS, events


def median(values):
    values = [value for value in values if value is not None]
    return statistics.median(values) if values else None


def compact_resources(resources, service):
    record = resources['services'].get(service, {})
    return {'samples': record.get('samples', 0), 'coverage': record.get('coverage'),
            'stats_interval_median_seconds': record.get('actual_interval_seconds', {}).get('median'),
            'cpu_percent_one_logical_cpu': record.get('cpu_percent_one_logical_cpu'),
            'memory_mib': record['memory_bytes'] / 1024 ** 2 if record.get('memory_bytes') is not None else None}


def in_window(rows, start, end, suffix, status):
    return [row for row in rows if row['event'] == 'response' and row['path'].endswith(suffix)
            and row.get('status') == status and start <= common.timestamp(row['started_at']) < end]


def summarize(root):
    plan = common.read(root / 'plan.json')
    periods = {}
    for index, interval in enumerate((interval for order in ORDERS for interval in order), 1):
        period = periods.setdefault(interval, {'idle': [], 'render': []})
        idle_dir = root / 'idle' / f'{index:02d}-{interval}'
        run_dir = root / 'runs' / f'{index:02d}-normal'
        if (idle_dir / 'summary.json').exists():
            data = common.read(idle_dir / 'summary.json')
            window = common.read(idle_dir / 'window.json')
            start, end = map(common.timestamp, (window['start'], window['end']))
            empty = in_window(events(idle_dir), start, end, '/tasks/claim', 204)
            successful_workers = {row['worker_id'] for row in empty}
            # 기존 등록이 재기동 직후까지 신선할 수 있으므로 첫 실제 claim의 시각을 원본에서 확인한다.
            before = [row for row in events(idle_dir) if row.get('status') == 204
                      and row['path'].endswith('/tasks/claim') and common.timestamp(row['started_at']) < start]
            known_ready = {row['worker_id'] for row in before}
            delta_seconds = common.timestamp(data['db_after']['at']) - common.timestamp(data['db_before']['at'])
            period['idle'].append({'index': index, 'expected': data['expected_claims'],
                'claim_count': data['requests']['claim']['total'], 'empty_count': len(empty),
                'empty_claim_median_ms': median(1000 * row['elapsed_seconds'] for row in empty),
                'heartbeat': data['requests']['heartbeat'], 'claim_worker_count': len(successful_workers),
                'workers_seen_claiming_before_window': len(known_ready & successful_workers),
                'db_counter_window_seconds': delta_seconds, 'db_delta': data['db_delta'],
                'db_transactions_per_second': (data['db_delta']['xact_commit'] + data['db_delta']['xact_rollback']) /
                                              delta_seconds if delta_seconds > 0 else None,
                'server': compact_resources(data['resources'], 'server'),
                'postgres': compact_resources(data['resources'], 'postgres'),
                'collector_errors': len(data['resources']['errors'])})
        if (run_dir / 'claim.json').exists():
            data = common.read(run_dir / 'claim.json')
            analysis = common.read(run_dir / 'analysis.json')
            snapshot = common.read(run_dir / 'database.json')
            created = common.timestamp(snapshot['job'][0]['created_at'])
            rows = events(idle_dir) + events(run_dir)
            anchor = next((row for row in rows if row.get('started_at') == data['phase']['anchor_claim_started_at']
                           and row.get('status') == 204 and row['path'].endswith('/tasks/claim')), None)
            preceding = [created - common.timestamp(row['started_at']) for row in rows if anchor
                         and row.get('worker_id') == anchor['worker_id'] and row.get('status') == 204
                         and row['path'].endswith('/tasks/claim') and common.timestamp(row['started_at']) <= created]
            period['render'].append({'index': index, 'job_id': analysis['job_id'], 'job_seconds': data['job_seconds'],
                'target_phase': data['phase']['target_fraction'], 'since_anchor_worker_last_empty_claim_seconds':
                    min(preceding, default=None),
                'waits': data['waits'], 'claim': data['requests']['claim'], 'heartbeat': data['requests']['heartbeat'],
                'expired_attempts': data['expired_attempts'], 'outputs_verified': len(analysis['files']),
                'server': compact_resources(analysis['resources'], 'server'),
                'postgres': compact_resources(analysis['resources'], 'postgres'),
                'collector_errors': len(analysis['resources']['errors'])})
    lock_log = root / 'postgres.log'
    lock_messages = lock_log.read_text(encoding='utf-8').splitlines() if lock_log.exists() else None
    return {'product_sha': plan['product_sha'], 'images': plan['images'], 'tool_sha256': plan['tools'],
            'input_sha256': plan['input_sha256'], 'collector_mode': plan['collector_mode'],
            'session': common.read(root / 'session-end.json'), 'periods_millis': periods,
            'postgres_logged_lock_waits': sum('still waiting for' in line and 'lock' in line.lower()
                                              for line in lock_messages) if lock_messages is not None else None,
            'archive': common.read(root / 'archive.json'),
            'cleanup': common.read(root / 'resource-cleanup.json') if (root / 'resource-cleanup.json').exists() else None,
            'stopped_on_error': (root / 'error.txt').exists()}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    common.write(args.output, summarize(args.root))
