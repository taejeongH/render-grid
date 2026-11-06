"""#54의 관측 계약을 유지하며 #93 전후 제품을 조건별로 짝지어 측정한다."""

import argparse
import copy
import json
import math
from pathlib import Path
import statistics
import threading
import time
import traceback

import measure_adaptive as adaptive
import measure_local as common
import measure_small_preflight as small
from measure_ci import compose_override


VARIANTS = ('before', 'after')
PRODUCTS = {'before': '45e63638593734de7276f0be8dfb2d9e1c0506d7',
            'after': 'b3151bae66de5f3e7f283ba6401ccff80bd1baaa'}
APPROVAL = 'https://github.com/taejeongH/render-grid/issues/93#issuecomment-6680157320'
TRANSITION_APPROVAL = 'https://github.com/taejeongH/render-grid/issues/93#issuecomment-6681683056'
SESSION_ROUNDS = ((1, 2), (3, 4), (5, 6), (7, 8), (9, 10))
COLLECTOR_FILES = ('measure_paired93.py', 'measure_local.py', 'measure_adaptive.py', 'measure_small_preflight.py',
                   'measure_ci.py', 'analyze_measurement.py', 'measurement_gateway.mjs', 'compose.measurement.yaml',
                   'measurement54_adaptive.json', 'measurement54_small.json', 'measurement85.json')


def validate_images(plan):
    for image in plan['images']:
        common.require(common.command('docker', 'image', 'inspect', image['image'], '--format', '{{.Id}}') == image['id'],
                       '고정한 제품 이미지가 변경됐습니다.')
    for image in plan['runtime_images'].values():
        common.require(common.command('docker', 'image', 'inspect', image['tag'], '--format', '{{.Id}}') == image['id'],
                       '원래 DB 또는 게이트웨이 이미지가 변경됐습니다.')


def continuous_decision(values):
    common.require(len(values) <= 10 and all(isinstance(value, (int, float)) and not isinstance(value, bool)
        and math.isfinite(value) and value > 0 for value in values), '판정에는 최대 열 개의 양수 완료시간만 사용할 수 있습니다.')
    trace, previous, streak = [], None, 0
    for count in range(1, len(values) + 1):
        mean = statistics.mean(values[:count])
        cv = statistics.stdev(values[:count]) / mean * 100 if count > 1 else None
        change = abs(mean - previous) / previous * 100 if previous is not None else None
        passed = count >= 4 and cv <= 10 and change <= 5
        streak = streak + 1 if passed else 0
        trace.append({'n': count, 'mean_seconds': mean, 'cv_percent': cv, 'mean_change_percent': change,
                      'passed': passed, 'consecutive_passes': streak, 'stable_now': streak >= 2})
        previous = mean
    return {'n': len(values), 'values': values[:], 'trace': trace,
            'stable_now': bool(trace and trace[-1]['stable_now'])}


def pair_decision(before, after):
    common.require(len(before) == len(after), '전후 표본 수가 같은 짝에서만 종료를 판정합니다.')
    variants = {'before': continuous_decision(before), 'after': continuous_decision(after)}
    stable = all(state['stable_now'] for state in variants.values())
    return {'status': 'stability_rule_met' if stable else 'maximum_reached' if len(before) == 10 else 'collecting',
            'n_per_variant': len(before), 'variants': variants}


def decisions(root):
    values = {condition: {variant: [] for variant in VARIANTS} for condition in adaptive.CONDITIONS}
    for line in common.lines(root / 'completed-pairs.jsonl'):
        for variant in VARIANTS:
            values[line['condition']][variant].append(line[variant]['job_seconds'])
    return {condition: pair_decision(**samples) for condition, samples in values.items()}


def audit_stable_snapshot(original, current):
    for table in ('job', 'task', 'render_output'):
        common.require(original[table] == current[table], '이전 완료 Job의 상태 또는 결과가 변경됐습니다.')
    common.require(len(original['task_attempt']) == len(current['task_attempt']), '완료 후 Attempt가 추가됐습니다.')
    for old, new in zip(original['task_attempt'], current['task_attempt']):
        for key in old.keys() | new.keys():
            if key in ('stop_confirmed_at', 'execution_stopped_at') and old.get(key) is None:
                if key == 'stop_confirmed_at' and new.get(key) is not None:
                    common.require(new.get('stop_requested_at') is not None, '중단 요청 없는 확인 시각은 수용할 수 없습니다.')
                continue
            common.require(old.get(key) == new.get(key), '완료 후 Attempt의 기존 이력이 변경됐습니다.')
    common.audit_snapshot(current)


def journal_metadata(payload):
    result = []
    for text in payload.split('\0'):
        if not text.strip():
            continue
        entry = json.loads(text)
        result.append({'attempt_id': entry['task']['attemptId'], 'phase': entry['phase'],
                       'process_id': entry.get('processId')})
    return result


def idle_state(database, workers, gateway, fence=None):
    latest = database['workers']
    fresh_after = common.timestamp(database['now']) - 20
    if fence:
        fresh_after = max(fresh_after, common.timestamp(fence))
    return (database['active_attempts'] == 0 and database['unconfirmed_stops'] == 0
            and {row['name'] for row in latest} == {'measurement-worker-1', 'measurement-worker-2'}
            and len(latest) == 2 and all(row['status'] == 'IDLE' and row['available_slots'] == 1
                and row['last_heartbeat_at'] is not None and common.timestamp(row['last_heartbeat_at']) >= fresh_after
                for row in latest)
            and all(row['blender'] == 'none' and all(entry['phase'] == 'STOP_CONFIRMED' and entry['process_id'] is None
                for entry in row['journals']) for row in workers.values())
            and len(workers) == 2 and gateway.get('active_requests') == [] and gateway['blocked_workers'] == [])


def wait_idle(pilot, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        pilot.check_budget()
        remaining = end - time.monotonic()
        if remaining > 0:
            time.sleep(min(1, remaining))


class PairedPilot(small.SmallPilot):
    def __init__(self, directory, plan, variant, deadline):
        selected = copy.deepcopy(plan['profile'])
        if plan['transition'] == 'pause' and variant == 'after':
            selected['ports'] = {'api': 18087, 'control': 18088}
        super().__init__(directory, {**plan, 'profile': selected,
                                    'image_prefix': plan['image_prefixes'][variant]})
        self.project = self.project.replace('small54-', 'paired93-')
        self.compose[3] = self.project
        self.shared_input = Path(plan['root']) / 'shared-input'
        self.aggregate_root = Path(plan['root'])
        self.deadline = self.job_deadline = deadline
        self.original_containers = plan['preserved_before']
        self.variant = variant
        override = compose_override(selected, plan['image_prefixes'][variant])
        override['services']['gateway']['environment'] = {'MEASUREMENT_RESOLVE_ATTEMPT_WORKERS': 'true'}
        common.write(directory / 'compose-override.json', override)

    def setup(self):
        super().setup()
        # 같은 측정의 다른 버전은 복원할 외부 환경에서 제외한다.
        common.write(self.root / 'preserved-before.json', self.original_containers)

    def check_budget(self):
        super().check_budget()
        common.require(common.tree_bytes(self.aggregate_root) < self.profile['limits']['raw_bytes'] // 2,
                       '전체 원자료와 압축본을 위한 5GiB 상한에 도달했습니다.')

    def render_log(self, attempt_id):
        paths = f'/data/work/attempt-{attempt_id}-*/blender.log /data/work/result-recovery/{attempt_id}-*/blender.log'
        return self.invoke('docker', 'exec', self.container('worker-1'), 'sh', '-c',
                           f'for f in {paths}; do if [ -f "$f" ]; then cat "$f"; fi; done')

    def idle_database(self):
        stops = "(SELECT count(*) FROM task_attempt WHERE stop_requested_at IS NOT NULL AND stop_confirmed_at IS NULL)" if self.variant == 'after' else '0'
        sql = f'''SELECT json_build_object('now',now(),'active_attempts',
            (SELECT count(*) FROM task_attempt WHERE status IN ('ASSIGNED','RUNNING')),
            'unconfirmed_stops',{stops},'workers',(SELECT coalesce(json_agg(w),'[]') FROM
            (SELECT DISTINCT ON (name) id,name,status,available_slots,last_heartbeat_at FROM worker
            WHERE name IN ('measurement-worker-1','measurement-worker-2') ORDER BY name,id DESC) w));'''
        return json.loads(self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql', '-XqAt',
            '-v', 'ON_ERROR_STOP=1', '-U', 'rendergrid', '-d', 'rendergrid', input=sql))

    def idle_workers(self):
        workers = {}
        for service in ('worker-1', 'worker-2'):
            name = self.container(service)
            blender = self.invoke('docker', 'exec', name, 'sh', '-c',
                'if pgrep -x blender >/dev/null; then echo active; else code=$?; if [ "$code" -eq 1 ]; then echo none; else exit "$code"; fi; fi')
            payload = self.invoke('docker', 'exec', name, 'sh', '-c',
                'for f in /data/work/result-recovery/*/submission.json; do if [ -f "$f" ]; then cat "$f"; printf "\\0"; fi; done')
            workers[service] = {'blender': blender, 'journals': journal_metadata(payload)}
        return workers

    def idle_guard(self, fence=None):
        database = self.idle_database()
        workers = self.idle_workers()
        reply = self.request(self.gate, f'/?after={self.cursor}')
        gateway = {key: reply.get(key) for key in ('active_requests', 'blocked_workers')}
        safe = idle_state(database, workers, gateway, fence)
        self.append(self.root / 'transitions.jsonl', {'event': 'idle_guard', 'at': common.now(),
            'fence': fence, 'database': database, 'workers': workers, 'gateway': gateway, 'safe': safe})
        return safe

    def pause_safely(self):
        self.wait(self.idle_guard, self.profile['limits']['recovery_seconds'])
        # Worker를 먼저 멈춘 뒤 이미 보낸 요청이 모두 끝나게 해 전환 중 새 요청을 막는다.
        self.invoke('docker', 'pause', self.container('worker-1'), self.container('worker-2'), maximum=60)

        def drained():
            reply = self.request(self.gate, f'/?after={self.cursor}')
            database = self.idle_database()
            return (reply.get('active_requests') == [] and reply['blocked_workers'] == []
                    and database['active_attempts'] == 0 and database['unconfirmed_stops'] == 0)
        self.wait(drained, self.profile['limits']['recovery_seconds'])
        self.invoke('docker', 'pause', *(self.container(service) for service in ('gateway', 'server', 'postgres')), maximum=60)
        names = [self.container(service) for service in common.SERVICES]
        states = {service: json.loads(self.invoke('docker', 'inspect', '--format',
            '{"paused":{{.State.Paused}},"pid":{{.State.Pid}},"restarts":{{.RestartCount}}}', self.container(service)))
            for service in common.SERVICES}
        common.require(all(state['paused'] for state in states.values()), '전용 환경의 Pause 상태가 일치하지 않습니다.')
        memory = self.invoke('docker', 'stats', '--no-stream', '--format', '{{json .}}', *names, maximum=15)
        self.append(self.root / 'transitions.jsonl', {'event': 'inactive_memory', 'at': common.now(),
            'states': states, 'containers': [json.loads(line) for line in memory.splitlines() if line], 'host': common.host_sample()})

    def resume_safely(self):
        self.invoke('docker', 'unpause', *(self.container(service) for service in ('postgres', 'server', 'gateway')), maximum=60)
        self.wait(lambda: self.request(self.base, '/actuator/health')['status'] == 'UP')
        fence = self.idle_database()['now']
        self.invoke('docker', 'unpause', self.container('worker-1'), self.container('worker-2'), maximum=60)
        # Pause 전 Heartbeat를 준비 완료로 재사용하지 않는다.
        self.wait(lambda: self.idle_guard(fence), self.profile['limits']['recovery_seconds'])

    def audit_all(self):
        files = []
        for directory in sorted((self.root / 'runs').iterdir()):
            result = common.read(directory / 'result.json')
            self.current_job = result['job_id']
            current = self.snapshot()
            audit_stable_snapshot(common.read(directory / 'database.json'), current)
            common.write(directory / 'database-final-audit.json', current)
            for row in result['files']:
                task = next(task for task in current['task'] if task['id'] == row['task_id'])
                payload = self.request(self.base, f'/api/v1/jobs/{self.current_job}/outputs/{task["frame_number"]}/download')
                small.verify_png(payload)
                common.require(payload == (directory / f'frame-{task["frame_number"]}.png').read_bytes(), '결과 재다운로드가 원본과 다릅니다.')
                files.append({'run': directory.name, **row})
        self.current_job = None
        common.write(self.root / 'final-audit.json', {'file_count': len(files), 'files': files, 'db_states_preserved': True})


def transition(pilot, mode, active):
    common.require(mode == 'pause', '이번 승인은 Pause 전환만 허용합니다.')
    started, monotonic = common.now(), time.monotonic()
    pilot.resume_safely() if active else pilot.pause_safely()
    pilot.append(pilot.root / 'transitions.jsonl', {'event': 'unpause' if active else 'pause',
        'started_at': started, 'ended_at': common.now(), 'elapsed_seconds': time.monotonic() - monotonic})


def initialize(args):
    common.require(args.transition_approval == TRANSITION_APPROVAL, 'Pause 전환의 확정 승인 기록이 필요합니다.')
    common.require(args.transition == 'pause', '이번 승인은 Pause 전환만 허용합니다.')
    common.require(not (args.root / 'plan.json').exists(), '기존 실행 계획을 덮어쓰지 않습니다.')
    common.require(common.command('git', '-C', str(args.root.parent), 'check-ignore', str(args.root / 'plan.json')),
                   '원자료는 Git에서 제외된 새 경로에 보관해야 합니다.')
    common.require(not common.command('git', 'status', '--porcelain'), '도구와 계획을 먼저 커밋해야 합니다.')
    original = common.read(args.root / 'original-plan.json')
    expected = small.profile()[1]
    expected.update(approval=original['profile']['approval'], schedule=[])
    common.require(original['profile'] == expected, '기존 #54의 자원 또는 관측 및 장애 프로필과 다릅니다.')
    profile = copy.deepcopy(original['profile'])
    profile['approval'] = APPROVAL
    common.require(profile['network_seconds'] == 75 and profile['server_down_seconds'] == 5
                   and profile['render_delay_seconds'] == 2, '원래 장애 주입 조건과 다릅니다.')
    common.require(common.digest(args.root / 'shared-input/input.zip') == original['input_sha256'], '고정 입력 해시가 다릅니다.')
    adaptive.verify_fixture(args.root / 'shared-input')
    images = common.read(args.root / 'product-images.json')
    versions = common.read(args.root / 'original-versions.json')
    for image in images:
        common.require(image['revision'] == PRODUCTS[image['variant']] and image['runtimeLayersPreserved'], '제품 또는 원래 런타임 계층이 다릅니다.')
        common.require(common.command('docker', 'image', 'inspect', image['image'], '--format', '{{.Id}}') == image['id'], '제품 이미지가 변경됐습니다.')
    storage = [Path(path) for path in original['storage_paths']]
    common.require(common.capacity_report(args.root, storage, profile['limits']['min_free_bytes'])['ok'], '실제 드라이브 여유가 20GiB 미만입니다.')
    common.require(not common.command('docker', 'ps', '-q'), '다른 컨테이너 실행과 측정을 겹칠 수 없습니다.')
    plan = {'root': str(args.root), 'source_sha': common.command('git', 'rev-parse', 'HEAD'), 'profile': profile,
            'storage_paths': original['storage_paths'], 'products': PRODUCTS, 'images': images,
            'image_prefixes': {variant: 'rendergrid-paired93-20261106-' + variant for variant in VARIANTS},
            'input_sha256': original['input_sha256'], 'transition': args.transition,
            'original_plan_sha256': common.digest(args.root / 'original-plan.json'),
            'transition_approval': args.transition_approval, 'session_rounds': SESSION_ROUNDS,
            'transition_checks': {'before_pause': ['idle_slots', 'no_active_attempts', 'no_unconfirmed_stops',
                'no_blender_process', 'no_pending_journal', 'drained_gateway'],
                'after_unpause': ['server_up', 'heartbeat_after_db_fence', 'idle_slots', 'idle_guard'],
                'order': 'Worker pause → 요청 drain → gateway/server/DB pause; DB/server/gateway unpause → Worker unpause → 최신 Heartbeat'},
            'idle_seconds_per_variant_session': 120, 'warmups_per_variant_session': 1,
            'maximum_main_jobs': 80, 'maximum_warmup_jobs': 10,
            'pair_order': '홀수 회차 before→after, 짝수 회차 after→before',
            'condition_orders': {str(number): adaptive.order(number) for number in range(1, 11)},
            'collector_files': {name: common.digest(Path(__file__).with_name(name)) for name in COLLECTOR_FILES},
            'runtime_images': {'postgres': {'tag': 'postgres:18.6', 'id': versions['postgres']['image']},
                               'gateway': {'tag': 'node:22.19.0-bookworm-slim', 'id': versions['gateway']['image']}},
            'preserved_before': common.containers(), 'created_at': common.now()}
    validate_images(plan)
    common.write(args.root / 'plan.json', plan)


def run_session(root, plan, index, bounds):
    common.require(not common.command('docker', 'ps', '-q'), '다른 컨테이너가 실행 중이어서 새 세션을 시작할 수 없습니다.')
    validate_images(plan)
    common.require(all(common.digest(Path(__file__).with_name(name)) == expected
                       for name, expected in plan['collector_files'].items()), '고정한 Metrics Collector 파일이 변경됐습니다.')
    session = root / f'session-{index:02d}'
    session.mkdir()
    deadline = time.monotonic() + plan['profile']['limits']['session_seconds']
    pilots, inactive, run_indices = {}, {}, {variant: 1 for variant in VARIANTS}
    record = {'started_at': common.now(), 'rounds': bounds, 'status': 'started', 'projects': {}}
    common.write(session / 'session.json', record)
    failed = True
    try:
        for variant in VARIANTS:
            directory = session / variant
            directory.mkdir()
            pilot = PairedPilot(directory, plan, variant, deadline)
            pilots[variant] = pilot
            record['projects'][variant] = pilot.project
            common.write(session / 'session.json', record)
            common.write(directory / 'variant.json', {'variant': variant, 'project': pilot.project,
                         'product_sha': PRODUCTS[variant], 'tool_sha': plan['source_sha'], 'profile': pilot.profile})
            pilot.setup()
            pilot.fixture()
            stop = threading.Event()
            observer = threading.Thread(target=pilot.collect, args=(directory, stop), daemon=True)
            observer.start()
            try:
                wait_idle(pilot, 120)
            finally:
                stop.set()
                observer.join(45)
                common.require(not observer.is_alive() and not (directory / 'collector-error.txt').exists(), '유휴 관측 수집에 실패했습니다.')
            print(f'{session.name}/{variant}/warmup: started', flush=True)
            pilot.run_one(1, 'warmup')
            pilot.wait(pilot.ready_workers)
            common.require(not pilot.cleanup_errors, '예열 후 복귀가 실패했습니다.')
            transition(pilot, plan['transition'], False)
            inactive[variant] = True
            print(f'{session.name}/{variant}/warmup: completed', flush=True)
        for round_number in range(bounds[0], bounds[1] + 1):
            for condition in adaptive.order(round_number):
                if decisions(root)[condition]['status'] != 'collecting':
                    continue
                pair = {'condition': condition, 'round': round_number, 'session': index}
                for variant in VARIANTS if round_number % 2 else tuple(reversed(VARIANTS)):
                    pilot = pilots[variant]
                    pilot.check_budget()
                    allowed = {f'{item.project}-{service}-1' for item in pilots.values() for service in common.SERVICES}
                    common.require(set(common.command('docker', 'ps', '--format', '{{.Names}}').splitlines()) <= allowed,
                                   '측정 중 다른 컨테이너가 실행됐습니다.')
                    transition(pilot, plan['transition'], True)
                    inactive[variant] = False
                    run_indices[variant] += 1
                    print(f'{session.name}/{variant}/{condition}/{round_number}: started', flush=True)
                    pilot.run_one(run_indices[variant], condition)
                    directory = pilot.root / 'runs' / f'{run_indices[variant]:02d}-{condition}'
                    result = common.read(directory / 'result.json')
                    common.require(result['outcome'] == 'completed' and (condition == 'normal' or result['fault'] is not None),
                                   'Job 완료 또는 필수 장애 주입이 성립하지 않았습니다.')
                    common.require(not pilot.cleanup_errors, '실행 후 복귀가 실패했습니다.')
                    pilot.wait(pilot.ready_workers)
                    pair[variant] = {'job_seconds': result['analysis']['job_created_to_finished_seconds'],
                                     'job_id': result['job_id'], 'run': directory.relative_to(root).as_posix()}
                    transition(pilot, plan['transition'], False)
                    inactive[variant] = True
                    print(f'{session.name}/{variant}/{condition}/{round_number}: completed', flush=True)
                pilots['before'].append(root / 'completed-pairs.jsonl', pair)
                common.write(root / 'adaptive-summary.json', decisions(root))
                print(json.dumps({'condition': condition, **decisions(root)[condition]}, ensure_ascii=False), flush=True)
        for variant, pilot in pilots.items():
            transition(pilot, plan['transition'], True)
            inactive[variant] = False
            pilot.audit_all()
            transition(pilot, plan['transition'], False)
            inactive[variant] = True
        failed = False
    except BaseException:
        (session / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        for variant, pilot in pilots.items():
            paused = common.command('docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={pilot.project}',
                                    '--filter', 'status=paused').splitlines()
            if paused:
                pilot.safe_cleanup(lambda paused=paused: common.command('docker', 'unpause', *paused, timeout=60), 'unpause_final')
            pilot.cleanup()
            common.summarize(pilot.root, pilot.profile)
            common.archive(pilot.root)
            small.verify_archive(pilot.root)
        record.update(status='failed' if failed or any(pilot.cleanup_errors for pilot in pilots.values()) else 'completed',
                      ended_at=common.now())
        common.write(session / 'session.json', record)
        if record['status'] == 'completed':
            for pilot in pilots.values():
                common.command(*pilot.compose, 'down', '--volumes', '--remove-orphans', timeout=120)
        common.require(record['status'] == 'completed', '세션 실행 또는 정리가 실패했습니다. 다음 세션을 시작하지 않습니다.')


def run(args):
    plan = common.read(args.root / 'plan.json')
    common.require(plan['source_sha'] == common.command('git', 'rev-parse', 'HEAD')
                   and not common.command('git', 'status', '--porcelain'), '고정한 도구와 깨끗한 작업 트리가 필요합니다.')
    with (args.root / 'execution-started.json').open('x', encoding='utf-8') as output:
        json.dump({'started_at': common.now()}, output)
    for index, bounds in enumerate(plan['session_rounds'], 1):
        if all(state['status'] != 'collecting' for state in decisions(args.root).values()):
            break
        run_session(args.root, plan, index, bounds)
    common.write(args.root / 'adaptive-summary.json', decisions(args.root))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('initialize', 'run'))
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--transition', choices=('pause',))
    parser.add_argument('--transition-approval')
    args = parser.parse_args()
    args.root = args.root.resolve()
    initialize(args) if args.action == 'initialize' else run(args)
