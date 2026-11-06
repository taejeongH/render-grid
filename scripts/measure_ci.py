"""#85 수집 계약을 재사용해 같은 Linux runner에서 두 버전을 번갈아 사전 검증한다."""

import argparse
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import time
import traceback

import measure_local as common

PROFILE = Path(__file__).with_name('measurement86.json')


def plan(base, candidate):
    for sha in (base, candidate):
        common.require(isinstance(sha, str) and re.fullmatch(r'[0-9a-f]{40}', sha) is not None, '버전은 전체 40자리 커밋 SHA여야 합니다.')
    return [{'index': index, 'variant': variant, 'sha': sha}
            for index, (variant, sha) in enumerate([('A', base), ('B', candidate)] * 2, 1)]


def compose_override(profile, image):
    services = {}
    for name, resource in profile['resources'].items():
        memory = int(resource['memory_gib'] * common.GIB)
        services[name] = {'cpus': resource['cpus'], 'mem_limit': memory, 'memswap_limit': memory}
        if name == 'server' or name.startswith('worker-'):
            services[name]['image'] = f'{image}-' + ('server' if name == 'server' else 'worker')
    return {'services': services}


def validate_budget(root, profile):
    # 압축본을 추가할 공간을 남기도록 수집 중에는 전체 상한의 절반에서 멈춘다.
    common.require(common.tree_bytes(root) < profile['limits']['raw_bytes'] // 2, '전체 CI 자료 크기 상한에 도달했습니다.')


class CiPilot(common.Pilot):
    def __init__(self, root, storage, profile, image, shared):
        super().__init__(root, storage, profile)
        self.project = self.project.replace('measure85-', 'measure86-')
        self.compose[3] = self.project
        self.prebuilt = True
        self.shared_input = shared
        self.aggregate_root = shared.parent
        override = root / 'compose-override.json'
        common.write(override, compose_override(profile, image))
        self.compose += ['-f', str(override)]

    def check_budget(self):
        super().check_budget()
        validate_budget(self.aggregate_root, self.profile)

    def cleanup(self):
        super().cleanup()
        if self.mutated:
            self.safe_cleanup(lambda: common.command(*self.compose, 'down', '--volumes', '--remove-orphans', timeout=90), 'down_volumes')
            self.safe_cleanup(self.verify_removed, 'verify_removed')
        common.write(self.root / 'cleanup-ci.json', {'errors': self.cleanup_errors,
                     'volumes_deleted': self.mutated and not self.cleanup_errors})
        (self.root / '.env').unlink(missing_ok=True)

    def verify_removed(self):
        for arguments in (('ps', '-aq'), ('volume', 'ls', '-q')):
            common.require(not common.command('docker', *arguments, '--filter',
                f'label=com.docker.compose.project={self.project}'), 'CI 전용 컨테이너 또는 볼륨이 남았습니다.')


def sampling_summary(root):
    timestamps = [common.timestamp(row['after']) for row in common.lines(root / 'resources.jsonl')
                  if row.get('kind') == 'containers' and 'raw' in row]
    return common.variation([right - left for left, right in zip(timestamps, timestamps[1:])])


def report(root, records):
    status = ('failed' if (root / 'error.txt').exists() or (root / 'build-error.txt').exists()
              or any(row['status'] == 'failed' for row in records) else
              'completed' if len(records) == 4 and all(row['status'] == 'completed' for row in records) else 'not_started')
    common.write(root / 'summary.json', {'status': status, 'runs': records, 'performance_pass_threshold': None,
        'variation_by_variant': {variant: common.variation([row['job_seconds'] for record in records
            if record['variant'] == variant for row in record.get('summary', {}).get('runs', [])
            if row['condition'] == 'normal' and row['outcome'] == 'completed']) for variant in ('A', 'B')}})
    lines = ['# CI 사전 검증', '', f'전체 상태: {status}', '', '성능 합격 기준은 정하지 않았다. 예열은 편차 집계에서 제외한다.', '',
             '| 순서 | 버전 | SHA | 상태 |', '|---|---|---|---|']
    lines += [f"| {r['index']} | {r['variant']} | {r['sha']} | {r['status']} |" for r in records]
    lines += ['', '실제 수집 간격과 누락은 각 실행의 analysis.json/resources 및 sampling.json을 확인한다.',
              '로컬과 CI의 절대 시간을 성능 우열로 비교하지 않는다.']
    (root / 'report.md').write_text('\n'.join(lines) + '\n', encoding='utf-8')
    # 외부 의존성 없이 다운로드 가능한 간단한 실행시간 그래프를 만든다.
    bars = []
    for record in records:
        for run in record.get('summary', {}).get('runs', []):
            if run.get('job_seconds') is not None and run['condition'] == 'normal':
                bars.append((f"{record['index']}-{record['variant']}", run['job_seconds']))
    maximum = max((value for _, value in bars), default=1) or 1
    parts = ['<svg xmlns="http://www.w3.org/2000/svg" width="640" height="220"><rect width="640" height="220" fill="white"/>']
    for index, (label, value) in enumerate(bars):
        y = 20 + index * 45
        parts.append(f'<text x="10" y="{y+20}">{label}</text><rect x="60" y="{y}" width="{450*value/maximum}" height="25" fill="#3574b8"/><text x="520" y="{y+20}">{value:.2f}s</text>')
    (root / 'job-seconds.svg').write_text(''.join(parts) + '</svg>', encoding='utf-8')


def run(args):
    root = args.root.resolve()
    common.require(not (root / 'plan.json').exists(), '기존 CI 세션을 재사용하지 않습니다.')
    root.mkdir(parents=True, exist_ok=True)
    profile = common.read(PROFILE)
    records = []
    try:
        common.require(profile['status'] == 'approved', 'CI 프로필의 사용자 확인이 필요합니다.')
        common.require(args.cost_checked, '포함 사용량과 추가 지출 차단 설정을 먼저 확인해야 합니다.')
        sequence = plan(args.base_sha, args.candidate_sha)
        builds = common.read(root / 'builds.json')
        common.require(builds['A']['sha'] == args.base_sha and builds['B']['sha'] == args.candidate_sha, '빌드 버전과 측정 버전이 다릅니다.')
        common.write(root / 'plan.json', {'sequence': sequence, 'profile': profile,
            'runner_image': os.environ.get('ImageOS'), 'runner_version': os.environ.get('ImageVersion'),
            'workflow_sha': os.environ.get('GITHUB_SHA'), 'run_id': os.environ.get('GITHUB_RUN_ID')})
        common.write(root / 'host.json', common.environment_snapshot())
        storage = common.discover_storage(None)
        for entry in sequence:
            validate_budget(root, profile)
            directory = root / f"{entry['index']:02d}-{entry['variant']}"
            directory.mkdir()
            record = {**entry, 'status': 'started'}
            records.append(record)
            image = 'rendergrid-ci-' + entry['variant'].lower()
            for target, expected in builds[entry['variant']]['images'].items():
                actual = common.command('docker', 'image', 'inspect', image + '-' + target, '--format', '{{.Id}}')
                common.require(actual == expected, '빌드 후 이미지 태그가 변경되었습니다.')
            pilot = CiPilot(directory, storage, profile, image, root / 'shared-input')
            pilot.collector_mode = getattr(args, 'collector_mode', 'legacy')
            common.write(directory / 'session.json', {**entry, 'profile': profile, 'project': pilot.project,
                         'collector_mode': pilot.collector_mode, 'collector_schema_version': 2})
            try:
                pilot.setup()
                pilot.fixture()
                for index, condition in enumerate(profile['schedule'], 1):
                    pilot.run_one(index, condition)
                record['status'] = 'completed'
            except BaseException:
                record['status'] = 'failed'
                (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
                raise
            finally:
                pilot.cleanup()
                record['summary'] = common.summarize(directory, profile)
                for path in (directory / 'runs').glob('*'):
                    common.write(path / 'sampling.json', sampling_summary(path))
                if pilot.cleanup_errors:
                    record['status'] = 'failed'
                common.require(not pilot.cleanup_errors, 'CI 전용 자원 정리가 실패했습니다.')
    except BaseException:
        (root / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        report(root, records)


def build(args):
    root = args.root.resolve()
    common.require(not root.exists(), '기존 CI 결과 디렉터리를 재사용하지 않습니다.')
    root.mkdir(parents=True)
    profile = common.read(PROFILE)
    common.require(profile['status'] == 'approved', 'CI 프로필의 사용자 확인이 필요합니다.')
    builds = {}
    try:
        common.write(root / 'build-environment.json', {
            'host': common.environment_snapshot(), 'python': common.command('python3', '--version'),
            'node': common.command('node', '--version'),
            'docker': common.command('docker', 'version', '--format', '{{json .}}'),
            'compose': common.command('docker', 'compose', 'version')})
        for variant, source in (('A', args.base_path), ('B', args.candidate_path)):
            source = source.resolve()
            sha = common.command('git', '-C', str(source), 'rev-parse', 'HEAD')
            common.require(not common.command('git', '-C', str(source), 'status', '--porcelain'), '빌드 소스가 변경되었습니다.')
            builds[variant] = {'sha': sha, 'images': {}, 'started_at': common.now()}
            for target in ('server', 'worker'):
                capacity = common.capacity_report(root, common.discover_storage(None), profile['limits']['min_free_bytes'])
                common.write(root / f'capacity-{variant}-{target}.json', capacity)
                common.require(capacity['ok'], '빌드 전 여유 공간이 부족합니다.')
                image = f'rendergrid-ci-{variant.lower()}-{target}'
                with (root / f'build-{variant}-{target}.log').open('xb') as log:
                    process = subprocess.Popen(['docker', 'build', '--progress=plain', '--target', target,
                        '-f', str(source / 'docker/Dockerfile'), '-t', image, str(source)], stdout=log, stderr=subprocess.STDOUT)
                    end = time.monotonic() + 1200
                    try:
                        while process.poll() is None:
                            validate_budget(root, profile)
                            common.require(time.monotonic() < end, '빌드 시간 상한에 도달했습니다.')
                            time.sleep(0.5)
                        common.require(process.returncode == 0, '측정 이미지 빌드가 실패했습니다.')
                    finally:
                        if process.poll() is None:
                            process.terminate()
                            process.wait(timeout=15)
                builds[variant]['images'][target] = common.command('docker', 'image', 'inspect', image, '--format', '{{.Id}}')
            builds[variant]['ended_at'] = common.now()
    except BaseException:
        (root / 'build-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        common.write(root / 'builds.json', builds)


def cleanup(root):
    errors = []
    for session in root.glob('*/session.json'):
        project = common.read(session)['project']
        common.require(re.fullmatch(r'rendergrid-measure86-[0-9]{14}-[0-9a-f]{4}', project) is not None,
                       'CI 전용 프로젝트 이름이 유효하지 않습니다.')
        # 세션에 기록된 정확한 project label만 사용하며 다른 환경은 정리하지 않는다.
        for kind, listing, removal in (
                ('containers', ['ps', '-aq'], ['rm', '-f']),
                ('volumes', ['volume', 'ls', '-q'], ['volume', 'rm']),
                ('networks', ['network', 'ls', '-q'], ['network', 'rm'])):
            try:
                identities = common.command('docker', *listing, '--filter',
                    f'label=com.docker.compose.project={project}').splitlines()
                for identity in identities:
                    common.command('docker', *removal, identity, timeout=60)
                common.require(not common.command('docker', *listing, '--filter',
                    f'label=com.docker.compose.project={project}'), 'CI 전용 자원이 남았습니다.')
            except Exception as error:
                errors.append({'project': project, 'kind': kind, 'error': str(error)})
        (session.parent / '.env').unlink(missing_ok=True)
    root.mkdir(parents=True, exist_ok=True)
    common.write(root / 'cleanup-fallback.json', {'errors': errors})
    common.require(not errors, 'CI 후속 정리가 실패했습니다.')


def package(root):
    # 성공/실패 자료 모두 묶고 비밀 .env는 공통 압축 규칙으로 제외한다.
    profile = common.read(PROFILE)
    root.mkdir(parents=True, exist_ok=True)
    if not (root / 'summary.json').exists():
        report(root, [])
    # 수집 상한 도달로 실패했어도 이미 남은 자료의 압축은 반드시 시도한다.
    common.archive(root)
    common.require(common.tree_bytes(root) < profile['limits']['raw_bytes'], '압축 후 전체 CI 자료 상한을 초과했습니다.')
    metadata = common.read(root / 'archive.json')
    metadata.pop('review_after', None)
    metadata.update(retention_days=3, automatic_deletion=True, logical_location='artifact/raw.tar.gz')
    common.write(root / 'archive.json', metadata)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('build', 'run', 'cleanup', 'package', 'plan'))
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--base-sha')
    parser.add_argument('--candidate-sha')
    parser.add_argument('--base-path', type=Path)
    parser.add_argument('--candidate-path', type=Path)
    parser.add_argument('--cost-checked', action='store_true')
    parser.add_argument('--collector-mode', choices=common.MODES, default='legacy')
    args = parser.parse_args()
    if args.action == 'plan':
        print(json.dumps(plan(args.base_sha, args.candidate_sha)))
    elif args.action == 'build':
        build(args)
    elif args.action == 'cleanup':
        cleanup(args.root)
    elif args.action == 'package':
        package(args.root)
    else:
        # 취소 시에도 Python의 finally로 정리/기록을 시도한다. SIGKILL은 runner 폐기에 의존한다.
        signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))
        run(args)


if __name__ == '__main__':
    main()
