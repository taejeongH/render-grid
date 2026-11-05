"""#85 공통 도구로 승인된 #54 본 측정 40회와 별도 예열 5회를 수행한다."""

import argparse
import copy
import hashlib
import json
from pathlib import Path
import re
import shutil
import struct
import tarfile
import threading
import time
import traceback
import zlib

import measure_local as common
from measure_ci import compose_override

PROFILE = Path(__file__).with_name('measurement54.json')
CONDITIONS = ('normal', 'worker_kill', 'network', 'server_restart')
APPROVAL = 'https://github.com/taejeongH/render-grid/issues/54#issuecomment-6655536606'


def profiles():
    plan = common.read(PROFILE)
    expected = [['warmup'] + [CONDITIONS[(position + session) % 4] for position in range(8)] for session in range(5)]
    common.require(plan['approval'] == APPROVAL and plan['base_profile'] == 'measurement85.json'
                   and plan['sessions'] == expected, '승인된 5개 세션의 고정 순서와 다릅니다.')
    base = common.read(common.PROFILE)
    common.require(base['input'] == {'scene': '선택 Scene', 'blend_file': 'measurement.blend', 'frames': 8,
        'resolution': 256, 'samples': 2048, 'threads': 3, 'seed': 0}, '승인된 로컬 입력과 다릅니다.')
    common.require(base['limits'] == {'job_seconds': 600, 'session_seconds': 3600, 'injection_seconds': 120,
        'recovery_seconds': 120, 'raw_bytes': 5 * common.GIB, 'min_free_bytes': 20 * common.GIB}, '기존 중단 상한을 변경할 수 없습니다.')
    common.require(base['network_seconds'] == 75 and base['server_down_seconds'] == 5, '승인된 장애 조건과 다릅니다.')
    common.require(base['resources'] == {'worker-1': {'cpus': 3, 'memory_gib': 6},
        'worker-2': {'cpus': 3, 'memory_gib': 6}, 'server': {'cpus': 2, 'memory_gib': 4},
        'postgres': {'cpus': 1, 'memory_gib': 2}, 'gateway': {'cpus': 0.5, 'memory_gib': 0.5}}, '검증한 로컬 자원 제한과 다릅니다.')
    common.require(base['idle_seconds'] == 120 and base['render_delay_seconds'] == 2
        and base['sampling'] == {'resource_seconds': 2, 'state_seconds': 1, 'max_gap_seconds': 6}, '고정한 관찰 또는 주입 절차와 다릅니다.')
    return plan, base


def validate_png(payload, resolution):
    common.require(payload.startswith(b'\x89PNG\r\n\x1a\n'), 'PNG 식별자가 다릅니다.')
    offset, first, image_data = 8, True, False
    while offset + 12 <= len(payload):
        length = int.from_bytes(payload[offset:offset + 4], 'big')
        kind = payload[offset + 4:offset + 8]
        end = offset + 8 + length
        common.require(end + 4 <= len(payload), 'PNG 청크가 잘렸습니다.')
        common.require(zlib.crc32(payload[offset + 4:end]) == int.from_bytes(payload[end:end + 4], 'big'), 'PNG 청크 CRC가 다릅니다.')
        if first:
            common.require(kind == b'IHDR' and length == 13
                           and struct.unpack('>II', payload[offset + 8:offset + 16]) == (resolution, resolution), 'PNG 크기 또는 헤더가 다릅니다.')
        image_data |= kind == b'IDAT'
        offset, first = end + 4, False
        if kind == b'IEND':
            common.require(length == 0 and offset == len(payload) and image_data, 'PNG 종료 또는 이미지 자료가 유효하지 않습니다.')
            return
    raise ValueError('PNG 종료 청크가 없습니다.')


def verify_archive(root):
    metadata = common.read(root / 'archive.json')
    common.require(common.digest(root / 'raw.tar.gz') == metadata['sha256'], '압축본 해시가 다릅니다.')
    with tarfile.open(root / 'raw.tar.gz', 'r:gz') as archive:
        manifest = json.load(archive.extractfile('manifest.json'))
        common.require(set(archive.getnames()) == {row['path'] for row in manifest} | {'manifest.json'}, '압축본 파일 집합이 다릅니다.')
        for row in manifest:
            common.require(not Path(row['path']).name.startswith('.env'), '압축본에 비밀 설정이 포함됐습니다.')
            payload = archive.extractfile(row['path']).read()
            common.require(len(payload) == row['bytes'] and hashlib.sha256(payload).hexdigest() == row['sha256'], '압축 전 원본과 manifest가 다릅니다.')
    return len(manifest)


class BaselinePilot(common.Pilot):
    def __init__(self, root, storage, profile, aggregate, image):
        super().__init__(root, storage, profile)
        self.project = self.project.replace('measure85-', 'measure54-')
        self.compose[3] = self.project
        self.prebuilt = True
        self.shared_input = aggregate / 'shared-input'
        self.aggregate = aggregate
        self.last_capacity = float('-inf')
        override = root / 'compose-override.json'
        common.write(override, compose_override(profile, image))
        self.compose += ['-f', str(override)]

    def check_budget(self):
        super().check_budget()
        # 압축본을 더한 전체 자료도 5GiB 안에 남도록 수집 단계에서 절반을 예약한다.
        common.require(common.tree_bytes(self.aggregate) < self.profile['limits']['raw_bytes'] // 2, '전체 본 측정 자료 상한에 도달했습니다.')
        if time.monotonic() - self.last_capacity >= 2:
            self.append(self.root / 'capacity.jsonl', common.capacity_report(self.root, self.storage_paths, self.profile['limits']['min_free_bytes']))
            self.last_capacity = time.monotonic()

    def verify_all_outputs(self):
        checked = []
        saved_job = self.current_job
        try:
            for directory in sorted((self.root / 'runs').glob('*')):
                result = common.read(directory / 'result.json')
                common.require(result['outcome'] == 'completed', '미완료 실행의 성공 보존 감사를 할 수 없습니다.')
                self.current_job = result['job_id']
                current = self.snapshot()
                original = common.read(directory / 'database.json')
                for table in ('job', 'task', 'task_attempt', 'render_output'):
                    common.require(current[table] == original[table], '이전 성공 실행의 DB 상태가 변경됐습니다.')
                common.require(len(result['files']) == self.profile['input']['frames'], '이전 성공 파일 수가 작업량과 다릅니다.')
                for file in result['files']:
                    # 프레임 순서를 가정하지 않고 Task ID로 원본을 찾는다.
                    task = next(row for row in current['task'] if row['id'] == file['task_id'])
                    payload = self.request(self.base, f'/api/v1/jobs/{self.current_job}/outputs/{task["frame_number"]}/download')
                    validate_png(payload, self.profile['input']['resolution'])
                    common.require(hashlib.sha256(payload).hexdigest() == file['sha256']
                                   and len(payload) == file['bytes'], '이전 성공 파일의 해시 또는 크기가 변경됐습니다.')
                    local = directory / f'frame-{task["frame_number"]}.png'
                    common.require(local.read_bytes() == payload, '보관한 다운로드 원본이 다릅니다.')
                    checked.append({'run': directory.name, **file})
                common.audit_snapshot(current)
            common.write(self.root / 'final-audit.json', {'files': checked, 'file_count': len(checked), 'db_states_preserved': True})
        finally:
            self.current_job = saved_job

    def remove_verified_resources(self):
        common.require(re.fullmatch(r'rendergrid-measure54-[0-9]{14}-[0-9a-f]{4}', self.project) is not None, '본 측정 전용 프로젝트 이름이 아닙니다.')
        common.require(not self.cleanup_errors and common.read(self.root / 'verification.json')['archive_verified'], '원본 검증과 환경 복원을 먼저 완료해야 합니다.')
        try:
            common.command(*self.compose, 'down', '--volumes', '--remove-orphans', timeout=120)
            for arguments in (('ps', '-aq'), ('volume', 'ls', '-q'), ('network', 'ls', '-q')):
                common.require(not common.command('docker', *arguments, '--filter', f'label=com.docker.compose.project={self.project}'), '전용 측정 자원이 남았습니다.')
            after = {row['id']: row for row in common.containers()}
            before = common.read(self.root / 'preserved-before.json')
            common.require(all(after.get(row['id']) == row for row in before), '자원 정리 뒤 기존 환경 상태가 달라졌습니다.')
            common.write(self.root / 'resource-cleanup.json', {'project': self.project,
                'containers_volumes_networks_removed': True, 'preserved_container_count': len(before)})
        except BaseException as error:
            common.write(self.root / 'resource-cleanup.json', {'project': self.project,
                'containers_volumes_networks_removed': False, 'error_type': type(error).__name__, 'error': str(error)})
            raise


def initialize(args):
    plan, base = profiles()
    common.require(not args.root.exists(), '기존 본 측정 원본 경로를 재사용하지 않습니다.')
    common.require(not common.command('git', '-C', str(common.REPOSITORY), 'status', '--porcelain'), '도구와 고정 계획을 먼저 커밋해야 합니다.')
    storage = common.discover_storage(args.docker_storage_path)
    capacity = common.capacity_report(args.root, storage, base['limits']['min_free_bytes'])
    common.require(capacity['ok'], 'Docker 또는 결과 드라이브에 20GiB 여유가 필요합니다.')
    common.require(args.input_root is not None and common.digest(args.input_root / 'input.zip') == plan['input_sha256'], '#85에서 확인한 입력 ZIP이 필요합니다.')
    args.root.mkdir(parents=True)
    shared = args.root / 'shared-input'
    shared.mkdir()
    shutil.copytree(args.input_root / 'fixture', shared / 'fixture')
    shutil.copyfile(args.input_root / 'input.zip', shared / 'input.zip')
    common.write(args.root / 'plan.json', {'schema_version': 1, 'approval': plan['approval'], 'base_profile': base,
        'sessions': plan['sessions'], 'main_jobs': 40, 'warmup_jobs': 5, 'created_at': common.now(),
        'source_sha': common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD'),
        'input_sha256': plan['input_sha256'],
        'storage_paths': [str(path) for path in storage], 'initial_capacity': capacity})
    common.write(args.root / 'preserved-before.json', common.containers())


def build(args):
    plan = common.read(args.root / 'plan.json')
    common.require(not (args.root / 'build.json').exists(), '기존 빌드 기록을 덮어쓰지 않습니다.')
    common.require(common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD') == plan['source_sha'], '고정한 소스 버전과 다릅니다.')
    image = 'rendergrid-baseline54-' + plan['created_at'].replace('-', '').replace(':', '').split('.')[0].replace('+', '-').lower()
    storage = [Path(path) for path in plan['storage_paths']]
    pilot = common.Pilot(args.root, storage, plan['base_profile'])
    for target in ('server', 'worker'):
        pilot.check_budget()
        pilot.capture(args.root / f'build-{target}.log', 'docker', 'build', '--progress=plain', '--target', target,
            '-f', str(common.REPOSITORY / 'docker/Dockerfile'), '-t', image + '-' + target, str(common.REPOSITORY), timeout=1800)
    common.write(args.root / 'build.json', {'source_sha': plan['source_sha'], 'image_prefix': image,
        'images': {target: common.command('docker', 'image', 'inspect', image + '-' + target, '--format', '{{.Id}}') for target in ('server', 'worker')}})


def run_session(root, index):
    plan = common.read(root / 'plan.json')
    common.require(plan['source_sha'] == common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD')
        and not common.command('git', '-C', str(common.REPOSITORY), 'status', '--porcelain'), '고정한 소스 또는 깨끗한 작업 트리와 다릅니다.')
    for previous in range(1, index):
        prior = root / f'session-{previous:02d}'
        common.require(common.read(prior / 'session.json')['status'] == 'completed'
            and common.read(prior / 'resource-cleanup.json')['containers_volumes_networks_removed'], '앞 세션의 완료와 자원 정리를 먼저 확인해야 합니다.')
    directory = root / f'session-{index:02d}'
    directory.mkdir(exist_ok=False)
    profile = copy.deepcopy(plan['base_profile'])
    profile['approval'], profile['schedule'] = plan['approval'], plan['sessions'][index - 1]
    built = common.read(root / 'build.json')
    for target, expected in built['images'].items():
        common.require(common.command('docker', 'image', 'inspect', built['image_prefix'] + '-' + target, '--format', '{{.Id}}') == expected, '빌드한 이미지가 변경됐습니다.')
    pilot = BaselinePilot(directory, [Path(path) for path in plan['storage_paths']], profile, root, built['image_prefix'])
    common.write(directory / 'session.json', {'index': index, 'profile': profile, 'source_sha': plan['source_sha'],
        'project': pilot.project, 'started_at': common.now(), 'status': 'started'})
    failed = False
    try:
        pilot.setup()
        pilot.fixture()
        stop = threading.Event()
        observer = threading.Thread(target=pilot.collect, args=(directory, stop), daemon=True)
        observer.start()
        try:
            end = time.monotonic() + profile['idle_seconds']
            while time.monotonic() < end:
                pilot.check_budget()
                time.sleep(min(1, end - time.monotonic()))
        finally:
            stop.set()
            observer.join(timeout=45)
            common.require(not observer.is_alive(), '유휴 관측기를 종료하지 못했습니다.')
        for run_index, condition in enumerate(profile['schedule'], 1):
            print(f'session-{index:02d}/{run_index:02d}-{condition}: started', flush=True)
            pilot.run_one(run_index, condition)
            common.require(not pilot.cleanup_errors, '실행 후 복귀 또는 로그 수집이 실패했습니다.')
            print(f'session-{index:02d}/{run_index:02d}-{condition}: completed', flush=True)
        pilot.verify_all_outputs()
    except BaseException:
        failed = True
        (directory / 'session-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        pilot.cleanup()
        common.summarize(directory, profile)
        session = common.read(directory / 'session.json')
        session.update(ended_at=common.now(), status='failed' if failed or pilot.cleanup_errors else 'completed')
        common.write(directory / 'session.json', session)
        try:
            common.archive(directory)
            count = verify_archive(directory)
            common.write(directory / 'verification.json', {'archive_verified': True, 'manifest_files': count,
                'sha256': common.digest(directory / 'raw.tar.gz')})
            if not failed and not pilot.cleanup_errors:
                pilot.remove_verified_resources()
        except BaseException:
            (directory / 'postprocess-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            raise
    common.require(not pilot.cleanup_errors, '기존 환경 복원 또는 전용 자원 정리가 실패했습니다.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('plan', 'build', 'run', 'analyze'))
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append')
    parser.add_argument('--session', type=int, choices=range(1, 6))
    parser.add_argument('--input-root', type=Path, help='#85에서 확인한 fixture와 input.zip이 있는 원본 경로')
    args = parser.parse_args()
    args.root = args.root.resolve()
    if args.action == 'plan':
        initialize(args)
    elif args.action == 'build':
        build(args)
    elif args.action == 'run':
        for index in ([args.session] if args.session else range(1, 6)):
            run_session(args.root, index)
    else:
        for directory in sorted(args.root.glob('session-*')):
            if (directory / 'session.json').exists():
                print(json.dumps(common.summarize(directory, common.read(directory / 'session.json')['profile']), ensure_ascii=False))


if __name__ == '__main__':
    main()
