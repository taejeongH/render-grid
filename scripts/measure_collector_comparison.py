"""#95에서 승인한 두 입력과 수집 모드 순서로 로컬 대조를 한 번 실행한다."""

import argparse
import ctypes
import os
from pathlib import Path
import shutil
import time
import traceback

import measure_local as common
from measure_small_preflight import verify_archive


PRODUCT_SHA = '12918f581d03ce5ed40216656a6ae68d36f91951'
APPROVAL = 'https://github.com/taejeongH/render-grid/issues/95#issuecomment-6703382855'
BUILD_PATHS = ('server', 'worker', 'docker', 'gradle', 'gradlew', 'build.gradle.kts',
               'settings.gradle.kts', '.dockerignore')
INPUTS = {
    'short': ('2a6f3cffdec40e7d9fcba61f7e1bcf18169a4ab674910a6549d903974eedd64b', 2, 128),
    'long': ('356d856b4824096c8053e2f2edd745cbd0a5b23500119a3497188a246f9c0698', 8, 256),
}
SEQUENCE = ('off', 'legacy', 'bounded', 'bounded', 'legacy', 'off')


def schedule():
    return [{'index': index, 'input': name, 'condition': condition, 'collector_mode': mode}
            for index, (name, condition, mode) in enumerate(
                ((name, condition, mode) for name in INPUTS
                 for condition, mode in [('warmup', 'off'), *(('normal', mode) for mode in SEQUENCE)]), 1)]


def host_cpu():
    # 모든 모드에 같은 호스트 누적 CPU 카운터를 두 번 읽고 자원 샘플 파일과 구분한다.
    if os.name == 'nt':
        kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
        idle, kernel, user = (ctypes.c_uint64() for _ in range(3))
        if not kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user)):
            raise ctypes.WinError(ctypes.get_last_error())
        return idle.value, kernel.value + user.value
    ticks = list(map(int, Path('/proc/stat').read_text().splitlines()[0].split()[1:9]))
    return ticks[3] + ticks[4], sum(ticks)


def cpu_observation():
    idle, total = host_cpu()
    return {'at': common.now(), 'monotonic_seconds': time.monotonic(), 'idle_ticks': idle,
            'total_ticks': total, 'python_process_cpu_seconds': time.process_time()}


def cpu_summary(before, after):
    if before is None or after is None:
        return None
    idle = after['idle_ticks'] - before['idle_ticks']
    total = after['total_ticks'] - before['total_ticks']
    return {'before': before, 'after': after, 'host_cpu_percent': 100 * (total - idle) / total
            if total > 0 and 0 <= idle <= total else None,
            'window_seconds': after['monotonic_seconds'] - before['monotonic_seconds'],
            'python_process_cpu_seconds': after['python_process_cpu_seconds'] - before['python_process_cpu_seconds']}


class ComparisonPilot(common.Pilot):
    def __init__(self, root, storage, profile, deadline, images):
        super().__init__(root, storage, profile)
        self.project = self.project.replace('measure85-', 'collector95-')
        self.compose[3] = self.project
        self.deadline = self.job_deadline = deadline
        self.prebuilt = True
        self.capacity_minimum = {}
        self.cpu_before = self.cpu_after = None
        override = root / 'compose-override.json'
        common.write(override, {'services': {
            service: {'image': row['tag'], 'pull_policy': 'never'} for service, row in images.items()}})
        self.compose += ['-f', str(override)]

    def check_budget(self):
        report = super().check_budget()
        for row in report['checks']:
            key = row['kind']
            self.capacity_minimum[key] = min(row['free_bytes'], self.capacity_minimum.get(key, row['free_bytes']))
        return report

    def require_no_overlap(self):
        running = self.invoke('docker', 'ps', '--format', '{{.Label "com.docker.compose.project"}}|{{.Names}}')
        common.require(all(line.partition('|')[0] == self.project for line in running.splitlines()),
                       '다른 실행 중 컨테이너가 있어 대조 실험을 진행할 수 없습니다.')

    def request(self, base, path='', data=None, **kwargs):
        if base == self.base and path == '/api/v1/jobs' and data is not None:
            self.cpu_before = cpu_observation()
        return super().request(base, path, data, **kwargs)

    def snapshot(self):
        snapshot = super().snapshot()
        if self.cpu_after is None and snapshot['job'][0]['status'] in common.TERMINAL:
            self.cpu_after = cpu_observation()
        return snapshot

    def verify_images(self, images):
        for service, row in images.items():
            actual = self.invoke('docker', 'inspect', '--format', '{{.Image}}', self.container(service))
            common.require(actual == row['id'], '실제 컨테이너 이미지가 고정한 ID와 다릅니다.')

    def run_schedule(self, input_directories, images):
        for row in schedule():
            self.check_budget()
            self.require_no_overlap()
            self.verify_images(images)
            name, index, condition = row['input'], row['index'], row['condition']
            # 과거 정상 Job 소요와 확인 시간을 고려해 남은 예산이 빠듯하면 다음 Job을 시작하지 않는다.
            common.require(self.remaining(300) >= (300 if name == 'long' else 90),
                           '다음 Job과 결과 확인에 필요한 세션 시간이 부족합니다.')
            if condition == 'warmup':
                sha, frames, resolution = INPUTS[name]
                self.profile['input'].update(frames=frames, resolution=resolution)
                directory = input_directories[name]
                common.require(common.digest(directory / 'input.zip') == sha, '보존한 입력 ZIP의 해시가 다릅니다.')
                self.register_fixture(directory)
            self.collector_mode = row['collector_mode']
            self.cpu_before = self.cpu_after = None
            print(f'{index:02d}/14 {name} {condition} {self.collector_mode}', flush=True)
            try:
                self.run_one(index, condition)
            finally:
                directory = self.root / 'runs' / f'{index:02d}-{condition}'
                if directory.exists():
                    common.write(directory / 'comparison.json',
                                 {**row, 'cpu': cpu_summary(self.cpu_before, self.cpu_after)})
            common.require(not self.cleanup_errors, 'Job 실행 후 전용 환경 확인에 실패했습니다.')


def run(args):
    deadline = time.monotonic() + 45 * 60
    root = args.root.resolve()
    profile = common.read(common.PROFILE)
    profile['limits']['session_seconds'] = 45 * 60
    profile['pause_projects'] = []
    storage = common.discover_storage(args.docker_storage_path)
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker 및 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    repo = str(common.REPOSITORY)
    provenance = common.read(args.image_manifest)
    source = provenance['image_source_sha']
    source = common.command('git', '-C', repo, 'rev-parse', '--verify', source + '^{commit}')
    common.require(not common.command('git', '-C', repo, 'diff', '--name-only', source, PRODUCT_SHA, '--', *BUILD_PATHS),
                   '기존 이미지의 제품 및 빌드 파일이 승인 커밋과 다릅니다.')
    images = {}
    for service in common.SERVICES:
        target = 'worker' if service.startswith('worker-') else service
        tag = {'postgres': 'postgres:18.6', 'gateway': 'node:22.19.0-bookworm-slim'}.get(
            target, f'{provenance["image_prefix"]}-{target}')
        image_id = common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', tag)
        if target in ('server', 'worker'):
            common.require(image_id == provenance['images'][target], '기존 제품 이미지 ID가 일치하지 않습니다.')
        images[service] = {'tag': tag, 'id': image_id}
    root.mkdir(parents=True, exist_ok=False)
    pilot = ComparisonPilot(root, storage, profile, deadline, images)
    common.write(root / 'plan.json', {'approval': APPROVAL, 'registration': args.registration_url,
        'product_sha': PRODUCT_SHA, 'image_source_sha': source, 'images': images,
        'tools': {name: common.digest(common.REPOSITORY / 'scripts' / name) for name in
                  ('measure_collector_comparison.py', 'measure_local.py', 'resource_collector.py')},
        'schedule': schedule(), 'inputs': INPUTS, 'profile': profile, 'started_at': common.now()})
    try:
        pilot.require_no_overlap()
        input_directories = {}
        for name, directory in (('short', args.short_input), ('long', args.long_input)):
            common.require(common.digest(directory / 'input.zip') == INPUTS[name][0], '기존 입력 ZIP 해시가 다릅니다.')
            destination = root / 'inputs' / name
            destination.mkdir(parents=True)
            shutil.copyfile(directory / 'input.zip', destination / 'input.zip')
            shutil.copytree(directory / 'fixture', destination / 'fixture')
            input_directories[name] = destination
        pilot.setup()
        pilot.run_schedule(input_directories, images)
    except BaseException:
        (root / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        pilot.cleanup()
        common.write(root / 'session-end.json', {'finished_at': common.now(), 'minimum_free_bytes': pilot.capacity_minimum,
            'elapsed_seconds': time.monotonic() - (deadline - 45 * 60)})
        try:
            common.summarize(root, profile)
        finally:
            common.archive(root)
            verify_archive(root)
        if pilot.mutated and not pilot.cleanup_errors:
            common.command(*pilot.compose, 'down', '--volumes', timeout=120)
            for command in (('ps', '-aq'), ('volume', 'ls', '-q'), ('network', 'ls', '-q')):
                common.require(not common.command('docker', *command, '--filter',
                    f'label=com.docker.compose.project={pilot.project}'), '전용 측정 리소스가 남아 있습니다.')
            common.write(root / 'resource-cleanup.json', {'removed': True, 'archive_verified': True})
    common.require(not pilot.cleanup_errors, '기존 환경 복원 확인에 실패했습니다.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--short-input', type=Path, required=True)
    parser.add_argument('--long-input', type=Path, required=True)
    parser.add_argument('--image-manifest', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append')
    parser.add_argument('--registration-url', required=True)
    run(parser.parse_args())
