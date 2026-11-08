"""#94의 실제 Worker 2·5·10개 확대 실측을 실행한다."""

import argparse
import json
from pathlib import Path
import shutil
import time
import traceback

import measure_local as common
from measure_claim94 import ClaimPilot, IDLE_SECONDS, PHASES, events, requests, waits
from measure_collector_comparison import BUILD_PATHS
from measure_small_preflight import verify_archive


APPROVAL = 'https://github.com/taejeongH/render-grid/issues/94#issuecomment-6706611042'
LIMIT_SECONDS = 3600
COUNTS = (2, 5, 10)
INTERVALS = (10000, 2000, 1000)


def schedule():
    for round_index in range(3):
        for count_index in range(3):
            workers = COUNTS[(count_index + round_index) % 3]
            for offset in range(3):
                interval = INTERVALS[(offset + count_index + round_index * 2) % 3]
                yield {'round': round_index + 1, 'workers': workers, 'interval_ms': interval,
                       'phase': PHASES[(round_index + count_index + offset) % 3]}


def worker_services(count):
    return tuple(f'worker-{index}' for index in range(1, count + 1))


def topology(worker_image, interval, limits):
    workers = {}
    volumes = {}
    for index, service in enumerate(worker_services(10), 1):
        volume = f'worker{index}'
        memory = f'{limits["memory_gib"]}g'
        workers[service] = {
            'image': worker_image, 'pull_policy': 'never', 'init': True,
            'cpus': limits['cpus'], 'mem_limit': memory, 'memswap_limit': memory,
            'environment': {'SERVER_URL': 'http://gateway:8080', 'INTERNAL_API_TOKEN': '${INTERNAL_API_TOKEN:?}',
                            'WORKER_NAME': f'measurement-worker-{index}', 'WORKER_WORK_DIRECTORY': '/data/work',
                            'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10', 'WORKER_CLAIM_INTERVAL_MILLIS': str(interval)},
            'volumes': [f'{volume}:/data/work'],
        }
        volumes[volume] = {}
    return {'services': {'postgres': {'command': ['postgres', '-c', 'log_lock_waits=on']}, **workers},
            'volumes': volumes}


class ScalePilot(ClaimPilot):
    def __init__(self, root, storage, profile, deadline, images):
        self.worker_image = images['worker-1']
        self.active_services = worker_services(2)
        self.registration_floor = 0
        self.next_overlap_check = 0
        super().__init__(root, storage, profile, deadline, images)
        self.project = self.project.replace('collector95-', 'claim94scale-')
        self.compose[3] = self.project

    def configure(self, interval):
        common.write(self.override, topology(self.worker_image['tag'], interval, self.profile['resources']['worker-1']))

    def check_budget(self):
        report = super().check_budget()
        if time.monotonic() >= self.next_overlap_check:
            self.require_no_overlap()
            self.next_overlap_check = time.monotonic() + 15
        return report

    def sql(self, sql):
        return self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1',
                           '-U', 'rendergrid', '-d', 'rendergrid', input=sql)

    def ready_workers(self):
        # 재생성 전 등록은 Heartbeat가 신선해도 현재 프로세스의 슬롯에서 제외한다.
        sql = ('SELECT coalesce(json_object_agg(name,id),\'{}\') FROM (SELECT DISTINCT ON (name) '
               f'name,id,available_slots,status,last_heartbeat_at FROM worker WHERE id>{self.registration_floor} '
               "AND name LIKE 'measurement-worker-%' ORDER BY name,id DESC) w WHERE available_slots=1 "
               "AND status='IDLE' AND last_heartbeat_at > now()-interval '20 seconds';")
        registrations = json.loads(self.sql(sql))
        expected = {f'measurement-{service}' for service in self.active_services}
        return registrations if set(registrations) == expected else None

    def verify_scale(self, images):
        self.verify_images(images)
        running = self.invoke('docker', 'ps', '--filter', f'label=com.docker.compose.project={self.project}',
                              '--format', '{{.Label "com.docker.compose.service"}}')
        common.require(sorted(running.splitlines()) == sorted((*self.active_services, 'server', 'postgres', 'gateway')),
                       '실제 실행 중인 Worker 수 또는 서비스 구성이 승인 계획과 다릅니다.')
        limits = self.profile['resources']['worker-1']
        fields = ('{"image":{{json .Image}},"cpu":{{.HostConfig.NanoCpus}},'
                  '"memory":{{.HostConfig.Memory}},"swap":{{.HostConfig.MemorySwap}}}')
        rows = self.invoke('docker', 'inspect', '--format', fields,
                           *(f'{self.project}-{service}-1' for service in self.active_services))
        actual = [json.loads(row) for row in rows.splitlines()]
        expected_memory = limits['memory_gib'] * common.GIB
        common.require(len(actual) == len(self.active_services) and all(
            row['image'] == self.worker_image['id'] and row['cpu'] == limits['cpus'] * 1e9
            and row['memory'] == row['swap'] == expected_memory for row in actual),
            '실제 Worker 이미지 또는 자원 한도가 고정 조건과 다릅니다.')
        return dict(zip(self.active_services, actual))

    def prepare_condition(self, condition, images, first):
        self.check_budget()
        self.require_no_overlap()
        active = worker_services(condition['workers'])
        interval = condition['interval_ms']
        if not first:
            self.registration_floor = int(self.sql('SELECT coalesce(max(id),0) FROM worker;'))
            excluded = [service for service in self.active_services if service not in active]
            if excluded:
                self.invoke(*self.compose, 'stop', '-t', '10', *excluded, maximum=40)
            self.configure(interval)
            self.invoke(*self.compose, 'up', '-d', '--no-deps', '--no-build', '--force-recreate', *active, maximum=90)
        self.interval = interval
        self.active_services = active
        return self.verify_scale(images), self.wait(self.ready_workers, seconds=75)

    def measure(self, images, plan):
        for index, condition in enumerate(plan, 1):
            common.require(self.remaining(130) >= 130, '다음 관측을 시작할 세션 시간이 부족합니다.')
            self.phase = condition['phase']
            actual, registrations = self.prepare_condition(condition, images, first=index == 1)
            print(f'{index:02d}/{len(plan)} Worker={condition["workers"]} claim={self.interval}ms', flush=True)
            idle_dir = self.root / 'idle' / f'{index:02d}'
            self.idle(idle_dir)
            summary = common.read(idle_dir / 'summary.json')
            window = common.read(idle_dir / 'window.json')
            start, end = map(common.timestamp, (window['start'], window['end']))
            observed_ids = {row['worker_id'] for row in events(idle_dir) if row.get('status') == 204
                            and row['path'].endswith('/tasks/claim')
                            and start <= common.timestamp(row['started_at']) < end}
            summary.update(condition=condition, index=index, images_and_limits=actual, registrations=registrations,
                           observed_worker_ids=sorted(observed_ids),
                           expected_claims=condition['workers'] * IDLE_SECONDS * 1000 / self.interval)
            common.write(idle_dir / 'summary.json', summary)
            common.require(observed_ids == set(registrations.values()), '유휴 구간에 참가한 Worker ID가 계획과 다릅니다.')
            self.require_no_overlap()
            self.cpu_after = None
            self.run_one(index, 'normal')
            directory = self.root / 'runs' / f'{index:02d}-normal'
            result = common.read(directory / 'result.json')
            snapshot = common.read(directory / 'database.json')
            start, end = map(common.timestamp, (result['observation_start'], result['observation_end']))
            self.gate_events(directory)
            rows = events(directory)
            observed = requests(rows, start, end)
            expired = sum(row['status'] == 'EXPIRED' for row in snapshot['task_attempt'])
            resources = common.resource_summary(common.lines(directory / 'resources.jsonl'),
                                                result['observation_start'], result['observation_end'], self.profile)
            assignment = waits(snapshot, bool(self.phase_record['ready_workers']))
            common.write(directory / 'claim-scale.json', {'condition': condition, 'index': index,
                'phase': self.phase_record, 'requests': observed, 'expired_attempts': expired, 'waits': assignment,
                'job_seconds': result['analysis']['job_created_to_finished_seconds'], 'verified_outputs': len(result['files']),
                'resource_errors': resources['errors']})
            common.require(not expired and not observed['claim']['failed'] and not observed['heartbeat']['failed']
                           and not resources['errors'] and not self.cleanup_errors,
                           '렌더 구간에서 요청, 수집, Lease 또는 정리 오류가 발생했습니다.')
            common.require({row['worker'] for row in assignment} <= set(registrations.values()),
                           'Job이 계획에 없는 Worker에 배정됐습니다.')


def run(args):
    started = time.monotonic()
    root = args.root.resolve()
    previous = common.read(args.previous_plan)
    profile = previous['profile']
    profile['limits']['session_seconds'] = LIMIT_SECONDS
    profile['pause_projects'] = []
    storage = common.discover_storage(args.docker_storage_path)
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker 및 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    repo = str(common.REPOSITORY)
    common.require(not common.command('git', '-C', repo, 'diff', '--name-only',
                   previous['product_sha'], '--', *BUILD_PATHS), '고정 제품 또는 빌드 파일과 현재 소스가 다릅니다.')
    images = previous['images']
    for row in images.values():
        actual = common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', row['tag'])
        common.require(actual == row['id'], '직전 측정과 다른 이미지 ID입니다.')
    common.require(common.digest(args.short_input / 'input.zip') == previous['input_sha256'],
                   '직전 측정과 다른 입력 ZIP입니다.')
    plan = list(schedule())
    root.mkdir(parents=True, exist_ok=False)
    pilot = ScalePilot(root, storage, profile, started + LIMIT_SECONDS, images)
    common.write(root / 'plan.json', {'approval': APPROVAL, 'started_at': common.now(),
        'estimate_minutes': [45, 55], 'collector_mode': 'bounded', 'collector_services': common.SERVICES,
        'product_sha': previous['product_sha'], 'images': images, 'profile': profile, 'conditions': plan,
        'input_sha256': previous['input_sha256'], 'previous_plan_sha256': common.digest(args.previous_plan),
        'tools': {name: common.digest(common.REPOSITORY / 'scripts' / name) for name in
                  ('measure_claim94_scale.py', 'measure_claim94.py', 'measure_local.py', 'resource_collector.py',
                   'measure_collector_comparison.py', 'measure_small_preflight.py',
                   'measurement_gateway.mjs', 'compose.measurement.yaml')}})
    try:
        pilot.require_no_overlap()
        shutil.copyfile(args.short_input / 'input.zip', root / 'input.zip')
        shutil.copytree(args.short_input / 'fixture', root / 'fixture')
        pilot.setup()
        pilot.register_fixture(root)
        pilot.measure(images, plan)
    except BaseException:
        (root / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        if pilot.mutated:
            pilot.safe_cleanup(lambda: (root / 'postgres.log').write_text(
                common.command(*pilot.compose, 'logs', '--no-color', 'postgres', timeout=30), encoding='utf-8'),
                'postgres_logs')
        pilot.cleanup()
        common.write(root / 'session-end.json', {'finished_at': common.now(), 'minimum_free_bytes': pilot.capacity_minimum,
                     'elapsed_seconds': time.monotonic() - started})
        try:
            common.summarize(root, profile)
        finally:
            common.archive(root)
            file_count = verify_archive(root)
        if pilot.mutated and not pilot.cleanup_errors:
            common.command(*pilot.compose, 'down', '--volumes', timeout=120)
            for command in (('ps', '-aq'), ('volume', 'ls', '-q'), ('network', 'ls', '-q')):
                common.require(not common.command('docker', *command, '--filter',
                               f'label=com.docker.compose.project={pilot.project}'), '전용 실험 리소스가 남아 있습니다.')
            common.write(root / 'resource-cleanup.json', {'removed': True, 'archive_verified_files': file_count})
    common.require(not pilot.cleanup_errors, '기존 환경 보존 검증에 실패했습니다.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--short-input', type=Path, required=True)
    parser.add_argument('--previous-plan', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append', required=True)
    run(parser.parse_args())
