"""선별한 복구 설정에서 정상 API, Job Lock, 단일 후보 실패를 대조한다."""

import argparse
import json
from pathlib import Path
import statistics
import subprocess
import threading
import time
import traceback
from urllib.error import URLError
from urllib.request import Request, urlopen

import measure_local as common
from measure_recovery57 import RecoveryPilot, SOURCE, summarize_requests


MODES = ('idle', 'separate-job', 'same-job')
CASE_WINDOW = 42
BACKLOG = 300
NORMAL_WORKER = 9001


def choose_settings(results):
    grouped = {}
    for row in results:
        grouped.setdefault((row['delay_seconds'], row['batch']), []).append(row)
    expected = {(delay, batch) for delay in (5, 2, 1) for batch in (100, 200, 300)}
    common.require(set(grouped) == expected and all(
        {row['repeat'] for row in rows} == {1, 2, 3} and len(rows) == 3
        and all(row['backlog'] == 1000 and row['database_after']['remaining'] == 0
                and row['database_after']['recovered'] == 1000 for row in rows)
        for rows in grouped.values()), '확대 측정의 27개 완료 결과가 필요합니다.')
    baseline = (5, 100)
    eligible = [setting for setting, rows in grouped.items() if setting != baseline
                and all(not any(probe['failures'] for probe in row['requests'].values()) for row in rows)]
    ordered = sorted(eligible, key=lambda setting: (
        statistics.median(row['api_ready_to_last_recovery_seconds'] for row in grouped[setting]),
        -setting[0], setting[1]))
    common.require(ordered, '응답 실패 없이 회수한 비교 후보가 없습니다.')
    return [baseline, *ordered[:2]]


class ContentionPilot(RecoveryPilot):
    probe_kinds = ('job', 'job-list', 'heartbeat', 'other-heartbeat', 'claim')
    probe_timeout = 5

    def __init__(self, directory, storage, profile, deadline, images, setting, mode):
        super().__init__(directory, storage, profile, deadline, images, *setting, CASE_WINDOW)
        self.mode = mode
        self.fault_removed = None

    def configure(self, enabled):
        super().configure(enabled)
        override = common.read(self.override)
        override['services']['postgres']['command'] += [
            '-c', 'shared_preload_libraries=pg_stat_statements']
        override['services']['server']['environment']['MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE'] = 'health,metrics'
        common.write(self.override, override)

    def seed(self, backlog):
        super().seed(backlog)
        if self.mode in ('same-job', 'lock'):
            self.sql("""
UPDATE job SET end_frame=31 WHERE id=1;
UPDATE task SET job_id=1, frame_number=id WHERE id BETWEEN 2 AND 31;
DELETE FROM job WHERE id BETWEEN 2 AND 31;
""")
        self.sql("""
CREATE EXTENSION pg_stat_statements;
INSERT INTO job (id, project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at, started_at)
VALUES (9001,1,'measurement.blend','비교용 정상 렌더',1,1,'RUNNING',now(),now()),
       (9002,1,'measurement.blend','기존 완료 결과',1,1,'COMPLETED',now(),now()),
       (9003,1,'measurement.blend','정상 claim 대기열',1,15,'PENDING',now(),NULL);
INSERT INTO worker (id, name, status, available_slots, last_heartbeat_at, created_at)
VALUES (9001,'별도 Job 정상 Worker','BUSY',0,now(),now());
INSERT INTO worker (id, name, status, available_slots, last_heartbeat_at, created_at)
SELECT i,'claim 관측 Worker '||i,'IDLE',1,now(),now() FROM generate_series(10001,10100) AS i;
INSERT INTO task (id, job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
VALUES (9001,9001,1,'RUNNING',1,0,now(),now()),(9002,9002,1,'COMPLETED',1,0,now(),now());
INSERT INTO task (id, job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
SELECT 9100+i,9003,i,'PENDING',1,0,now(),now() FROM generate_series(1,15) AS i;
INSERT INTO task_attempt (id, task_id, worker_id, execution_round, attempt_number, status, lease_expires_at, assigned_at, started_at)
VALUES (9001,9001,9001,1,1,'RUNNING',now()+interval '60 sec',now(),now()),
       (9002,9002,9001,1,1,'COMPLETED',now(),now(),now());
UPDATE task SET current_attempt_id=id WHERE id IN (9001,9002);
INSERT INTO render_output (id,task_id,attempt_id,storage_path,file_format,file_size,created_at)
VALUES (9002,9002,9002,'기존-결과.png','PNG',123,now());
SELECT setval(pg_get_serial_sequence('task_attempt','id'),10000);
""")
        if self.mode in ('lock', 'error'):
            statement = ("RAISE LOG '측정용 첫 후보 대기 시작'; PERFORM pg_sleep(3);" if self.mode == 'lock'
                         else """IF EXISTS (SELECT 1 FROM measurement_fault57_enabled WHERE active) THEN
        RAISE EXCEPTION '측정용 단일 후보 복구 실패';
    END IF;""")
            if self.mode == 'error':
                self.sql('CREATE TABLE measurement_fault57_enabled (active boolean NOT NULL);'
                         'INSERT INTO measurement_fault57_enabled VALUES (true);')
            self.sql(f"""
CREATE FUNCTION measurement_fault57() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    {statement}
    RETURN NEW;
END
$$;
CREATE TRIGGER measurement_fault57 BEFORE UPDATE OF status ON task_attempt
FOR EACH ROW WHEN (OLD.id=2 AND OLD.status='RUNNING' AND NEW.status='EXPIRED')
EXECUTE FUNCTION measurement_fault57();
""")

    def probe_request(self, kind, index):
        if kind == 'job-list':
            return Request(self.base + '/api/v1/jobs?page=0&size=10')
        if kind not in ('claim', 'other-heartbeat'):
            return super().probe_request(kind, index)
        headers = {'Authorization': 'Bearer ' + self.token, 'Content-Type': 'application/json'}
        if kind == 'claim':
            return Request(self.base + '/api/v1/internal/tasks/claim',
                           json.dumps({'workerId': 10001 + index % 100}).encode(), headers)
        return Request(self.base + f'/api/v1/internal/workers/{NORMAL_WORKER}/heartbeat',
                       json.dumps({'availableSlots': 0, 'activeAttemptIds': [NORMAL_WORKER]}).encode(), headers)

    def probe_ok(self, kind, status, payload):
        if kind == 'claim':
            return status == 204 or (status == 200 and isinstance(payload.get('attemptId'), int))
        if kind == 'job-list':
            return status == 200 and isinstance(payload.get('items'), list)
        if kind == 'other-heartbeat':
            return status == 200 and any(row['attemptId'] == NORMAL_WORKER for row in payload['renewedLeases'])
        return super().probe_ok(kind, status, payload)

    def probe_interval(self, kind):
        return 1 if kind == 'claim' else 0.5

    def observe_db(self):
        state = super().observe_db()
        state.update(json.loads(self.sql("""
SELECT json_build_object(
    'blocked_by_lock', (SELECT coalesce(json_agg(json_build_object(
        'pid', pid, 'event', wait_event, 'blockers', pg_blocking_pids(pid))), '[]')
        FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'),
    'scan_selects', (SELECT coalesce(sum(calls),0) FROM pg_stat_statements
        WHERE query ILIKE 'select %' AND query ILIKE '%order by%' AND
        (query ILIKE '%lease_expires_at%current_attempt_id%' OR query ILIKE '%current_attempt_id%lease_expires_at%'
         OR query ILIKE '%coalesce(%last_heartbeat_at%created_at%')));
""")))
        if self.mode == 'error' and self.fault_removed is None and state['remaining'] == 1:
            common.require(state['recovered'] == BACKLOG - 1, '오류 후보 외의 회수가 완료되지 않았습니다.')
            self.sql('UPDATE measurement_fault57_enabled SET active=false;')
            self.fault_removed = common.now()
            common.write(self.root / 'injected-error.json', {'remaining_before_release': 1, 'removed_at': self.fault_removed})
        return state

    def verify_recovery(self, backlog):
        data = json.loads(self.sql("""
SELECT json_build_object(
    'rows',(SELECT coalesce(json_agg(row_to_json(r)),'[]') FROM (
        SELECT a.id,a.status,a.finished_at,t.status AS task_status,t.retry_count,t.current_attempt_id
        FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE a.id BETWEEN 2 AND 1001 ORDER BY a.id) r),
    'active_normal',(SELECT count(*) FROM task_attempt
        WHERE id IN (1,9001) AND status='RUNNING' AND lease_expires_at>now()),
    'duplicates',(SELECT count(*) FROM (SELECT task_id FROM task_attempt WHERE status IN ('ASSIGNED','RUNNING')
        GROUP BY task_id HAVING count(*)>1) r),
    'protected_output',(SELECT count(*) FROM render_output WHERE id=9002 AND task_id=9002 AND attempt_id=9002
        AND storage_path='기존-결과.png' AND file_size=123),
    'assignments',(SELECT count(*) FROM task_attempt WHERE id>10000));
"""))
        common.write(self.root / 'recovery.json', data)
        common.require(len(data['rows']) == backlog and data['active_normal'] == 2 and data['duplicates'] == 0
                       and data['protected_output'] == 1 and data['assignments'] > 0,
                       '정상 실행, 실제 claim 또는 기존 결과 불변식이 맞지 않습니다.')
        common.require(all(row['status'] == 'EXPIRED' and row['finished_at'] and row['retry_count'] == 1
                           and (row['task_status'] == 'PENDING' and row['current_attempt_id'] == row['id']
                                or row['task_status'] == 'RUNNING' and row['current_attempt_id'] > 10000)
                           for row in data['rows']), '회수 또는 재할당 상태가 맞지 않습니다.')
        if self.mode == 'error':
            failed = next(row for row in data['rows'] if row['id'] == 2)
            common.require(self.fault_removed and common.timestamp(failed['finished_at']) >= common.timestamp(self.fault_removed),
                           '실패한 첫 후보가 원인 제거 뒤에 다시 회수되지 않았습니다.')
        return sorted(common.timestamp(row['finished_at']) for row in data['rows'])

    def sample_resources(self, stop):
        while not stop.is_set():
            at = common.now()
            try:
                raw = self.invoke('docker', 'stats', '--no-stream', '--format', '{{json .}}',
                                  f'{self.project}-server-1', f'{self.project}-postgres-1', maximum=8)
                stats = [json.loads(line) for line in raw.splitlines()]
            except (OSError, ValueError, subprocess.SubprocessError) as error:
                # 초기 기동 실패와 계측 누락은 정상 0으로 대체하지 않는다.
                self.append(self.root / 'resources.jsonl', {'at': at, 'error': type(error).__name__})
            else:
                try:
                    with urlopen(self.base + '/actuator/metrics/hikaricp.connections.pending', timeout=1) as reply:
                        pool = json.load(reply)['measurements']
                except (OSError, ValueError, KeyError, URLError) as error:
                    self.append(self.root / 'resources.jsonl', {'at': at, 'stats': stats,
                                                              'pool_error': type(error).__name__})
                else:
                    self.append(self.root / 'resources.jsonl', {'at': at, 'stats': stats, 'pool_pending': pool})
            stop.wait(2)

    def measure(self, backlog):
        stop = threading.Event()
        sampler = threading.Thread(target=self.sample_resources, args=(stop,), daemon=True)
        sampler.start()
        try:
            result = super().measure(backlog)
        finally:
            stop.set()
            sampler.join(timeout=10)
            common.require(not sampler.is_alive(), '자원 계측 스레드가 종료되지 않았습니다.')
        ready = common.timestamp(result['api_first_success'])
        probes = [row for row in common.lines(self.root / 'probes.jsonl')
                  if ready <= common.timestamp(row['started_at']) < ready + self.window]
        for status in (200, 204):
            subset = [row for row in probes if row['kind'] == 'claim' and row['status'] == status]
            result[f'claim_{status}'] = summarize_requests(subset, 0, float('inf'), ('claim',))['claim']
        for kind in ('heartbeat', 'other-heartbeat'):
            times = sorted(common.timestamp(row['at']) for row in probes if row['kind'] == kind and row['ok'])
            result[f'{kind}_max_gap_seconds'] = max((b-a for a, b in zip(times, times[1:])), default=None)
        audit = common.read(self.root / 'recovery.json')
        if audit['rows']:
            stamps = [common.timestamp(row['finished_at']) for row in audit['rows']]
            first, last = min(stamps), max(stamps)
            during = [row for row in probes if common.timestamp(row['started_at']) <= last
                      and common.timestamp(row['at']) >= first]
            result['during_recovery'] = summarize_requests(during, 0, float('inf'), self.probe_kinds)
        db_samples = common.lines(self.root / 'database.jsonl')
        result['scan_selects_observed'] = db_samples[-1]['scan_selects'] - db_samples[0]['scan_selects']
        resources = [row for row in common.lines(self.root / 'resources.jsonl') if ready <= common.timestamp(row['at']) < ready + self.window]
        cpu = {}
        for service in ('server', 'postgres'):
            values = [float(stat['CPUPerc'].rstrip('%')) for row in resources for stat in row.get('stats', [])
                      if stat['Name'] == f'{self.project}-{service}-1']
            cpu[service] = {'samples': len(values), 'median': statistics.median(values) if values else None,
                            'maximum': max(values, default=None)}
        result['cpu_percent'] = cpu
        pool = [item['value'] for row in resources for item in row.get('pool_pending', [])]
        result['pool_pending'] = {'samples': len(pool), 'max': max(pool, default=None)}
        result['fault_removed_at'] = self.fault_removed
        common.write(self.root / 'summary.json', result)
        return result


def run(args):
    settings = choose_settings(common.read(args.matrix_root / 'results.json'))
    plan = common.read(args.matrix_root / 'plan.json')
    common.require(plan['source'] == SOURCE, '고정 이미지의 기준 버전이 다릅니다.')
    profile = common.read(common.PROFILE)
    profile['ports'] = {'api': 18157, 'control': 18158}
    storage = common.discover_storage(args.docker_storage_path)
    common.require(common.capacity_report(args.root, storage, profile['limits']['min_free_bytes'])['ok'],
                   'Docker와 결과 드라이브에 각각 20GiB 여유가 필요합니다.')
    args.root.mkdir(parents=True, exist_ok=False)
    order = [(number, setting, mode) for number, candidates in enumerate((settings, list(reversed(settings))), 1)
             for setting in candidates for mode in (MODES if number == 1 else tuple(reversed(MODES)))]
    order.extend((3, setting, mode) for setting in settings[:2] for mode in ('lock', 'error'))
    common.write(args.root / 'plan.json', {'registration': args.registration_url, 'matrix_root': str(args.matrix_root),
                 'order': order, 'window_seconds': CASE_WINDOW, 'tool_commit': common.command(
                     'git', '-C', str(common.REPOSITORY), 'rev-parse', 'HEAD')})
    deadline = time.monotonic() + 55 * 60
    results = []
    for repeat, setting, mode in order:
        directory = args.root / f'{repeat}-delay-{setting[0]}-batch-{setting[1]}-{mode}'
        directory.mkdir()
        pilot = ContentionPilot(directory, storage, profile, deadline, plan['images'], setting, mode)
        done = False
        try:
            print(f'{directory.name}: 시작', flush=True)
            result = pilot.measure(0 if mode == 'idle' else BACKLOG)
            done = True
        except BaseException:
            (directory / 'error.txt').write_text(traceback.format_exc(), encoding='utf-8')
            raise
        finally:
            pilot.teardown(done)
        results.append({'repeat': repeat, 'mode': mode, **result})
        common.write(args.root / 'results.json', results)
        print(f'{directory.name}: 완료', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--matrix-root', type=Path, required=True)
    parser.add_argument('--docker-storage-path', action='append', required=True)
    parser.add_argument('--registration-url', required=True)
    run(parser.parse_args())
