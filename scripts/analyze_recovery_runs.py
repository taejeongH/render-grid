"""#54 실제 원시 기록의 복구 구간·자원 표본·조건별 분포를 분석한다."""

import argparse
from datetime import datetime
import gzip
import json
import math
from pathlib import Path
import re
import statistics

from analyze_measurement import analyze, require


def instant(value):
    # GNU date의 소수 구분 쉼표와 Java Instant의 나노초를 함께 수용한다.
    parsed = datetime.fromisoformat(value.replace(',', '.').replace('Z', '+00:00'))
    require(parsed.tzinfo is not None, '측정 시각에는 시간대가 필요합니다.')
    return parsed.timestamp()


def gap(start, end):
    return instant(end) - instant(start) if start and end else None


def read(path):
    return json.loads(text(path))


def text(path):
    if path.exists():
        return path.read_text(encoding='utf-8')
    return gzip.decompress(path.with_name(path.name + '.gz').read_bytes()).decode('utf-8')


def lines(path):
    return [json.loads(line) for line in text(path).splitlines() if line.strip()]


def clock_bounds(samples):
    require(bool(samples), '시계 표본이 없습니다.')
    bounds = [(instant(s['container_time']) - instant(s['after']),
               instant(s['container_time']) - instant(s['before'])) for s in samples]
    require(all(low <= high for low, high in bounds), '시계 측정 구간이 역전되었습니다.')
    # 양 끝 측정 사이의 임의 시계 점프를 배제할 수 없으므로 보수적으로 합집합을 쓴다.
    return {'offset_min_seconds': min(low for low, _ in bounds),
            'offset_max_seconds': max(high for _, high in bounds), 'samples': len(samples)}


def external_delay(server_time, fault, clocks):
    if not server_time or not fault:
        return None
    return {'min_seconds': instant(server_time) - instant(fault['after']) - clocks['offset_max_seconds'],
            'max_seconds': instant(server_time) - instant(fault['before']) - clocks['offset_min_seconds']}


def recovery_records(path):
    result = []
    for line in text(path).splitlines():
        if '{' not in line:
            continue
        row = json.loads(line[line.index('{'):])
        if row.get('event') in ('worker_detection', 'attempt_detection', 'detection_scan'):
            result.append(row)
    return result


def memory_bytes(value):
    match = re.fullmatch(r'([0-9]+(?:\.[0-9]+)?)(B|kB|KB|MB|GB|KiB|MiB|GiB|TiB)', value.strip())
    require(match is not None, f'Docker 메모리 표본 단위를 확인할 수 없습니다: {value}')
    units = {'B': 1, 'kB': 1000, 'KB': 1000, 'MB': 1000**2, 'GB': 1000**3,
             'KiB': 1024, 'MiB': 1024**2, 'GiB': 1024**3, 'TiB': 1024**4}
    return float(match[1]) * units[match[2]]


def resources(records, start, end, cpus=12, max_gap=5):
    groups = {}
    errors = [r for r in records if 'collector_error' in r]
    for row in records:
        if 'raw' not in row:
            continue
        at = instant(row['received_at'])
        if not instant(start) <= at <= instant(end):
            continue
        raw = row['raw']
        cpu = float(raw['CPUPerc'].removesuffix('%'))
        used, limit = [memory_bytes(part) for part in raw['MemUsage'].split('/')]
        require(math.isfinite(cpu) and cpu >= 0 and used >= 0 and limit >= 0, '유효하지 않은 자원 표본입니다.')
        groups.setdefault(raw['Name'], []).append((at, cpu, used, limit))
    output = {}
    for name, samples in sorted(groups.items()):
        samples.sort()
        covered = cpu_area = memory_area = 0
        gaps = []
        for previous, following in zip(samples, samples[1:]):
            elapsed = following[0] - previous[0]
            if elapsed > max_gap:
                gaps.append(elapsed)
                continue
            # 정지/재기동 또는 미수신 시 CLI의 0B/0B 표시는 실제 표본으로 집계하지 않는다.
            if previous[3] == 0 or following[3] == 0:
                continue
            # 표본 간 직전 값을 유지하며 5초 초과 공백은 보간하지 않는다.
            covered += elapsed
            cpu_area += previous[1] * elapsed
            memory_area += previous[2] * elapsed
        output[name] = {'samples': len(samples), 'covered_seconds': covered,
            'running_display_samples': sum(sample[3] > 0 for sample in samples),
            'unavailable_placeholder_samples': sum(sample[3] == 0 for sample in samples),
            'window_seconds': gap(start, end), 'long_gaps_seconds': gaps,
            'mean_cpu_percent_one_core': cpu_area / covered if covered else None,
            'mean_cpu_percent_capacity': cpu_area / covered / cpus if covered else None,
            'observed_core_seconds': cpu_area / 100,
            'observed_memory_byte_seconds': memory_area,
            'mean_memory_bytes': memory_area / covered if covered else None,
            'peak_memory_bytes': max(sample[2] for sample in samples),
            'memory_limits_bytes': sorted(set(sample[3] for sample in samples)),
            'max_interval_seconds': max((b[0] - a[0] for a, b in zip(samples, samples[1:])), default=None),
        }
    return {'containers': output, 'collector_errors': errors, 'host_cpu_count': cpus,
            'method': '직전 표시값 유지, 5초 초과 공백 및 0B/0B 미수신 표시 제외, 관측 구간만 시간 가중'}


def timeline(snapshot, samples, records, result, clocks):
    output = []
    for old in snapshot['task_attempt']:
        if old['status'] != 'EXPIRED':
            continue
        detection = [r for r in records if r.get('event') == 'attempt_detection'
                     and r.get('attempt_id') == old['id'] and r.get('result') == 'recovered']
        require(len(detection) == 1, 'EXPIRED Attempt의 유일한 커밋 후 감지 로그가 필요합니다.')
        offline = [r for r in records if r.get('event') == 'worker_detection'
                   and r.get('worker_id') == old['worker_id'] and r.get('result') == 'offline']
        reservations = [task['retry_available_at'] for sample in samples
                        for task in sample['database']['task']
                        if task['id'] == old['task_id'] and task['current_attempt_id'] == old['id']
                        and task['status'] == 'PENDING' and task['retry_available_at'] is not None]
        require(len(set(reservations)) <= 1, '같은 회수의 예약 시각이 변경되었습니다.')
        reservation = reservations[0] if reservations else None
        following = sorted([a for a in snapshot['task_attempt'] if a['task_id'] == old['task_id']
                            and a['execution_round'] == old['execution_round']
                            and a['attempt_number'] > old['attempt_number']], key=lambda a: a['attempt_number'])
        new = following[0] if following else None
        assigned = new['assigned_at'] if new else None
        completed = new['finished_at'] if new and new['status'] == 'COMPLETED' else None
        worker_detection = offline[0]['observed_at'] if offline else None
        row = {'old_attempt_id': old['id'], 'task_id': old['task_id'], 'worker_id': old['worker_id'],
            'execution_round': old['execution_round'],
            'next_attempt_id': new['id'] if new else None,
            'next_worker_id': new['worker_id'] if new else None,
            'H_offline': offline[0]['last_heartbeat_at'] if offline else None,
            'D_worker': worker_detection, 'L': detection[0]['lease_expires_at'],
            'D_attempt': detection[0]['observed_at'], 'R': old['finished_at'], 'B': reservation,
            'A': assigned, 'S': new['started_at'] if new else None, 'C': completed,
            'expiry_to_recovery_seconds': gap(old['lease_expires_at'], old['finished_at']),
            'detection_to_recovery_seconds': gap(detection[0]['observed_at'], old['finished_at']),
            'backoff_seconds': gap(old['finished_at'], reservation),
            'post_backoff_assignment_seconds': gap(reservation, assigned),
            'recovery_to_assignment_seconds': gap(old['finished_at'], assigned)}
        fault = result.get('fault')
        # 직접 주입 대상만 외부 F와 연결한다. 서버 종료는 관련된 모든 Attempt에 영향을 준다.
        if fault and (old['id'] == fault['attempt_id'] or result['condition'] == 'server_restart'):
            row['fault_to_attempt_detection'] = external_delay(row['D_attempt'], fault, clocks)
            row['fault_to_worker_detection'] = external_delay(worker_detection, fault, clocks)
            row['fault_to_completion'] = external_delay(completed, fault, clocks)
        output.append(row)
    return output


def summarize(values):
    values = [v for v in values if v is not None]
    return {'n': len(values), 'min': min(values) if values else None,
            'median': statistics.median(values) if values else None,
            'max': max(values) if values else None, 'values': values}


def audit_snapshot(snapshot):
    attempts = {a['id']: a for a in snapshot['task_attempt']}
    for task in snapshot['task']:
        active = [a for a in attempts.values() if a['task_id'] == task['id']
                  and a['status'] in ('ASSIGNED', 'RUNNING')]
        outputs = [o for o in snapshot['render_output'] if o['task_id'] == task['id']]
        require(len(active) <= 1 and len(outputs) <= 1, 'Task의 실행/결과가 중복되었습니다.')
        require((task['status'] == 'COMPLETED') == bool(outputs), '완료 Task와 확정 결과가 불일치합니다.')
        for output in outputs:
            attempt = attempts[output['attempt_id']]
            require(attempt['id'] == task['current_attempt_id'] and attempt['task_id'] == task['id']
                    and attempt['status'] == 'COMPLETED', '현재 소유권과 확정 결과가 불일치합니다.')
        expired = [a for a in attempts.values() if a['task_id'] == task['id'] and a['status'] == 'EXPIRED'
                   and a['execution_round'] == task['execution_round']]
        failed = [a for a in attempts.values() if a['task_id'] == task['id'] and a['status'] == 'FAILED'
                  and a['execution_round'] == task['execution_round']]
        require(0 <= task['retry_count'] <= 3, '자동 재시도 예산을 초과했습니다.')
        require(task['retry_count'] == min(len(expired) + len(failed), 3),
                '측정 작업의 공유 재시도 예산과 종료 이력이 불일치합니다.')
    return {'tasks': len(snapshot['task']), 'attempts': len(attempts),
            'outputs': len(snapshot['render_output']), 'state_and_ownership_checked': True}


def analyze_run(directory):
    result = read(directory / 'result.json')
    events = read(directory / 'events.json')
    gateway = read(directory / 'gateway.json')
    snapshot = read(directory / 'database.json')
    records = recovery_records(directory / 'server.log')
    clocks = clock_bounds(result['clock_before'] + result.get('clock_after', []))
    base = analyze(snapshot, result['job_id'])
    audit = audit_snapshot(snapshot)
    resource_report = resources(lines(directory / 'resources.jsonl'),
                                result['observation_start'], result['observation_end'])
    workers = {name: row for name, row in resource_report['containers'].items() if '-worker-' in name}
    core_seconds = sum(row['observed_core_seconds'] for row in workers.values())
    window = gap(result['observation_start'], result['observation_end'])
    resource_report['worker_observed_core_seconds'] = core_seconds
    resource_report['worker_cpu_capacity_percent_observed_window'] = core_seconds / window / 12 * 100 if window else None
    memory_area = sum(row['observed_memory_byte_seconds'] for row in workers.values())
    resource_report['worker_memory_bytes_observed_window'] = memory_area / window if window else None
    controls = [event for event in gateway['events'] if event['event'] == 'control']
    blocked = next((event for event in controls if event['blockedWorkers']), None)
    restored = next((event for event in controls if blocked and not event['blockedWorkers']
                     and instant(event['at']) > instant(blocked['at'])), None)
    ready = next((event for event in events if event['event'] == 'restart_ready'), None)
    before_fault = next((event for event in events if event['event'] == 'render_observed'), None)
    return {'run_id': result['run_id'], 'condition': result['condition'], 'outcome': result['outcome'],
        'collection_valid': result.get('collection_valid', False), 'audit': audit,
        'H_before_fault': before_fault['worker']['last_heartbeat_at'] if before_fault else None,
        'network_block_seconds': gap(blocked['at'], restored['at']) if blocked and restored else None,
        'restart_fault_to_ready_seconds': (ready['monotonicSeconds'] - result['fault']['monotonic_after']) if ready else None,
        'harness_missed_fault': result.get('harness_missed_fault', False), 'clock': clocks,
        'job': base, 'resources': resource_report,
        'timeline': timeline(snapshot, lines(directory / 'database-samples.jsonl'), records, result, clocks),
        'recovery_log_errors': [r for r in records if r.get('result') == 'error'],
        'fault_to_job_completion': external_delay(snapshot['job'][0]['finished_at'], result.get('fault'), clocks)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    reports = [analyze_run(directory) for directory in sorted((args.root / 'runs').iterdir())
               if not directory.name.startswith('pilot-') and (directory / 'result.json').exists()]
    summary = {}
    for condition in ('normal', 'worker_kill', 'network', 'server_restart'):
        group = [r for r in reports if r['condition'] == condition]
        summary[condition] = {'total': len(group),
            'outcome_counts': {outcome: sum(r['outcome'] == outcome for r in group)
                               for outcome in sorted(set(r['outcome'] for r in group))},
            'job_completion_seconds': summarize([r['job']['job_created_to_finished_seconds'] for r in group]),
            'throughput_frames_per_second': summarize([r['job']['completed_tasks_per_second'] for r in group]),
            'backoff_seconds': summarize([t['backoff_seconds'] for r in group for t in r['timeline']]),
            'post_backoff_seconds': summarize([t['post_backoff_assignment_seconds'] for r in group for t in r['timeline']]),
            'expiry_to_recovery_seconds': summarize([t['expiry_to_recovery_seconds'] for r in group for t in r['timeline']])}
        summary[condition]['worker_observed_core_seconds'] = summarize([
            r['resources']['worker_observed_core_seconds'] for r in group])
        summary[condition]['worker_cpu_capacity_percent_observed_window'] = summarize([
            r['resources']['worker_cpu_capacity_percent_observed_window'] for r in group])
        summary[condition]['worker_memory_bytes_observed_window'] = summarize([
            r['resources']['worker_memory_bytes_observed_window'] for r in group])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({'runs': reports, 'summary': summary}, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
