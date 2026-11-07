"""이슈 #94에서 승인된 Worker 두 개의 claim 주기 대조 실험을 실행한다."""

import argparse
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import shutil
import statistics
import threading
import time
import traceback

import measure_local as common
from measure_collector_comparison import BUILD_PATHS, ComparisonPilot, INPUTS
from measure_small_preflight import verify_archive


APPROVAL = 'https://github.com/taejeongH/render-grid/issues/94#issuecomment-6704394323'
PRODUCT = '54d7c77'
ORDERS = ((10000, 2000, 1000, 500), (1000, 500, 10000, 2000), (2000, 10000, 500, 1000))
PHASES = (0.15, 0.45, 0.75)
IDLE_SECONDS = 60
SESSION_SECONDS = 1800
DB_COUNTERS = ('xact_commit', 'xact_rollback', 'blks_read', 'blks_hit',
               'tup_returned', 'tup_fetched', 'tup_inserted', 'tup_updated', 'deadlocks')


def events(directory):
    return [event for page in common.lines(directory / 'gateway.jsonl') for event in page['events']]


def utc(timestamp):
    return datetime.fromtimestamp(timestamp, timezone.utc).isoformat()


def requests(rows, start, end):
    window = [row for row in rows if row.get('started_at') and
              start <= common.timestamp(row['started_at']) < end]
    result = {}
    for name, suffix, statuses in [('claim', '/tasks/claim', (200, 204)),
                                    ('heartbeat', '/heartbeat', (200,))]:
        selected = [row for row in window if row['path'].endswith(suffix) and row['method'] == 'POST']
        accepted = [row for row in selected if row['event'] == 'response' and row['status'] in statuses]
        result[name] = {'total': len(selected), 'failed': len(selected) - len(accepted)}
        for status in statuses:
            delays = [1000 * row['elapsed_seconds'] for row in accepted if row['status'] == status]
            result[name][str(status)] = {'n': len(delays), 'median_ms': statistics.median(delays) if delays else None,
                                         'max_ms': max(delays, default=None)}
        if name == 'heartbeat':
            gaps = []
            for worker in {row['worker_id'] for row in accepted}:
                times = sorted(common.timestamp(row['started_at']) for row in accepted if row['worker_id'] == worker)
                gaps.extend(b - a for a, b in zip(times, times[1:]))
            result[name]['max_gap_seconds'] = max(gaps, default=None)
    return result


def waits(snapshot, ready):
    attempts = sorted(snapshot['task_attempt'], key=lambda row: row['assigned_at'])
    distinct = len({row['worker_id'] for row in attempts}) == len(snapshot['task']) == len(attempts)
    tasks = {row['id']: row for row in snapshot['task']}
    return [{'frame': tasks[row['task_id']]['frame_number'], 'worker': row['worker_id'],
             'task_created_to_assigned_seconds': common.timestamp(row['assigned_at']) -
                                                common.timestamp(tasks[row['task_id']]['created_at']),
             'slot_shortage_excluded': ready and (distinct or index == 0) and row['attempt_number'] == 1}
            for index, row in enumerate(attempts)]


class ClaimPilot(ComparisonPilot):
    def __init__(self, root, storage, profile, deadline, images):
        super().__init__(root, storage, profile, deadline, images)
        self.collector_mode = 'bounded'
        self.interval = ORDERS[0][0]
        self.phase = PHASES[0]
        self.phase_record = None
        self.override = root / 'compose-claim.json'
        self.compose += ['-f', str(self.override)]
        self.configure(self.interval)

    def configure(self, interval):
        common.write(self.override, {'services': {
            'postgres': {'command': ['postgres', '-c', 'log_lock_waits=on']},
            **{service: {'environment': {'WORKER_CLAIM_INTERVAL_MILLIS': str(interval)}}
               for service in ('worker-1', 'worker-2')}}})

    def use_interval(self, interval, images):
        self.check_budget()
        self.require_no_overlap()
        if self.interval != interval:
            self.configure(interval)
            self.invoke(*self.compose, 'up', '-d', '--no-deps', '--no-build', '--force-recreate',
                        'worker-1', 'worker-2', maximum=60)
            self.interval = interval
        self.verify_images(images)
        self.wait(self.ready_workers)

    def db(self):
        sql = ('SELECT row_to_json(d) FROM (SELECT clock_timestamp() AS at, stats_reset, '
               + ', '.join(DB_COUNTERS) + ' FROM pg_stat_database WHERE datname=current_database()) d;')
        return json.loads(self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql',
                                     '-XqAt', '-v', 'ON_ERROR_STOP=1', '-U', 'rendergrid', '-d', 'rendergrid', input=sql))

    def idle(self, directory):
        directory.mkdir(parents=True)
        self.gate_events(directory)
        before = self.db()
        start_mono = time.monotonic()
        start = common.now()
        stop = threading.Event()
        collector = threading.Thread(target=self.collect, args=(directory, stop), daemon=True)
        collector.start()
        try:
            while (left := start_mono + IDLE_SECONDS - time.monotonic()) > 0:
                self.check_budget()
                common.require(not (directory / 'collector-error.txt').exists(), '유휴 자원 수집이 중단됐습니다.')
                time.sleep(min(1, left, self.remaining()))
        finally:
            stop.set()
            collector.join(timeout=35)
            end = (datetime.fromisoformat(start) + timedelta(seconds=IDLE_SECONDS)).isoformat()
            common.write(directory / 'window.json', {'start': start, 'end': end, 'db_before': before,
                         'collector_joined': not collector.is_alive(), 'collector_mode': self.collector_mode})
        common.require(not collector.is_alive() and not (directory / 'collector-error.txt').exists(),
                       '유휴 자원 수집 종료에 실패했습니다.')
        after = self.db()
        rows = self.gate_events(directory)
        common.require(rows['lost'] == 0, '유휴 요청 원본에 공백이 있습니다.')
        observed = requests(events(directory), common.timestamp(start), common.timestamp(end))
        resources = common.resource_summary(common.lines(directory / 'resources.jsonl'), start, end, self.profile)
        common.require(before['stats_reset'] == after['stats_reset'], 'DB 통계가 초기화됐습니다.')
        db_delta = {key: after[key] - before[key] for key in DB_COUNTERS}
        common.require(all(value >= 0 for value in db_delta.values()), 'DB 통계가 역전됐습니다.')
        common.write(directory / 'summary.json', {'requests': observed, 'resources': resources,
                     'expected_claims': 2 * IDLE_SECONDS * 1000 / self.interval, 'db_delta': db_delta,
                     'db_before': before, 'db_after': after})
        common.require(observed['claim']['200']['n'] == 0 and observed['claim']['failed'] == 0
                       and observed['heartbeat']['failed'] == 0 and not resources['errors'],
                       '유휴 구간에서 비정상 요청 또는 자원 수집 오류가 발생했습니다.')

    def request(self, base, path='', data=None, **kwargs):
        if base == self.base and path == '/api/v1/jobs' and data is not None:
            # 두 Worker 중 한 Worker의 최근 빈 응답을 기준으로 제출 위상을 바꾼다.
            recent = super().request(self.gate)['events']
            empty = [row for row in recent if row.get('status') == 204 and row['path'].endswith('/tasks/claim')]
            period = self.interval / 1000
            ready = self.ready_workers()
            common.require(ready, 'Job 제출 직전 두 Worker의 슬롯이 준비되지 않았습니다.')
            anchor = empty[-1]['started_at'] if empty else None
            if anchor:
                elapsed = common.timestamp(common.now()) - common.timestamp(anchor)
                time.sleep(min((self.phase * period - elapsed) % period, self.remaining()))
            self.phase_record = {'target_fraction': self.phase, 'anchor_claim_started_at': anchor,
                                 'ready_workers': ready, 'before_submission': common.now()}
        return super().request(base, path, data, **kwargs)

    def compare(self, images):
        for round_number, order in enumerate(ORDERS, 1):
            self.phase = PHASES[round_number - 1]
            for offset, interval in enumerate(order, 1):
                index = (round_number - 1) * len(order) + offset
                common.require(self.remaining(125) >= 125, '다음 유휴 관측과 Job을 위한 세션 시간이 부족합니다.')
                self.use_interval(interval, images)
                print(f'{index:02d}/12 {interval}ms', flush=True)
                idle_dir = self.root / 'idle' / f'{index:02d}-{interval}'
                self.idle(idle_dir)
                self.require_no_overlap()
                self.cpu_after = None
                self.phase_record = None
                self.run_one(index, 'normal')
                directory = self.root / 'runs' / f'{index:02d}-normal'
                result = common.read(directory / 'result.json')
                snapshot = common.read(directory / 'database.json')
                start, end = map(common.timestamp, (result['observation_start'], result['observation_end']))
                self.gate_events(directory)
                render_requests = requests(events(directory), start, end)
                expired = sum(row['status'] == 'EXPIRED' for row in snapshot['task_attempt'])
                common.write(directory / 'claim.json', {'interval_ms': interval, 'round': round_number,
                    'phase': self.phase_record, 'requests': render_requests, 'expired_attempts': expired,
                    'waits': waits(snapshot, self.phase_record['ready_workers']),
                    'job_seconds': result['analysis']['job_created_to_finished_seconds']})
                common.require(not expired and not render_requests['claim']['failed'] and
                               not render_requests['heartbeat']['failed'] and not self.cleanup_errors,
                               '렌더 구간에서 요청, Lease 또는 정리 오류가 발생했습니다.')


def run(args):
    deadline = time.monotonic() + SESSION_SECONDS
    root = args.root.resolve()
    profile = common.read(common.PROFILE)
    profile['pause_projects'] = []
    profile['limits']['session_seconds'] = SESSION_SECONDS
    sha, frames, resolution = INPUTS['short']
    profile['input'].update(frames=frames, resolution=resolution)
    storage = common.discover_storage(args.docker_storage_path)
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker 및 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    common.require(common.digest(args.short_input / 'input.zip') == sha, '기존 2프레임 ZIP 해시가 다릅니다.')
    repo = str(common.REPOSITORY)
    product = common.command('git', '-C', repo, 'rev-parse', PRODUCT + '^{commit}')
    common.require(not common.command('git', '-C', repo, 'diff', '--name-only', product, '--', *BUILD_PATHS),
                   '작업 트리의 제품 또는 빌드 파일이 고정 버전과 다릅니다.')
    images = {}
    provenance = {row['target']: row for row in common.read(args.image_manifest) if row['variant'] == 'after'}
    for target in ('server', 'worker'):
        row = provenance[target]
        common.require(not common.command('git', '-C', repo, 'diff', '--name-only', row['revision'],
                       product, '--', *BUILD_PATHS), '재사용 이미지의 제품 또는 빌드 파일이 다릅니다.')
        actual = common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', row['image'])
        common.require(actual == row['id'], '재사용 이미지 ID가 고정 기록과 다릅니다.')
        for service in ((target,) if target == 'server' else ('worker-1', 'worker-2')):
            images[service] = {'tag': row['image'], 'id': actual}
    for service, tag in [('postgres', 'postgres:18.6'), ('gateway', 'node:22.19.0-bookworm-slim')]:
        images[service] = {'tag': tag, 'id': common.command('docker', 'image', 'inspect', '--format', '{{.Id}}', tag)}
    root.mkdir(parents=True, exist_ok=False)
    pilot = ClaimPilot(root, storage, profile, deadline, images)
    common.write(root / 'plan.json', {'approval': APPROVAL, 'product_sha': product, 'images': images,
        'image_provenance': provenance, 'orders': ORDERS, 'phase_fractions': PHASES, 'profile': profile,
        'collector_mode': 'bounded', 'input_sha256': sha, 'started_at': common.now(),
        'tools': {name: common.digest(common.REPOSITORY / 'scripts' / name) for name in
                  ('measure_claim94.py', 'measure_local.py', 'resource_collector.py',
                   'measure_collector_comparison.py', 'measurement_gateway.mjs', 'compose.measurement.yaml')}})
    try:
        pilot.require_no_overlap()
        shutil.copyfile(args.short_input / 'input.zip', root / 'input.zip')
        shutil.copytree(args.short_input / 'fixture', root / 'fixture')
        pilot.setup()
        pilot.register_fixture(root)
        pilot.compare(images)
    except BaseException:
        (root / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
        raise
    finally:
        if pilot.mutated:
            pilot.safe_cleanup(lambda: (root / 'postgres.log').write_text(
                               common.command(*pilot.compose, 'logs', '--no-color', 'postgres', timeout=30),
                               encoding='utf-8'),
                               'postgres_logs')
        pilot.cleanup()
        common.write(root / 'session-end.json', {'finished_at': common.now(), 'minimum_free_bytes': pilot.capacity_minimum,
                     'elapsed_seconds': time.monotonic() - (deadline - SESSION_SECONDS)})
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
    parser.add_argument('--image-manifest', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append', required=True)
    run(parser.parse_args())
