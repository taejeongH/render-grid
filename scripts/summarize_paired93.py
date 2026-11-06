"""중단된 전후 반복 측정의 원본을 검증하고 완료 표본만 부분 결과로 요약한다."""

import argparse
from collections import Counter
from pathlib import Path
import statistics

import measure_local as common
import measure_paired93 as paired
import measure_small_preflight as small


def interval_summary(values):
    return {'n': len(values), 'min': min(values) if values else None,
            'median': statistics.median(values) if values else None, 'max': max(values) if values else None}


def summarize(root):
    plan = common.read(root / 'plan.json')
    for name, expected in plan['collector_files'].items():
        common.require(common.digest(root / 'tool-source' / name) == expected, '실행 당시 Metrics Collector 원본 해시가 다릅니다.')
    output = {'status': 'interrupted', 'tool_sha': plan['source_sha'], 'plan_sha256': common.digest(root / 'plan.json'),
              'input_sha256': plan['input_sha256'], 'conditions': {}, 'sessions': [], 'runs': [], 'archives': []}
    pairs = common.lines(root / 'completed-pairs.jsonl')
    state = paired.decisions(root)
    main_paths = {row[variant]['run']: (row['condition'], row['round'], variant)
                  for row in pairs for variant in paired.VARIANTS}
    resource_intervals, state_intervals, coverage, memory, host_memory, heartbeat_ages = [], [], [], [], [], []
    resource_errors, memory_events = 0, 0
    clock_offsets, clock_errors, injection_delays, network_durations, restart_to_ready = [], 0, [], [], []
    transition_seconds = {'pause': [], 'unpause': []}
    files = main = warmups = 0
    for session in sorted(root.glob('session-*')):
        record = common.read(session / 'session.json')
        output['sessions'].append({'session': session.name, 'status': record['status'],
            'started_at': record['started_at'], 'ended_at': record['ended_at'],
            'wall_seconds': common.timestamp(record['ended_at']) - common.timestamp(record['started_at'])})
        for variant in paired.VARIANTS:
            directory = session / variant
            count = small.verify_archive(directory)
            archive = common.read(directory / 'archive.json')
            output['archives'].append({'path': (directory / 'raw.tar.gz').relative_to(root).as_posix(),
                                       'files': count, 'sha256': archive['sha256'], 'bytes': archive['bytes']})
            for event in common.lines(directory / 'transitions.jsonl'):
                if event['event'] in transition_seconds:
                    transition_seconds[event['event']].append(event['elapsed_seconds'])
                elif event['event'] == 'inactive_memory':
                    common.require(all(row['paused'] for row in event['states'].values()), '비활성 환경의 Pause 확인이 없습니다.')
                    memory.append(sum(common.memory_bytes(row['MemUsage'].split('/')[0]) for row in event['containers']))
                    host_memory.append(event['host']['memory_available_bytes'])
                    memory_events += 1
                elif event['event'] == 'idle_guard' and event['safe'] and event['fence']:
                    now = common.timestamp(event['database']['now'])
                    ages = [now - common.timestamp(row['last_heartbeat_at']) for row in event['database']['workers']]
                    common.require(max(ages) <= 20 and all(common.timestamp(row['last_heartbeat_at']) >= common.timestamp(event['fence'])
                        for row in event['database']['workers']), '실제 재개 검사에서 최신 Heartbeat를 확인하지 못했습니다.')
                    heartbeat_ages.extend(ages)
            for path in sorted((directory / 'runs').glob('*/result.json')):
                run = common.read(path)
                common.require(run['outcome'] == 'completed', '실패 또는 미완료 Job을 완료 결과로 합산할 수 없습니다.')
                key = path.parent.relative_to(root).as_posix()
                warmup = run['condition'] == 'warmup'
                if not warmup:
                    common.require(key in main_paths, '완료 전후 쌍에 포함되지 않은 본 표본이 있습니다.')
                    main += 1
                else:
                    warmups += 1
                snapshot = common.read(path.parent / 'database.json')
                common.audit_snapshot(snapshot)
                for clock in run['clock_before'] + run['clock_after']:
                    if 'utc' in clock:
                        clock_offsets.append((common.timestamp(clock['utc']) - common.timestamp(clock['after']),
                                              common.timestamp(clock['utc']) - common.timestamp(clock['before'])))
                    else:
                        clock_errors += 1
                if not warmup and run['condition'] != 'normal':
                    events = common.read(path.parent / 'events.json')
                    rendered = next(event for event in events if event['event'] == 'render_observed')
                    common.require(rendered['attempt_id'] == run['fault']['attempt_id']
                        and b'RenderGrid: CYCLES CPU' in (path.parent / 'render-entry.log').read_bytes(), '대상 Attempt의 렌더 진입 증거가 다릅니다.')
                    delay = run['fault']['monotonic_before'] - rendered['monotonic_seconds']
                    common.require(delay >= 2, '렌더 진입 후 2초 이전에 장애가 주입됐습니다.')
                    injection_delays.append(delay)
                    if run['condition'] == 'network':
                        restored = next(event for event in events if event['event'] == 'network_restored')
                        duration = restored['monotonic_seconds'] - run['fault']['monotonic_after']
                        common.require(duration >= 75, '75초 이전에 통신 단절을 해제했습니다.')
                        network_durations.append(duration)
                    elif run['condition'] == 'server_restart':
                        killed = next(event for event in events if event['event'] == 'kill_confirmed')
                        ready = next(event for event in events if event['event'] == 'server_ready')
                        restart_to_ready.append(ready['monotonic_seconds'] - killed['monotonic_seconds'])
                for row in run['files']:
                    task = next(task for task in snapshot['task'] if task['id'] == row['task_id'])
                    png = path.parent / f'frame-{task["frame_number"]}.png'
                    small.verify_png(png.read_bytes())
                    common.require(common.digest(png) == row['sha256'], '보관 PNG 해시가 실행 결과와 다릅니다.')
                    files += 1
                output['runs'].append({'path': key, 'variant': variant, 'condition': run['condition'],
                    'warmup': warmup, 'job_id': run['job_id'],
                    'round': None if warmup else main_paths[key][1],
                    'job_seconds': run['analysis']['job_created_to_finished_seconds'],
                    'run_record_seconds': common.timestamp(run['ended_at']) - common.timestamp(run['started_at']),
                    'attempt_count': len(snapshot['task_attempt']),
                    'attempt_states': dict(Counter(row['status'] for row in snapshot['task_attempt'])),
                    'adopted_outputs': sum(row.get('adopted_at') is not None for row in snapshot['render_output']),
                    'files': run['files'], 'fault': run['fault'], 'recovery': run['recovery']})
                if warmup:
                    continue
                resources = common.read(path.parent / 'analysis.json')['resources']
                resource_errors += len(resources['errors'])
                coverage.extend(row['coverage'] for row in resources['services'].values() if row['coverage'] is not None)
                stamps = [common.timestamp(row['after']) for row in common.lines(path.parent / 'resources.jsonl')
                          if row.get('kind') == 'containers' and 'raw' in row]
                resource_intervals.extend(right - left for left, right in zip(stamps, stamps[1:]))
                stamps = [common.timestamp(row['after']) for row in common.lines(path.parent / 'database-samples.jsonl')]
                state_intervals.extend(right - left for left, right in zip(stamps, stamps[1:]))
    for condition, decision in state.items():
        output['conditions'][condition] = decision
        common.require(decision['n_per_variant'] == 2, '중단된 이번 실행의 조건별 표본 수가 다릅니다.')
    output.update(completed_main_jobs=main, required_minimum_main_jobs=40, completed_warmup_jobs=warmups,
                  verified_pngs=files, failed_jobs=0, failed_sessions=sum(row['status'] == 'failed' for row in output['sessions']),
                  stop_reason='idle_wait_negative_duration', no_retry=True,
                  sampling={'resource_intervals_seconds': interval_summary(resource_intervals),
                            'resource_gaps_over_6_seconds': sum(value > 6 for value in resource_intervals),
                            'state_intervals_seconds': interval_summary(state_intervals),
                            'resource_errors': resource_errors, 'coverage': interval_summary(coverage)},
                  pause_memory={'events': memory_events, 'retained_bytes': interval_summary(memory),
                                'host_available_bytes': interval_summary(host_memory)},
                  fresh_heartbeat_age_seconds=interval_summary(heartbeat_ages),
                  transition_seconds={kind: interval_summary(values) for kind, values in transition_seconds.items()})
    output['timing_validation'] = {'validated_faults': len(injection_delays),
        'render_observation_to_fault_seconds': interval_summary(injection_delays),
        'network_block_to_restore_seconds': interval_summary(network_durations),
        'server_kill_to_http_ready_seconds': interval_summary(restart_to_ready),
        'clock_valid_samples': len(clock_offsets), 'clock_errors': clock_errors,
        'clock_offset_outer_bounds_seconds': [min(row[0] for row in clock_offsets), max(row[1] for row in clock_offsets)]}
    output['minimum_free_bytes'] = min(check['free_bytes'] for session in root.glob('session-*')
        for variant in paired.VARIANTS for row in common.lines(session / variant / 'capacity.jsonl') for check in row['checks'])
    final = common.read(root / 'final-resource-check.json')
    common.require(not final['running_containers'] and all(not container['running'] and not container['paused']
        for resource in final['resources'] for container in resource['containers']), '종료 후 실행 중인 전용 자원이 남았습니다.')
    output['minimum_free_bytes'] = min(output['minimum_free_bytes'], final['c_free_bytes'], final['e_free_bytes'])
    output['cleanup'] = {'running_containers': 0, 'retained_failure_volumes': sum(len(resource['volumes'])
                         for resource in final['resources'] if resource['retained'])}
    output['main_job_seconds_sum'] = sum(row['job_seconds'] for row in output['runs'] if not row['warmup'])
    output['warmup_job_seconds_sum'] = sum(row['job_seconds'] for row in output['runs'] if row['warmup'])
    output['run_record_seconds_sum'] = sum(row['run_record_seconds'] for row in output['runs'])
    output['raw_bytes_at_analysis'] = common.tree_bytes(root)
    return output


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    common.write(args.output, summarize(args.root))
