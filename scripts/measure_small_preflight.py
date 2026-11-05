"""#54의 별도 승인 입력으로 최대 네 Job만 사전 확인한다. 본 측정 실행 기능은 없다."""

import argparse
import copy
import hashlib
from pathlib import Path
import re
import shutil
import tarfile
import json
import traceback
import zlib

import measure_local as common
from measure_ci import compose_override

PROFILE = Path(__file__).with_name('measurement54_small.json')
APPROVAL = 'https://github.com/taejeongH/render-grid/issues/54#issuecomment-6657163932'
SCHEDULE = ['normal', 'worker_kill', 'network', 'server_restart']


def profile():
    approval = common.read(PROFILE)
    common.require(approval['status'] == 'approved_preflight_only' and approval['approval'] == APPROVAL
        and approval['max_jobs'] == 4 and approval['warmup_jobs'] == 0 and approval['schedule'] == SCHEDULE
        and approval['planned_main_jobs'] == 32 and approval['main_execution_approved'] is False,
        '이번 승인은 예열 없이 조건별 한 번, 최대 네 Job의 사전 확인만 허용합니다.')
    base = common.read(common.PROFILE)
    expected = {**base['input'], 'frames': 2, 'resolution': 128}
    common.require(approval['input'] == expected, '프레임 범위와 해상도 외의 입력을 변경할 수 없습니다.')
    # 기존 로컬 승인 검사와 제품 정책은 변경하지 않고 별도 승인 입력을 결합한다.
    base.update(input=copy.deepcopy(expected), schedule=SCHEDULE[:], approval=APPROVAL)
    return approval, base


def verify_archive(root):
    metadata = common.read(root / 'archive.json')
    common.require(common.digest(root / 'raw.tar.gz') == metadata['sha256'], '압축본 해시가 다릅니다.')
    with tarfile.open(root / 'raw.tar.gz', 'r:gz') as archive:
        manifest = json.load(archive.extractfile('manifest.json'))
        common.require(set(archive.getnames()) == {'manifest.json'} | {row['path'] for row in manifest}, '압축본 파일 집합이 다릅니다.')
        for row in manifest:
            payload = archive.extractfile(row['path']).read()
            common.require(not Path(row['path']).name.startswith('.env') and len(payload) == row['bytes']
                and hashlib.sha256(payload).hexdigest() == row['sha256'], '압축 원본 검증이 실패했습니다.')
    return len(manifest)


def verify_png(payload):
    common.require(payload.startswith(b'\x89PNG\r\n\x1a\n'), 'PNG 식별자가 다릅니다.')
    offset, first, data = 8, True, False
    while offset + 12 <= len(payload):
        length = int.from_bytes(payload[offset:offset + 4], 'big')
        kind = payload[offset + 4:offset + 8]
        end = offset + 8 + length
        common.require(end + 4 <= len(payload) and zlib.crc32(payload[offset + 4:end])
            == int.from_bytes(payload[end:end + 4], 'big'), 'PNG 청크 CRC 또는 길이가 다릅니다.')
        if first:
            common.require(kind == b'IHDR' and length == 13 and payload[offset + 8:offset + 16]
                == (128).to_bytes(4, 'big') * 2, 'PNG 해상도가 128×128이 아닙니다.')
        data |= kind == b'IDAT'
        offset, first = end + 4, False
        if kind == b'IEND':
            common.require(length == 0 and offset == len(payload) and data, 'PNG 종료가 유효하지 않습니다.')
            return
    raise ValueError('PNG 종료 청크가 없습니다.')


class SmallPilot(common.Pilot):
    def __init__(self, root, plan):
        super().__init__(root, [Path(path) for path in plan['storage_paths']], plan['profile'])
        self.project = self.project.replace('measure85-', 'small54-')
        self.compose[3] = self.project
        self.prebuilt = True
        self.shared_input = root.parent / 'shared-input'
        override = root / 'compose-override.json'
        common.write(override, compose_override(self.profile, plan['image_prefix']))
        self.compose += ['-f', str(override)]

    def check_budget(self):
        super().check_budget()
        common.require(common.tree_bytes(self.root.parent) < self.profile['limits']['raw_bytes'] // 2,
            '압축본을 포함한 전체 자료 상한에 필요한 공간이 부족합니다.')
        self.append(self.root / 'capacity.jsonl', common.capacity_report(self.root, self.storage_paths,
            self.profile['limits']['min_free_bytes']))

    def audit_all(self):
        files = []
        for directory in sorted((self.root / 'runs').iterdir()):
            result = common.read(directory / 'result.json')
            self.current_job = result['job_id']
            snapshot = self.snapshot()
            original = common.read(directory / 'database.json')
            for table in ('job', 'task', 'task_attempt', 'render_output'):
                common.require(snapshot[table] == original[table], '이전 성공 Job의 상태가 달라졌습니다.')
            common.audit_snapshot(snapshot)
            for file in result['files']:
                task = next(row for row in snapshot['task'] if row['id'] == file['task_id'])
                payload = self.request(self.base, f'/api/v1/jobs/{self.current_job}/outputs/{task["frame_number"]}/download')
                verify_png(payload)
                common.require(payload == (directory / f'frame-{task["frame_number"]}.png').read_bytes()
                    and hashlib.sha256(payload).hexdigest() == file['sha256'], '재다운로드 결과가 원본과 다릅니다.')
                files.append({'run': directory.name, **file})
        self.current_job = None
        common.write(self.root / 'final-audit.json', {'files': files, 'file_count': len(files), 'db_states_preserved': True})


def source_manifest(root):
    return [{'path': path.relative_to(root).as_posix(), 'bytes': path.stat().st_size, 'sha256': common.digest(path)}
        for path in sorted(root.rglob('*')) if path.is_file()]


def prepare(args):
    approval, selected = profile()
    common.require(not args.root.exists() and args.source_root is not None, '새 원본 경로와 기존 입력 경로가 필요합니다.')
    common.require(common.digest(args.source_root / 'input.zip') == approval['source_zip_sha256'], '승인한 기존 입력 ZIP이 아닙니다.')
    common.require(not common.command('git', 'status', '--porcelain'), '실행 도구와 계획을 먼저 커밋해야 합니다.')
    storage = common.discover_storage(args.docker_storage_path)
    capacity = common.capacity_report(args.root, storage, selected['limits']['min_free_bytes'])
    common.require(capacity['ok'], '실제 Docker 및 결과 드라이브에 20GiB 여유가 필요합니다.')
    args.root.mkdir(parents=True)
    before = source_manifest(args.source_root / 'fixture')
    shared = args.root / 'shared-input' / 'fixture'
    shutil.copytree(args.source_root / 'fixture', shared, ignore=shutil.ignore_patterns('measurement.blend', 'settings.json'))
    source = args.root / 'source-input'
    shutil.copytree(args.source_root / 'fixture', source)
    images = 'rendergrid-small54-' + common.now().replace('-', '').replace(':', '').split('.')[0].lower()
    pilot = common.Pilot(args.root, storage, selected)
    for target in ('server', 'worker'):
        pilot.capture(args.root / f'build-{target}.log', 'docker', 'build', '--progress=plain', '--target', target,
            '-f', str(common.REPOSITORY / 'docker/Dockerfile'), '-t', images + '-' + target, str(common.REPOSITORY), timeout=1800)
    pilot.capture(args.root / 'resize.log', 'docker', 'run', '--rm', '--network', 'none', '--cpus', '3', '--memory', '6g',
        '--label', 'rendergrid.purpose=small54-input-edit', '--mount', f'type=bind,src={source},dst=/input,readonly',
        '--mount', f'type=bind,src={shared},dst=/output', '--mount', f'type=bind,src={common.REPOSITORY / "scripts"},dst=/scripts,readonly',
        '--entrypoint', 'blender', images + '-worker', '--background', '--python-exit-code', '20', '--python',
        '/scripts/resize_measurement_input.py', '--', '/input', '/output', timeout=120)
    audit = args.root / 'input-audit'
    audit.mkdir()
    for name in ('protected-before.json', 'protected-after.json', 'settings-before.json', 'storage-before.json', 'storage-after.json'):
        shutil.move(str(shared / name), audit / name)
    common.require(common.read(audit / 'protected-before.json') == common.read(audit / 'protected-after.json'), '보호 대상 전후 상태가 다릅니다.')
    common.require(before == source_manifest(args.source_root / 'fixture'), '기존 입력 원본이 변경됐습니다.')
    common.deterministic_zip(shared, args.root / 'shared-input/input.zip')
    common.write(args.root / 'plan.json', {'approval': APPROVAL, 'profile': selected, 'source_sha': common.command('git', 'rev-parse', 'HEAD'),
        'source_zip_sha256': approval['source_zip_sha256'], 'input_sha256': common.digest(args.root / 'shared-input/input.zip'),
        'source_fixture_manifest': before, 'image_prefix': images, 'images': {target: common.command('docker', 'image', 'inspect',
            images + '-' + target, '--format', '{{.Id}}') for target in ('server', 'worker')},
        'storage_paths': [str(path) for path in storage], 'initial_capacity': capacity, 'prepared_at': common.now(),
        'max_jobs': 4, 'warmup_jobs': 0, 'main_execution_approved': False})


def run(args):
    _, selected = profile()
    plan = common.read(args.root / 'plan.json')
    common.require(plan['approval'] == APPROVAL and plan['profile'] == selected and plan['max_jobs'] == 4
        and plan['main_execution_approved'] is False, '사전 확인 승인 계획이 다릅니다.')
    common.require(plan['source_sha'] == common.command('git', 'rev-parse', 'HEAD')
        and not common.command('git', 'status', '--porcelain'), '고정한 소스와 깨끗한 작업 트리가 필요합니다.')
    common.require(common.digest(args.root / 'shared-input/input.zip') == plan['input_sha256'], '준비한 입력 ZIP이 변경됐습니다.')
    directory = args.root / 'session'
    directory.mkdir(exist_ok=False)
    pilot = SmallPilot(directory, plan)
    common.write(directory / 'session.json', {'status': 'started', 'project': pilot.project, 'started_at': common.now(),
        'profile': selected, 'source_sha': plan['source_sha']})
    failed = False
    try:
        for target, expected in plan['images'].items():
            common.require(common.command('docker', 'image', 'inspect', plan['image_prefix'] + '-' + target,
                '--format', '{{.Id}}') == expected, '고정한 이미지가 변경됐습니다.')
        pilot.setup()
        pilot.fixture()
        for index, condition in enumerate(SCHEDULE, 1):
            print(f'{index:02d}-{condition}: started', flush=True)
            pilot.run_one(index, condition)
            result = common.read(directory / 'runs' / f'{index:02d}-{condition}' / 'result.json')
            common.write(directory / 'runs' / f'{index:02d}-{condition}' / 'condition-check.json',
                {'condition': condition, 'job_completed': result['outcome'] == 'completed',
                 'fault_required': condition != 'normal', 'fault_injected': result['fault'] is not None})
            common.require(condition == 'normal' or result['fault'] is not None, '렌더가 먼저 끝나 장애 주입이 성립하지 않았습니다.')
            common.require(not pilot.cleanup_errors, '장애 해제 또는 실행 후 복귀가 실패했습니다.')
            print(f'{index:02d}-{condition}: completed', flush=True)
        pilot.audit_all()
    except BaseException:
        failed = True
        (directory / 'session-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        pilot.cleanup()
        common.summarize(directory, selected)
        session = common.read(directory / 'session.json')
        session.update(status='failed' if failed or pilot.cleanup_errors else 'completed', ended_at=common.now())
        common.write(directory / 'session.json', session)
        common.archive(directory)
        count = verify_archive(directory)
        common.write(directory / 'verification.json', {'archive_verified': True, 'manifest_files': count, 'sha256': common.digest(directory / 'raw.tar.gz')})
        if not failed and not pilot.cleanup_errors:
            common.require(re.fullmatch(r'rendergrid-small54-[0-9]{14}-[0-9a-f]{4}', pilot.project) is not None, '전용 프로젝트 이름이 다릅니다.')
            common.command(*pilot.compose, 'down', '--volumes', '--remove-orphans', timeout=120)
            for arguments in (('ps', '-aq'), ('volume', 'ls', '-q'), ('network', 'ls', '-q')):
                common.require(not common.command('docker', *arguments, '--filter', f'label=com.docker.compose.project={pilot.project}'), '전용 측정 자원이 남았습니다.')
            after = {row['id']: row for row in common.containers()}
            before = common.read(directory / 'preserved-before.json')
            common.require(all(after.get(row['id']) == row for row in before), '기존 환경 상태가 달라졌습니다.')
            common.write(directory / 'resource-cleanup.json', {'own_resources_removed': True, 'preserved_container_count': len(before)})
    common.require(not pilot.cleanup_errors, '측정 후 복원에 실패했습니다.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('prepare', 'run'))
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--source-root', type=Path)
    parser.add_argument('--docker-storage-path', action='append')
    args = parser.parse_args()
    args.root = args.root.resolve()
    if args.action == 'prepare':
        prepare(args)
    else:
        run(args)


if __name__ == '__main__':
    main()
