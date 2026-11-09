"""만료 Attempt 적체가 서버 재기동 뒤 복구와 정상 API에 주는 영향을 측정한다."""

import argparse
import json
import math
from pathlib import Path
import secrets
import statistics
import threading
import time
import traceback
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import measure_local as common
from measure_small_preflight import verify_archive


SOURCE = '78e638a9dec4cf1572eb670835a734f0bcd3c28a'
CASES = (('control', 0, 5, 100), ('default', 300, 5, 100),
         ('delay-2s', 300, 2, 100), ('batch-200', 300, 5, 200))
WINDOW = 35
REQUEST_INTERVAL = 0.2
MATRIX_CASES = tuple((f'delay-{delay}-batch-{batch}', 1000, delay, batch)
                     for delay in (5, 2, 1) for batch in (100, 200, 300))
MATRIX_WINDOW = 65


def case_order(matrix):
    if not matrix:
        return CASES, tuple(reversed(CASES))
    # 설정마다 앞·중간·뒤 위치를 한 번씩 거치도록 시작 위치를 바꾼다.
    return tuple(MATRIX_CASES[offset:] + MATRIX_CASES[:offset] for offset in (0, 3, 6))


def seed_sql(backlog):
    common.require(type(backlog) is int and 0 <= backlog <= 1000, '허용한 시험용 후보 수를 벗어났습니다.')
    return f"""
BEGIN;
INSERT INTO project (id, name, archive_path, created_at)
VALUES (1, '복구 측정 전용 프로젝트', 'measurement.zip', now());
INSERT INTO job (id, project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at, started_at)
SELECT i, 1, 'measurement.blend', 'Scene', 1, 1, 'RUNNING', now()-interval '2 min', now()-interval '2 min'
FROM generate_series(1,{backlog + 1}) AS i;
INSERT INTO worker (id, name, status, cpu_cores, memory_bytes, available_slots, last_heartbeat_at, created_at)
SELECT i, '복구 측정 Worker ' || i, CASE WHEN i=1 THEN 'BUSY' ELSE 'OFFLINE' END, 2, 1073741824, 0,
       now()-CASE WHEN i=1 THEN interval '0 sec' ELSE interval '2 min' END, now()-interval '2 min'
FROM generate_series(1,{backlog + 1}) AS i;
INSERT INTO task (id, job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
SELECT id, id, 1, 'RUNNING', 1, 0, created_at, started_at FROM job;
INSERT INTO task_attempt (id, task_id, worker_id, execution_round, attempt_number, status, lease_expires_at, assigned_at, started_at)
SELECT id, id, id, 1, 1, 'RUNNING', now()+CASE WHEN id=1 THEN interval '60 sec' ELSE interval '-1 sec' END,
       created_at, created_at FROM task;
UPDATE task SET current_attempt_id=id;
COMMIT;
"""


def summarize_requests(rows, ready, duration=WINDOW, kinds=('job', 'heartbeat')):
    window = [row for row in rows if ready <= row['started'] < ready + duration]
    results = {}
    for kind in kinds:
        observed = [row for row in window if row['kind'] == kind]
        successes = sorted(row['milliseconds'] for row in observed if row['ok'])
        results[kind] = {'requests': len(observed), 'failures': len(observed) - len(successes),
                         'p50_ms': statistics.median(successes) if successes else None,
                         'p95_ms': successes[math.ceil(0.95 * len(successes)) - 1] if successes else None,
                         'max_ms': max(successes, default=None)}
    return results


class RecoveryPilot(common.Pilot):
    probe_kinds = ('job', 'heartbeat')
    probe_timeout = 3

    def __init__(self, root, storage, profile, deadline, images, delay, batch, window=WINDOW):
        super().__init__(root, storage, profile)
        self.project = self.project.replace('measure85-', 'backlog57-')
        self.compose[3] = self.project
        self.deadline = self.job_deadline = deadline
        self.images, self.delay, self.batch = images, delay, batch
        self.window = window
        self.override = root / 'override.json'
        self.compose += ['-f', str(self.override)]
        self.token = secrets.token_hex(24)

    def configure(self, enabled):
        common.write(self.override, {'services': {
            'postgres': {'image': self.images['postgres']['tag'], 'pull_policy': 'never',
                         'command': ['postgres', '-c', 'log_lock_waits=on']},
            'server': {'image': self.images['server']['tag'], 'pull_policy': 'never',
                       'command': [f'--rendergrid.worker.detection-enabled={str(enabled).lower()}'], 'environment': {
                'WORKER_DETECTION_DELAY': f'{self.delay}s', 'WORKER_DETECTION_BATCH_SIZE': str(self.batch)}}}})

    def sql(self, statement):
        return self.invoke('docker', 'exec', '-i', self.container('postgres'), 'psql',
                           '-XqAt', '-v', 'ON_ERROR_STOP=1', '-U', 'rendergrid', '-d', 'rendergrid', input=statement)

    def seed(self, backlog):
        self.sql(seed_sql(backlog))

    def observe_db(self):
        return json.loads(self.sql("""
SELECT json_build_object(
    'at', clock_timestamp(),
    'remaining', (SELECT count(*) FROM task_attempt WHERE id BETWEEN 2 AND 1001 AND status='RUNNING'),
    'recovered', (SELECT count(*) FROM task_attempt WHERE id BETWEEN 2 AND 1001 AND status='EXPIRED'),
    'lock_waiters', (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'),
    'xact_commit', xact_commit, 'xact_rollback', xact_rollback)
FROM pg_stat_database WHERE datname=current_database();
"""))

    def verify_recovery(self, backlog):
        data = json.loads(self.sql("""
SELECT json_build_object(
    'rows', (SELECT coalesce(json_agg(row_to_json(r)), '[]') FROM (
        SELECT a.id, a.status, a.finished_at, t.status AS task_status, t.retry_count, t.retry_available_at,
               t.current_attempt_id FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE a.id>1 ORDER BY a.id
    ) r),
    'total_attempts', (SELECT count(*) FROM task_attempt),
    'live_active', (SELECT status='RUNNING' AND lease_expires_at > now() FROM task_attempt WHERE id=1),
    'outputs', (SELECT count(*) FROM render_output));
"""))
        common.require(data['live_active'] and data['outputs'] == 0 and data['total_attempts'] == backlog + 1
                       and len(data['rows']) == backlog, '정상 실행 또는 시험용 Attempt 수가 일치하지 않습니다.')
        common.require(all(row['status'] == 'EXPIRED' and row['task_status'] == 'PENDING'
                           and row['current_attempt_id'] == row['id'] and row['retry_count'] == 1
                           and row['finished_at'] and row['retry_available_at']
                           for row in data['rows']), '일부 Attempt가 복구되지 않았거나 재시도 예약이 일치하지 않습니다.')
        common.write(self.root / 'recovery.json', data)
        return sorted(common.timestamp(row['finished_at']) for row in data['rows'])

    def probe_request(self, kind, index):
        if kind == 'heartbeat':
            return Request(self.base + '/api/v1/internal/workers/1/heartbeat',
                           b'{"availableSlots":0,"activeAttemptIds":[1]}',
                           {'Authorization': 'Bearer ' + self.token, 'Content-Type': 'application/json'})
        return Request(self.base + '/api/v1/jobs/1')

    def probe_ok(self, kind, status, payload):
        if status != 200:
            return False
        if kind == 'heartbeat':
            return any(lease['attemptId'] == 1 for lease in payload['renewedLeases'])
        return payload['id'] == 1

    def probe_interval(self, kind):
        return REQUEST_INTERVAL

    def send_probes(self, kind, stop, rows):
        index = 0
        while not stop.is_set():
            started = time.monotonic()
            latency_start = time.perf_counter()
            started_at = common.now()
            status = None
            ok = False
            try:
                with urlopen(self.probe_request(kind, index), timeout=self.probe_timeout) as response:
                    status = response.status
                    payload = {} if status == 204 else json.load(response)
                    ok = self.probe_ok(kind, status, payload)
            except HTTPError as error:
                status = error.code
                error.close()
            except (URLError, OSError, ValueError, KeyError):
                # 재기동 중 연결 실패와 예상 응답 불일치를 별도 실패 관측으로 남긴다.
                pass
            row = {'kind': kind, 'started': started, 'started_at': started_at, 'at': common.now(), 'status': status, 'ok': ok,
                   'milliseconds': (time.perf_counter() - latency_start) * 1000}
            rows.append(row)
            self.append(self.root / 'probes.jsonl', row)
            if status is not None:
                index += 1
            stop.wait(max(0, self.probe_interval(kind) - (time.monotonic() - started)))

    def measure(self, backlog):
        common.require(not self.invoke('docker', 'ps', '-q'), '다른 컨테이너가 실행 중입니다.')
        self.check_budget()
        common.check_ports([self.profile['ports']['api']])
        (self.root / '.env').write_text(
            f'MEASUREMENT_PROJECT={self.project}\nMEASUREMENT_API_PORT={self.profile["ports"]["api"]}\n'
            f'MEASUREMENT_CONTROL_PORT={self.profile["ports"]["control"]}\n'
            f'DB_PASSWORD={secrets.token_hex(24)}\nINTERNAL_API_TOKEN={self.token}\n', encoding='utf-8')
        self.configure(False)
        self.mutated = True
        self.invoke(*self.compose, 'up', '-d', '--no-build', 'postgres', 'server', maximum=120)
        self.wait(lambda: self.request(self.base, '/actuator/health')['status'] == 'UP')
        for service in ('postgres', 'server'):
            actual = self.invoke('docker', 'inspect', '--format', '{{.Image}}', self.container(service))
            common.require(actual == self.images[service]['id'], '고정 이미지와 실제 이미지가 다릅니다.')
        self.seed(backlog)
        before = self.observe_db()
        common.require(before['remaining'] == backlog and before['recovered'] == 0, '복구 시작 전 후보 수가 다릅니다.')
        self.invoke(*self.compose, 'stop', 'server', maximum=60)
        self.configure(True)
        stop = threading.Event()
        rows = []
        probes = [threading.Thread(target=self.send_probes, args=(kind, stop, rows), daemon=True)
                  for kind in self.probe_kinds]
        for probe in probes:
            probe.start()
        try:
            self.invoke(*self.compose, 'up', '-d', '--no-deps', '--no-build', '--force-recreate', 'server', maximum=120)
            def first_success():
                return next((row for row in rows if row['ok']), None)
            ready = self.wait(first_success, seconds=120)
            snapshots = []
            while time.monotonic() < ready['started'] + self.window:
                self.check_budget()
                snapshot = self.observe_db()
                snapshots.append(snapshot)
                self.append(self.root / 'database.jsonl', snapshot)
                stop.wait(0.8)
            after = self.observe_db()
        finally:
            stop.set()
            for probe in probes:
                probe.join(timeout=7)
            common.require(not any(probe.is_alive() for probe in probes), '정상 요청 프로브가 종료되지 않았습니다.')
        common.require(after['remaining'] == 0 and after['recovered'] == backlog, '관측 창에서 적체를 모두 복구하지 못했습니다.')
        completed = self.verify_recovery(backlog)
        responses = summarize_requests(rows, ready['started'], self.window, self.probe_kinds)
        common.require(all(row['requests'] >= 20 for row in responses.values()), '정상 요청 관측이 부족합니다.')
        result = {'backlog': backlog, 'delay_seconds': self.delay, 'batch': self.batch, 'api_first_success': ready['at'],
                  'requests': responses, 'database_before': before, 'database_after': after,
                  'observed_lock_waiters_max': max((row['lock_waiters'] for row in snapshots), default=0),
                  'first_to_last_recovery_seconds': completed[-1] - completed[0] if completed else None,
                  'api_ready_to_first_recovery_seconds': completed[0] - common.timestamp(ready['at']) if completed else None,
                  'api_ready_to_last_recovery_seconds': completed[-1] - common.timestamp(ready['at']) if completed else None}
        common.write(self.root / 'summary.json', result)
        return result

    def teardown(self, completed):
        if not self.mutated:
            return
        common.command(*self.compose, 'stop', timeout=60)
        for service in ('server', 'postgres'):
            output = common.command(*self.compose, 'logs', '--no-color', service, timeout=45)
            (self.root / f'{service}.log').write_text(output, encoding='utf-8')
        common.archive(self.root)
        verify_archive(self.root)
        if completed:
            common.command(*self.compose, 'down', '--volumes', timeout=120)


def run(args):
    deadline = time.monotonic() + (60 if args.matrix else 30) * 60
    window = MATRIX_WINDOW if args.matrix else WINDOW
    order = case_order(args.matrix)
    root = args.root.resolve()
    storage = common.discover_storage(args.docker_storage_path)
    profile = common.read(common.PROFILE)
    profile['ports'] = {'api': 18157, 'control': 18158}
    common.require(common.capacity_report(root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker와 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    prior = common.read(args.prior_plan)
    common.require(prior['main_sha'] == SOURCE, '기준 이미지의 검증 기록이 일치하지 않습니다.')
    images = {service: prior['images'][service] for service in ('server', 'postgres')}
    root.mkdir(parents=True, exist_ok=False)
    common.write(root / 'plan.json', {'source': SOURCE, 'images': images, 'case_order': order, 'window_seconds': window,
                 'request_interval': REQUEST_INTERVAL, 'registration': args.registration_url, 'started_at': common.now(),
                 'latency_clock': vars(time.get_clock_info('perf_counter')),
                 'tool_commit': common.command('git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD')})
    results = []
    for repeat, cases in enumerate(order, 1):
        for name, backlog, delay, batch in cases:
            directory = root / f'{repeat}-{name}'
            directory.mkdir()
            pilot = RecoveryPilot(directory, storage, profile, deadline, images, delay, batch, window)
            done = False
            try:
                print(f'{directory.name}: 시작', flush=True)
                result = pilot.measure(backlog)
                done = True
            except BaseException:
                (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
                raise
            finally:
                pilot.teardown(done)
            results.append({'case': name, 'repeat': repeat, **result})
            common.write(root / 'results.json', results)
            print(f'{directory.name}: 완료', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--prior-plan', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append', required=True)
    parser.add_argument('--registration-url', required=True)
    parser.add_argument('--matrix', action='store_true', help='만료 후보 1,000개에서 9개 설정을 세 번씩 비교합니다.')
    run(parser.parse_args())
