"""실제 Worker 두 개에서 Heartbeat 10초와 Lease 60초·45초를 대조한다."""

import argparse
from collections import defaultdict
from pathlib import Path
import shutil
import statistics
import time
import traceback

import measure_local as common
from measure_claim94 import ClaimPilot, events
from measure_collector_comparison import BUILD_PATHS, ComparisonPilot, INPUTS
from measure_small_preflight import verify_archive


PRODUCT_SHA = '78e638a9dec4cf1572eb670835a734f0bcd3c28a'
IMAGE_SHA = 'b3151bae66de5f3e7f283ba6401ccff80bd1baaa'
SESSION_SECONDS = 3600
LEASE_SECONDS = (60, 45)


def heartbeat_summary(rows, start, end):
    accepted_by_worker = defaultdict(list)
    failures_by_worker = defaultdict(int)
    consecutive_failures = defaultdict(int)
    max_consecutive = defaultdict(int)
    accepted = []
    for row in sorted(rows, key=lambda item: item.get('started_at', '')):
        if not row.get('started_at') or row['event'] == 'metadata_error' or row['method'] != 'POST' or not row['path'].endswith('/heartbeat'):
            continue
        if not start <= common.timestamp(row['started_at']) < end:
            continue
        worker = row['worker_id']
        if row['event'] != 'response' or row['status'] != 200:
            failures_by_worker[worker] += 1
            consecutive_failures[worker] += 1
            max_consecutive[worker] = max(max_consecutive[worker], consecutive_failures[worker])
            continue
        consecutive_failures[worker] = 0
        accepted.append(row)
        accepted_by_worker[worker].append(common.timestamp(row['started_at']))
    gaps = [b - a for stamps in accepted_by_worker.values() for a, b in zip(stamps, stamps[1:])]
    delays = [1000 * row['elapsed_seconds'] for row in accepted]
    return {'accepted': len(accepted), 'failed': sum(failures_by_worker.values()),
            'max_consecutive_failures': max(max_consecutive.values(), default=0),
            'interval_seconds': gaps, 'interval_median_seconds': statistics.median(gaps) if gaps else None,
            'interval_max_seconds': max(gaps, default=None),
            'response_ms': delays, 'response_median_ms': statistics.median(delays) if delays else None,
            'response_max_ms': max(delays, default=None)}


class LeasePilot(ClaimPilot):
    def __init__(self, directory, storage, profile, deadline, images, lease_seconds):
        super().__init__(directory, storage, profile, deadline, images)
        self.project = self.project.replace('collector95-', 'lease27-').replace('claim94-', 'lease27-')
        self.compose[3] = self.project
        self.interval = 2000
        self.configure(self.interval)
        override = common.read(self.override)
        override['services']['server'] = {'environment': {'WORKER_LEASE_DURATION': f'{lease_seconds}s'}}
        override['services']['gateway'] = {'environment': {'MEASUREMENT_RESOLVE_ATTEMPT_WORKERS': 'true'}}
        common.write(self.override, override)

    def request(self, base, path='', data=None, **kwargs):
        # 이 실험은 claim 위상을 조정하지 않는다.
        return ComparisonPilot.request(self, base, path, data, **kwargs)

    def render_log(self, attempt_id):
        paths = f'/data/work/attempt-{attempt_id}-*/blender.log /data/work/result-recovery/{attempt_id}-*/blender.log'
        return self.invoke('docker', 'exec', self.container('worker-1'), 'sh', '-c',
                           f'for f in {paths}; do if [ -f "$f" ]; then cat "$f"; fi; done')

    def observe(self, images):
        self.idle(self.root / 'idle')
        observations = []
        for index, (label, condition, duration) in enumerate((
            ('normal', 'normal', None), ('short-cut', 'network', 20), ('long-cut', 'network', 75),
        ), 1):
            self.check_budget()
            self.require_no_overlap()
            self.verify_images(images)
            if duration:
                self.profile['network_seconds'] = duration
            print(f'{self.root.name} {label}: 시작', flush=True)
            self.run_one(index, condition)
            common.require(not self.cleanup_errors, 'Job 실행 후 정리 실패가 있습니다.')
            directory = self.root / 'runs' / f'{index:02d}-{condition}'
            result = common.read(directory / 'result.json')
            state = common.read(directory / 'database.json')
            fault = result['fault']
            target = next((row for row in state['task_attempt'] if fault and row['id'] == fault['attempt_id']), None)
            recovery = next((row for row in result['recovery'] if target and row['attempt_id'] == target['id']), None)
            if duration:
                common.require(fault is not None and target is not None, '대상 Attempt의 통신 차단이 성립하지 않았습니다.')
            successful_renewals = [lease['leaseExpiresAt'] for row in events(directory)
                                   for lease in (row.get('renewed_leases') or [])
                                   if target and lease['attemptId'] == target['id']]
            observations.append({'condition': label, 'requested_cut_seconds': duration,
                                 'job_id': result['job_id'], 'outcome': result['outcome'],
                                 'fault': fault, 'events': common.read(directory / 'events.json'),
                                 'target_attempt': target, 'recovery': recovery,
                                 'renewed_lease_deadlines': successful_renewals,
                                 'expired_attempts': len([row for row in state['task_attempt'] if row['status'] == 'EXPIRED']),
                                 'verified_outputs': len(result['files']),
                                 'heartbeat': heartbeat_summary(events(directory), common.timestamp(result['observation_start']),
                                                                common.timestamp(result['observation_end']))})
            common.write(self.root / 'lease-observations.json', observations)
            print(f'{self.root.name} {label}: 완료', flush=True)


def run(args):
    deadline = time.monotonic() + SESSION_SECONDS
    root = args.root.resolve()
    storage = common.discover_storage(args.docker_storage_path)
    profile = common.read(common.PROFILE)
    profile['pause_projects'] = []
    profile['limits']['session_seconds'] = SESSION_SECONDS
    sha, frames, resolution = INPUTS['long']
    profile['input'].update(frames=frames, resolution=resolution)
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker 및 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    common.require(common.digest(args.long_input / 'input.zip') == sha, '보존한 8프레임 입력의 해시가 다릅니다.')
    # 보관 이미지는 명시적으로 2000ms를 설정하면 기본값 변경 커밋과 같은 동작을 한다.
    changed = common.command('git', '-C', str(common.REPOSITORY), 'diff', '--name-only', IMAGE_SHA, PRODUCT_SHA, '--', *BUILD_PATHS)
    common.require(set(changed.splitlines()) == {
        'worker/src/main/java/io/rendergrid/worker/WorkerConfiguration.java',
        'worker/src/test/java/io/rendergrid/worker/WorkerConfigurationTest.java',
    }, '기존 이미지와 main 사이의 실행 코드 차이가 승인 범위를 벗어났습니다.')
    manifest = common.read(args.image_manifest)
    common.require(all(row['revision'] == IMAGE_SHA for row in manifest if row['variant'] == 'after'),
                   '보존 이미지의 소스 커밋이 다릅니다.')
    images = common.read(args.prior_plan)['images']
    for row in images.values():
        actual = common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', row['tag'])
        common.require(actual == row['id'], '보존 이미지 ID가 다릅니다.')
    common.require(all(images['server' if row['target'] == 'server' else 'worker-1']['id'] == row['id']
                       for row in manifest if row['variant'] == 'after'), '실행 이미지와 소스의 연결을 확인할 수 없습니다.')
    root.mkdir(parents=True, exist_ok=False)
    common.write(root / 'plan.json', {'registration': args.registration_url, 'image_source_sha': IMAGE_SHA,
                 'main_sha': PRODUCT_SHA, 'images': images, 'claim_ms': 2000, 'heartbeat_seconds': 10,
                 'lease_seconds': LEASE_SECONDS, 'network_seconds': (20, 75), 'input_sha256': sha,
                 'profile': profile, 'tool_commit': common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD')})
    for lease in LEASE_SECONDS:
        directory = root / f'lease-{lease}'
        directory.mkdir()
        pilot = LeasePilot(directory, storage, profile, deadline, images, lease)
        succeeded = False
        try:
            pilot.require_no_overlap()
            shutil.copyfile(args.long_input / 'input.zip', directory / 'input.zip')
            shutil.copytree(args.long_input / 'fixture', directory / 'fixture')
            pilot.setup()
            pilot.verify_images(images)
            pilot.register_fixture(directory)
            pilot.observe(images)
            succeeded = True
        except BaseException:
            (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            raise
        finally:
            if pilot.mutated:
                pilot.safe_cleanup(lambda: (directory / 'postgres.log').write_text(common.command(
                    *pilot.compose, 'logs', '--no-color', 'postgres', timeout=30), encoding='utf-8'), 'postgres_logs')
            pilot.cleanup()
            common.write(directory / 'session-end.json', {'succeeded': succeeded and not pilot.cleanup_errors,
                         'minimum_free_bytes': pilot.capacity_minimum, 'finished_at': common.now()})
            common.archive(directory)
            verify_archive(directory)
            if succeeded and not pilot.cleanup_errors:
                common.command(*pilot.compose, 'down', '--volumes', timeout=120)
        common.require(not pilot.cleanup_errors, '기존 환경 복원 또는 로그 보존에 실패했습니다.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ('root', 'long-input', 'image-manifest', 'prior-plan'):
        parser.add_argument('--' + option, type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append')
    parser.add_argument('--registration-url', required=True)
    run(parser.parse_args())
