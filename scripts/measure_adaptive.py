"""승인된 적응형 반복 측정과 원본 검증 후 전용 자원 정리를 수행한다."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import re
import shutil
import statistics
import threading
import time
import traceback
import zipfile

import measure_local as common
import measure_small_preflight as small

PROFILE = Path(__file__).with_name('measurement54_adaptive.json')
CONDITIONS = ('normal', 'worker_kill', 'network', 'server_restart')


def profile():
    approved = common.read(PROFILE)
    common.require(approved == {
        'schema_version': 1, 'status': 'approved_adaptive',
        'base_approval': 'https://github.com/taejeongH/render-grid/issues/54#issuecomment-6659027013',
        'input_sha256': '2a6f3cffdec40e7d9fcba61f7e1bcf18169a4ab674910a6549d903974eedd64b',
        'minimum_check_samples': 4, 'cv_percent_max': 10, 'mean_change_percent_max': 5,
        'consecutive_passes': 2, 'maximum_samples': 10, 'session_rounds': [[1, 5], [6, 10]],
        'warmup_jobs_per_session': 1, 'idle_seconds_per_session': 120}, '확정한 적응형 반복 규칙과 다릅니다.')
    _, selected = small.profile()
    common.require(selected['limits'] == {'job_seconds': 600, 'session_seconds': 3600,
        'injection_seconds': 120, 'recovery_seconds': 120, 'raw_bytes': 5 * common.GIB,
        'min_free_bytes': 20 * common.GIB}, '승인된 안전 상한을 변경할 수 없습니다.')
    return approved, selected


def decision(values):
    common.require(len(values) <= 10 and all(isinstance(value, (int, float)) and not isinstance(value, bool)
        and math.isfinite(value) and value > 0 for value in values), '판정에는 최대 열 개의 유효한 완료시간만 사용할 수 있습니다.')
    trace, streak, previous, stopped = [], 0, None, False
    for count in range(1, len(values) + 1):
        common.require(not stopped, '이미 종료된 조건에 추가 표본이 있습니다.')
        mean = statistics.mean(values[:count])
        cv = statistics.stdev(values[:count]) / mean * 100 if count > 1 else None
        change = abs(mean - previous) / previous * 100 if previous is not None else None
        passed = count >= 4 and cv <= 10 and change <= 5
        streak = streak + 1 if passed else 0
        status = 'stability_rule_met' if streak >= 2 else 'maximum_reached' if count == 10 else 'collecting'
        trace.append({'n': count, 'mean_seconds': mean, 'cv_percent': cv, 'mean_change_percent': change,
            'passed': passed, 'consecutive_passes': streak, 'status': status})
        previous, stopped = mean, status != 'collecting'
    return {'status': trace[-1]['status'] if trace else 'collecting', 'n': len(values), 'values': values[:], 'trace': trace}


def order(round_number):
    return [CONDITIONS[(position + round_number - 1) % 4] for position in range(4)]


def histories(root):
    values = {condition: [] for condition in CONDITIONS}
    for path in sorted(root.glob('session-*/runs/*/result.json')):
        run = common.read(path)
        if run['condition'] == 'warmup':
            continue
        common.require(run['outcome'] == 'completed', '실패 또는 미완료 뒤에는 추가 측정을 진행하지 않습니다.')
        check_path = path.parent / 'condition-check.json'
        common.require(check_path.exists(), '실행 조건 검증 기록이 없습니다.')
        check = common.read(check_path)
        common.require(check['fault_required'] == (run['condition'] != 'normal')
            and (not check['fault_required'] or check['fault_injected']), '필수 장애 주입이 확인되지 않은 표본입니다.')
        values[run['condition']].append(run['analysis']['job_created_to_finished_seconds'])
    return {condition: decision(samples) for condition, samples in values.items()}


class AdaptivePilot(small.SmallPilot):
    def __init__(self, directory, plan):
        super().__init__(directory, plan)
        self.project = self.project.replace('small54-', 'adaptive54-')
        self.compose[3] = self.project
        self.input_sha256 = plan['input_sha256']

    def fixture(self):
        common.require(common.digest(self.shared_input / 'input.zip') == self.input_sha256, '공유 입력 ZIP이 변경됐습니다.')
        super().fixture()
        actual = common.read(self.root / 'input.json')
        actual['common_fixture_script_sha256'] = actual.pop('generator_sha256')
        actual.update(input_mode='verified_shared_input', expected_input_sha256=self.input_sha256)
        common.require(actual['sha256'] == self.input_sha256, '업로드한 입력 해시가 다릅니다.')
        common.write(self.root / 'input.json', actual)


def verify_fixture(shared):
    manifest = small.source_manifest(shared / 'fixture')
    # settings.json은 진단 파일이며 기존 ZIP 계약의 렌더 입력에는 포함하지 않는다.
    assets = [row for row in manifest if row['path'] != 'settings.json']
    with zipfile.ZipFile(shared / 'input.zip') as archive:
        common.require(set(archive.namelist()) == {row['path'] for row in assets}, '입력 ZIP의 파일 집합이 다릅니다.')
        for row in assets:
            common.require(hashlib.sha256(archive.read(row['path'])).hexdigest() == row['sha256'], '공유 fixture와 ZIP 바이트가 다릅니다.')
    return manifest


def initialize(args):
    approved, selected = profile()
    common.require(not args.root.exists() and args.input_root is not None, '새 원본 경로와 검증된 입력 경로가 필요합니다.')
    common.require(re.fullmatch(r'https://github\.com/taejeongH/render-grid/issues/54#issuecomment-[0-9]+', args.registration_url or '')
        is not None, '실행 전 고정 기록의 이슈 댓글 주소가 필요합니다.')
    common.require(not common.command('git', 'status', '--porcelain'), '도구와 계획을 먼저 커밋해야 합니다.')
    source = common.read(args.input_root / 'plan.json')
    common.require(source['input_sha256'] == approved['input_sha256']
        and common.digest(args.input_root / 'shared-input/input.zip') == approved['input_sha256'], '승인한 작은 입력 ZIP이 아닙니다.')
    common.require(common.command('git', '-C', str(args.root.parent), 'check-ignore', str(args.root / 'plan.json')),
        '원본은 Git에서 제외된 새 경로에 보관해야 합니다.')
    storage = [Path(path) for path in source['storage_paths']]
    capacity = common.capacity_report(args.root, storage, selected['limits']['min_free_bytes'])
    common.require(capacity['ok'], '실제 Docker 및 결과 드라이브에 20GiB 여유가 필요합니다.')
    # 사전 확인 때의 제품 이미지와 현재 제품 트리가 같은지 확인한다.
    trees = {}
    for path in ('server', 'worker', 'docker/Dockerfile'):
        trees[path] = common.command('git', 'rev-parse', f'HEAD:{path}')
        common.require(trees[path] == common.command('git', 'rev-parse', f'{source["source_sha"]}:{path}'), '사전 확인 이후 제품 코드가 달라졌습니다.')
    for target, expected in source['images'].items():
        common.require(common.command('docker', 'image', 'inspect', source['image_prefix'] + '-' + target,
            '--format', '{{.Id}}') == expected, '사전 확인 이미지가 변경됐습니다.')
    manifest = verify_fixture(args.input_root / 'shared-input')
    selected.update(approval=args.registration_url, schedule=[])
    args.root.mkdir(parents=True)
    shutil.copytree(args.input_root / 'shared-input', args.root / 'shared-input')
    common.write(args.root / 'plan.json', {'adaptive_profile': approved, 'profile': selected,
        'source_sha': common.command('git', 'rev-parse', 'HEAD'), 'product_trees': trees,
        'image_source_sha': source['source_sha'], 'image_prefix': source['image_prefix'], 'images': source['images'],
        'input_sha256': approved['input_sha256'], 'input_fixture_manifest': manifest,
        'storage_paths': source['storage_paths'], 'initial_capacity': capacity, 'created_at': common.now(),
        'registration_url': args.registration_url, 'round_orders': {str(number): order(number) for number in range(1, 11)},
        'maximum_main_jobs': 40, 'maximum_warmup_jobs': 2})
    common.write(args.root / 'preserved-before.json', common.containers())


def run_rounds(pilot, root, first, last):
    index = 1
    for round_number in range(first, last + 1):
        for condition in order(round_number):
            state = histories(root)[condition]
            if state['status'] != 'collecting':
                continue
            common.require(state['n'] == round_number - 1, '조건별 회차가 고정 순서와 다릅니다.')
            index += 1
            print(f'{pilot.root.name}/{condition}/{round_number:02d}: started', flush=True)
            pilot.run_one(index, condition)
            directory = pilot.root / 'runs' / f'{index:02d}-{condition}'
            result = common.read(directory / 'result.json')
            check = {'fault_required': condition != 'normal', 'fault_injected': result['fault'] is not None}
            common.write(directory / 'condition-check.json', check)
            common.require(result['outcome'] == 'completed' and (condition == 'normal' or check['fault_injected']),
                'Job 완료 또는 필수 장애 주입이 성립하지 않았습니다.')
            common.require(not pilot.cleanup_errors, '장애 해제 또는 실행 후 복귀가 실패했습니다.')
            current = histories(root)[condition]
            record = {'condition': condition, 'round': round_number, 'session': pilot.root.name,
                'run': directory.name, 'job_id': result['job_id'], **current['trace'][-1]}
            common.write(directory / 'adaptive-decision.json', record)
            pilot.append(root / 'adaptive-decisions.jsonl', record)
            print(f'{pilot.root.name}/{condition}/{round_number:02d}: completed; CV={record["cv_percent"]}; {record["status"]}', flush=True)


def remove_verified(pilot):
    common.require(not pilot.cleanup_errors and common.read(pilot.root / 'verification.json')['archive_verified']
        and re.fullmatch(r'rendergrid-adaptive54-[0-9]{14}-[0-9a-f]{4}', pilot.project), '검증된 전용 프로젝트만 정리할 수 있습니다.')
    common.command(*pilot.compose, 'down', '--volumes', '--remove-orphans', timeout=120)
    for arguments in (('ps', '-aq'), ('volume', 'ls', '-q'), ('network', 'ls', '-q')):
        common.require(not common.command('docker', *arguments, '--filter', f'label=com.docker.compose.project={pilot.project}'), '전용 자원이 남았습니다.')
    after = {row['id']: row for row in common.containers()}
    before = common.read(pilot.root / 'preserved-before.json')
    common.require(all(after.get(row['id']) == row for row in before), '정리 후 기존 환경 상태가 달라졌습니다.')
    common.write(pilot.root / 'resource-cleanup.json', {'own_resources_removed': True, 'preserved_container_count': len(before)})


def run_session(root, index, bounds):
    plan = common.read(root / 'plan.json')
    common.require(common.command('git', 'rev-parse', 'HEAD') == plan['source_sha']
        and not common.command('git', 'status', '--porcelain'), '고정한 소스와 깨끗한 작업 트리가 필요합니다.')
    directory = root / f'session-{index:02d}'
    directory.mkdir(exist_ok=False)
    pilot = AdaptivePilot(directory, plan)
    common.write(directory / 'session.json', {'status': 'started', 'started_at': common.now(), 'project': pilot.project,
        'source_sha': plan['source_sha'], 'rounds': bounds, 'profile': plan['profile']})
    failed = False
    try:
        for target, expected in plan['images'].items():
            common.require(common.command('docker', 'image', 'inspect', plan['image_prefix'] + '-' + target,
                '--format', '{{.Id}}') == expected, '고정한 이미지가 달라졌습니다.')
        pilot.setup()
        pilot.fixture()
        stop = threading.Event()
        observer = threading.Thread(target=pilot.collect, args=(directory, stop), daemon=True)
        observer.start()
        try:
            end = time.monotonic() + 120
            while time.monotonic() < end:
                pilot.check_budget()
                time.sleep(min(1, end - time.monotonic()))
        finally:
            stop.set()
            observer.join(timeout=45)
            common.require(not observer.is_alive() and not (directory / 'collector-error.txt').exists(), '유휴 관측 수집에 실패했습니다.')
        print(f'{directory.name}/warmup: started', flush=True)
        pilot.run_one(1, 'warmup')
        common.require(not pilot.cleanup_errors, '예열 후 복귀가 실패했습니다.')
        print(f'{directory.name}/warmup: completed', flush=True)
        run_rounds(pilot, root, *bounds)
        pilot.audit_all()
    except BaseException:
        failed = True
        (directory / 'session-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        pilot.cleanup()
        common.summarize(directory, plan['profile'])
        record = common.read(directory / 'session.json')
        record.update(status='failed' if failed or pilot.cleanup_errors else 'completed', ended_at=common.now())
        common.write(directory / 'session.json', record)
        try:
            common.archive(directory)
            count = small.verify_archive(directory)
            common.write(directory / 'verification.json', {'archive_verified': True, 'manifest_files': count,
                'sha256': common.digest(directory / 'raw.tar.gz')})
            if not failed and not pilot.cleanup_errors:
                remove_verified(pilot)
        except BaseException:
            (directory / 'postprocess-error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            raise
    common.require(not pilot.cleanup_errors, '기존 환경 복원이 실패했습니다.')


def run(args):
    approved, _ = profile()
    plan = common.read(args.root / 'plan.json')
    common.require(plan['adaptive_profile'] == approved, '준비한 적응형 계획과 승인 기준이 다릅니다.')
    common.require(not list(args.root.glob('session-*')), '본 측정 세션이 이미 존재합니다.')
    with (args.root / 'execution-started.json').open('x', encoding='utf-8') as stream:
        stream.write(json.dumps({'started_at': common.now()}))
    for index, bounds in enumerate(approved['session_rounds'], 1):
        if all(state['status'] != 'collecting' for state in histories(args.root).values()):
            break
        if index > 1:
            previous = args.root / f'session-{index - 1:02d}'
            common.require(common.read(previous / 'session.json')['status'] == 'completed'
                and common.read(previous / 'resource-cleanup.json')['own_resources_removed'], '앞 세션 검증과 정리가 필요합니다.')
        run_session(args.root, index, bounds)
    final = histories(args.root)
    common.require(all(state['status'] != 'collecting' for state in final.values()), '미종료 조건이 남았습니다.')
    common.write(args.root / 'adaptive-summary.json', final)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('initialize', 'run'))
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--input-root', type=Path)
    parser.add_argument('--registration-url')
    args = parser.parse_args()
    args.root = args.root.resolve()
    if args.action == 'initialize':
        initialize(args)
    else:
        run(args)


if __name__ == '__main__':
    main()
