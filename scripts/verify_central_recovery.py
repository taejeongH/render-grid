"""#113 전용 DB와 실제 서버·Worker·Blender에서 전달 및 장애 복구 경계를 검증한다."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import http.client as http_client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import threading
import time
import uuid

from verify_result_recovery import Verification, REPOSITORY, NO_WINDOW, command, free_port, http


def histogram_counts(output):
    """실제 요청 객체와 JVM이 보존하는 보조 클래스·람다 인스턴스를 구분한다."""
    counts = {name.split()[0]: int(count) for count, name in
              re.findall(r'^\s*\d+:\s+(\d+)\s+\d+\s+([^\n]+)', output, re.M)}
    deferred = 'org.springframework.web.context.request.async.DeferredResult'
    result = {'waiting': counts.get('io.rendergrid.server.domain.task.service.TaskReceiveService$Waiting', 0),
              'deferred': counts.get(deferred, 0),
              'deferredHelpers': sum(value for name, value in counts.items() if name.startswith(deferred + '$'))}
    match = re.search(r'Total\s+(\d+)\s+(\d+)', output)
    if match: result['heapBytes'] = int(match[2])
    return result


def completed_empty_heartbeat(events, worker_id, assigned_at):
    """배정 후 요청한 빈 Heartbeat의 실제 서버 성공 응답까지 관측한 경우만 반환한다."""
    return next((event for event in events if event['workerId'] == worker_id
                 and event.get('availableSlots') == 1 and event.get('activeAttemptCount') == 0
                 and event.get('status') == 200 and event.get('responseReceivedAt')
                 and datetime.fromisoformat(event['at']) > assigned_at), None)


class Barrier:
    """요청 또는 응답을 한 번 보류한다. 비밀값을 이벤트 파일에 기록하지 않는다."""
    def __init__(self, suffix, phase='before'):
        self.suffix, self.phase = suffix, phase
        self.seen, self.release = threading.Event(), threading.Event()
        self.drop = False


class Gateway:
    def __init__(self, owner):
        self.owner, self.rules, self.events = owner, [], []
        self.rule_lock = threading.Lock()
        self.blocked = set()
        self.blocked_paths = set()
        self.credentials, self.deliveries = {}, {}
        self.owners = {}
        self.waiting_ids = {}
        self.corrupt_archive = False
        gateway = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'
            def log_message(self, *args): pass
            def handle_request(self):
                body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                path = self.path
                worker = int(self.headers.get('X-Worker-Id', 0))
                match = re.search(r'/workers/(\d+)/heartbeat', path)
                if match: worker = int(match[1])
                if path.endswith('/tasks/claim'): worker = int(json.loads(body)['workerId'])
                attempt_match = re.search(r'/attempts/(\d+)/', path)
                if not worker and attempt_match: worker = gateway.owners.get(int(attempt_match[1]), 0)
                if path.endswith('/receive') and self.command == 'POST':
                    gateway.waiting_ids[worker] = json.loads(body)['requestId']
                event = {'path': path, 'workerId': worker, 'at': datetime.now(timezone.utc).isoformat()}
                if match:
                    heartbeat = json.loads(body)
                    event['availableSlots'] = heartbeat['availableSlots']
                    event['activeAttemptCount'] = len(heartbeat['activeAttemptIds'])
                gateway.events.append(event)
                if worker in gateway.blocked or any(worker == target and path.endswith(suffix) for target, suffix in gateway.blocked_paths):
                    self.close_connection = True
                    return
                rule = gateway.select_rule(path)
                if rule and rule.phase == 'before':
                    if not rule.release.wait(90) or rule.drop:
                        self.close_connection = True
                        return
                upstream = http_client.HTTPConnection('127.0.0.1', owner.server_port, timeout=40)
                try:
                    upstream.request(self.command, path, body, dict(self.headers))
                    response = upstream.getresponse()
                    payload = response.read()
                    event['responseReceivedAt'] = datetime.now(timezone.utc).isoformat()
                    event['status'] = response.status
                    if (path.endswith('/receive') or path.endswith('/tasks/claim')) and response.status == 200:
                        delivery = json.loads(payload)
                        gateway.deliveries[delivery['attemptId']] = delivery
                        gateway.owners[delivery['attemptId']] = worker
                        event['attemptId'] = delivery['attemptId']
                    if path.endswith('/received'):
                        attempt = int(path.split('/')[-2])
                        gateway.credentials.setdefault(attempt, self.headers.get('X-Recovery-Secret'))
                    delivered = not (path.endswith('/receive') or path.endswith('/tasks/claim')) or response.status == 200
                    if rule and rule.phase == 'after' and delivered and gateway.consume_after(rule):
                        if not rule.release.wait(90) or rule.drop:
                            self.close_connection = True
                            return
                    if gateway.corrupt_archive and path.endswith('/archive'):
                        payload = b'invalid-test-zip'
                    self.send_response(response.status)
                    for key, value in response.getheaders():
                        if key.lower() not in ('connection', 'transfer-encoding', 'content-length'):
                            self.send_header(key, value)
                    self.send_header('Content-Length', str(len(payload)))
                    self.send_header('Connection', 'close')
                    self.end_headers()
                    self.wfile.write(payload)
                except (OSError, http_client.HTTPException) as failure:
                    event['transportError'] = type(failure).__name__
                finally:
                    upstream.close()
                    self.close_connection = True
            do_POST = do_GET = do_PUT = do_DELETE = handle_request

        self.server = ThreadingHTTPServer(('127.0.0.1', owner.gateway_port), Handler)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def barrier(self, suffix, phase='before'):
        rule = Barrier(suffix, phase)
        with self.rule_lock: self.rules.append(rule)
        return rule

    def select_rule(self, path):
        """before는 선택과 소비를 함께 확정한다. after는 응답이 적격인지 확인할 때까지 소비하지 않는다."""
        with self.rule_lock:
            rule = next((r for r in self.rules if not r.seen.is_set() and path.endswith(r.suffix)), None)
            if rule and rule.phase == 'before': rule.seen.set()
            return rule

    def consume_after(self, rule):
        """같은 after 후보를 참조한 동시 요청 중 하나만 보류한다. 다른 요청은 그대로 통과한다."""
        with self.rule_lock:
            if rule.seen.is_set(): return False
            rule.seen.set()
            return True

    def close(self):
        with self.rule_lock: rules = list(self.rules)
        for rule in rules:
            rule.drop = True
            rule.release.set()
        self.server.shutdown()
        self.server.server_close()


class CentralVerification(Verification):
    def __init__(self, args):
        self.root = args.root.resolve()
        self.root.mkdir(parents=True, exist_ok=False)
        self.storage = (args.storage_root or self.root).resolve()
        assert command('docker', 'inspect', '--format', '{{index .Config.Labels "io.rendergrid.issue"}}', args.container) == '113'
        self.context = dict(container=args.container, username='rendergrid', db='rendergrid', port=args.db_port,
                            password='rendergrid_issue113_test', java=args.java, blender=args.blender)
        self.started, self.events = time.monotonic(), []
        self.processes, self.handles, self.generations = {}, [], {}
        self.server_port, self.gateway_port = free_port(), free_port()
        self.base = f'http://127.0.0.1:{self.server_port}'
        self.token = secrets.token_urlsafe(32)
        self.auth = {'Authorization': 'Bearer ' + self.token}
        self.summary = {'scope': 'actual-process-network-correctness', 'jobs': [], 'passed': [], 'cases': []}
        self.gateway = Gateway(self)
        self.mode = 'CENTRAL_LONG_POLL'
        self.launches, self.launch_lock, self.monitor_stop = {}, threading.Lock(), threading.Event()
        self.summary['verificationToolSha256'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        shutil.copyfile(__file__, self.root / 'verification-tool.py')
        threading.Thread(target=self.monitor, daemon=True).start()
        for module, artifact in [('server', next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))),
                                 ('worker', next((REPOSITORY / 'worker/build/install/worker/lib').glob('worker-*.jar')))]:
            self.summary[module + 'JarSha256'] = hashlib.sha256(artifact.read_bytes()).hexdigest()

    def guard(self):
        if time.monotonic() - self.started > 2400: raise RuntimeError('검증 실행이 40분을 초과했습니다.')

    def monitor(self):
        """실제 저널의 PID를 관측한다. 짧은 PID 기록 누락 구간까지 증명하는 커널 추적은 아니다."""
        while not self.monitor_stop.wait(.2):
            for path in self.root.glob('*/result-recovery/*/submission.json'):
                try: entry = json.loads(path.read_text(encoding='utf-8'))
                except FileNotFoundError: continue
                if entry.get('phase') == 'RENDERING' and entry.get('processId'):
                    with self.launch_lock:
                        self.launches.setdefault(entry['task']['attemptId'], set()).add(entry['processId'])

    def start_server(self, mode=None):
        if mode: self.mode = mode
        env = {'SERVER_BIND_ADDRESS': '127.0.0.1', 'SERVER_PORT': str(self.server_port),
               'DB_URL': f'jdbc:postgresql://127.0.0.1:{self.context["port"]}/rendergrid',
               'DB_USERNAME': 'rendergrid', 'DB_PASSWORD': self.context['password'], 'INTERNAL_API_TOKEN': self.token,
               'BLENDER_EXECUTABLE': self.context['blender'], 'PROJECTS_DIRECTORY': str(self.storage / 'projects'),
               'OUTPUTS_DIRECTORY': str(self.storage / 'outputs'), 'ANALYSIS_DIRECTORY': str(self.storage / 'analysis'),
               'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE': self.mode,
               'RENDERGRID_WORKER_TEST_LONG_POLL_ENABLED': 'true' if self.mode == 'CENTRAL_LONG_POLL' else 'false',
               'WORKER_LEASE_DURATION': '60s', 'WORKER_OFFLINE_THRESHOLD': '60s', 'WORKER_DETECTION_DELAY': '5s'}
        self.spawn('server', [self.context['java'], '-Dfile.encoding=UTF-8', '-jar',
                             str(next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar')))], env)
        def ready():
            try: return http(self.base, '/actuator/health', expected=None).get('status') == 'UP'
            except (OSError, ValueError): return False
        self.wait(ready, 60)
        self.record('server_ready', mode=self.mode)

    def start_worker(self, name, extra_env=None):
        env = {'SERVER_URL': f'http://127.0.0.1:{self.gateway_port}', 'INTERNAL_API_TOKEN': self.token,
               'WORKER_NAME': 'issue113-' + name, 'WORKER_WORK_DIRECTORY': str(self.root / name),
               'BLENDER_EXECUTABLE': self.context['blender'], 'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10',
               'WORKER_CLAIM_INTERVAL_MILLIS': '2000', 'WORKER_ASSIGNMENT_MODE': self.mode}
        env.update(extra_env or {})
        self.spawn(name, [self.context['java'], '-Dfile.encoding=UTF-8', '-cp',
                          str(REPOSITORY / 'worker/build/install/worker/lib/*'), 'io.rendergrid.worker.WorkerApplication'], env)

    def idle(self, name):
        return self.wait(lambda: next((w for w in self.api('/workers') if w['name'] == 'issue113-' + name
                                       and w['availableSlots'] == 1 and not w['activeTasks']), None))

    def seen(self, rule):
        assert rule.seen.wait(40), f'장애 경계 미도달: {rule.phase} {rule.suffix}'

    def quiesce(self, name):
        """사례 종료 후에만 남은 수신을 정리한다. 강제 종료 장애 주입 자체에는 사용하지 않는다."""
        self.stop(name)
        for worker in self.api('/workers'):
            request = self.gateway.waiting_ids.get(worker['id'])
            if worker['name'] == 'issue113-' + name and request:
                self.api('/internal/tasks/receive/' + request, method='DELETE', expected=204,
                         headers={**self.auth, 'X-Worker-Id': str(worker['id'])})

    def lock_job(self, job):
        tag = 'rg113_' + uuid.uuid4().hex
        sql = f"SET application_name='{tag}'; BEGIN; SELECT id FROM job WHERE id={job} FOR UPDATE; SELECT pg_sleep(120);"
        output = open(self.root / (tag + '.log'), 'wb')
        self.handles.append(output)
        process = subprocess.Popen(['docker', 'exec', self.context['container'], 'psql', '-XqAt', '-U', 'rendergrid',
                                    '-d', 'rendergrid', '-c', sql], stdout=output, stderr=subprocess.STDOUT, creationflags=NO_WINDOW)
        pid = self.wait(lambda: next((r['pid'] for r in self.rows(f"SELECT pid FROM pg_stat_activity WHERE application_name='{tag}' AND wait_event='PgSleep'")), None))
        return pid, process

    def unlock(self, lock):
        self.sql(f'SELECT pg_terminate_backend({int(lock[0])});')
        lock[1].wait(10)

    def lock_wait(self):
        self.wait(lambda: self.rows("SELECT pid FROM pg_stat_activity WHERE wait_event_type='Lock' AND application_name<>'psql'"))

    def snapshot(self, name, job=None):
        where = '' if job is None else f'WHERE t.job_id={int(job)}'
        state = {'attempts': self.rows(f'''SELECT a.id,a.worker_id,a.status,a.delivery_mode,a.received_at,a.started_at,
            a.finished_at,a.lease_expires_at,a.execution_round,a.execution_stopped_at,a.stop_requested_at,a.stop_confirmed_at,
            a.recovery_secret_hash IS NOT NULL AS credential_bound,t.id AS task_id,t.current_attempt_id,
            t.execution_round AS task_round,t.status AS task_status,t.retry_count,t.retry_available_at
            FROM task_attempt a JOIN task t ON t.id=a.task_id {where} ORDER BY a.id'''),
            'workers': self.rows('SELECT id,status,available_slots FROM worker ORDER BY id')}
        self.save(name + '.json', state)
        return state

    def invariants(self):
        checks = {
            'duplicate_current_worker': "SELECT a.worker_id FROM task_attempt a JOIN task t ON t.current_attempt_id=a.id WHERE a.status IN ('ASSIGNED','RUNNING') AND a.lease_expires_at>clock_timestamp() GROUP BY a.worker_id HAVING count(*)>1",
            'completed_without_output': "SELECT t.id FROM task t LEFT JOIN render_output o ON o.task_id=t.id WHERE t.status='COMPLETED' AND o.id IS NULL",
            'wrong_current_task': 'SELECT t.id FROM task t JOIN task_attempt a ON a.id=t.current_attempt_id WHERE a.task_id<>t.id',
            'partial_binding': "SELECT id FROM task_attempt WHERE delivery_mode='CENTRAL_LONG_POLL' AND ((received_at IS NULL)<>(recovery_secret_hash IS NULL))",
            'started_without_receipt': "SELECT id FROM task_attempt WHERE delivery_mode='CENTRAL_LONG_POLL' AND started_at IS NOT NULL AND received_at IS NULL"}
        for name, query in checks.items(): assert not self.rows(query), name
        with self.launch_lock:
            assert all(len(pids) <= 1 for pids in self.launches.values()), '같은 Attempt의 여러 Blender PID 관측'

    def passed(self, name, job=None, **facts):
        self.invariants()
        self.snapshot(name + '-after', job)
        self.summary['cases'].append(dict(name=name, jobId=job, **facts))
        self.summary['passed'].append(name)
        self.save('runtime-summary.json', self.summary)
        self.record('scenario_passed', scenario=name, job=job)

    def server_boundaries(self):
        for boundary in ('assignment-before', 'assignment-after', 'received-before', 'received-after'):
            job = self.job(boundary)
            lock = None
            rule = self.gateway.barrier('/receive', 'after')
            if boundary == 'assignment-before': lock = self.lock_job(job)
            self.start_worker('boundary')
            if boundary == 'assignment-before':
                self.lock_wait()
                assert not self.attempts(job)
            else:
                self.seen(rule)
                attempt = self.attempts(job)[0]
                if boundary.startswith('received'):
                    confirmation = self.gateway.barrier('/received', 'after' if boundary.endswith('after') else 'before')
                    rule.release.set()
                    self.seen(confirmation)
                    if boundary == 'received-before':
                        lock = self.lock_job(job)
                        confirmation.release.set()
                        self.lock_wait()
                self.snapshot(boundary + '-fault', job)
                row = self.rows(f'SELECT received_at FROM task_attempt WHERE id={attempt["id"]}')[0]
                assert bool(row['received_at']) == (boundary == 'received-after')
            self.stop('server')
            if lock: self.unlock(lock)
            self.snapshot(boundary + '-server-down', job)
            if boundary != 'assignment-before':
                assert self.attempts(job)[0]['lease_expires_at'] == attempt['lease_expires_at']
            self.start_server()
            if boundary == 'assignment-before': rule.release.set()
            for barrier in self.gateway.rules:
                if barrier.seen.is_set() and not barrier.release.is_set():
                    barrier.drop = True
                    barrier.release.set()
            self.completed(job)
            assert len(self.attempts(job)) == 1
            self.passed(boundary, job, sameAttempt=True)
            self.quiesce('boundary')

    def worker_boundaries(self):
        pending = []
        for stage, suffix, phase in [('before-local', '/receive', 'after'), ('after-local', '/received', 'before'),
                                     ('after-ack', '/start', 'before'), ('rendering', None, None)]:
            job = self.job('worker-' + stage, 'slow.blend' if stage == 'rendering' else 'fast.blend')
            rule = self.gateway.barrier(suffix, phase) if suffix else None
            name = 'crash-' + stage
            self.start_worker(name)
            if rule: self.seen(rule)
            else: _, entry = self.rendering(name, job)
            self.snapshot('worker-' + stage + '-fault', job)
            old = self.attempts(job)[0]
            self.stop(name)
            if rule:
                rule.drop = True
                rule.release.set()
            pending.append((name, job, old, stage))
        for name, job, old, stage in pending:
            self.start_worker(name)
            self.wait(lambda: any(w['name'] == 'issue113-' + name and w['id'] != old['worker_id'] for w in self.api('/workers')))
            if stage in ('after-local', 'after-ack'):
                self.wait(lambda: self.journal(name, 'ABANDONED_BEFORE_LAUNCH'))
            if stage == 'rendering': self.wait(lambda: self.attempts(job)[0]['execution_stopped_at'])
        quick = self.job('new-id-does-not-inherit')
        self.completed(quick)
        self.passed('new-id-does-not-inherit', quick)
        for name, job, old, stage in pending:
            self.completed(job)
            attempts = self.attempts(job)
            assert len(attempts) == 2 and attempts[0]['id'] == old['id'] and attempts[0]['status'] == 'EXPIRED'
            assert attempts[1]['worker_id'] != old['worker_id']
            assert datetime.fromisoformat(attempts[1]['assigned_at']) >= datetime.fromisoformat(old['lease_expires_at'])
            self.passed('worker-' + stage, job, naturalLeaseExpiry=True)
        for name, *_ in pending: self.quiesce(name)

    def operations(self):
        job = self.job('cancel-before-assignment')
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.start_worker('operations')
        self.idle('operations')
        assert self.api(f'/jobs/{job}')['status'] == 'CANCELLED' and not self.attempts(job)
        self.passed('cancel-before-assignment', job)
        rule = self.gateway.barrier('/received', 'before')
        job = self.job('cancel-after-assignment')
        self.seen(rule)
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        rule.release.set()
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'CANCELLED', 90)
        assert self.attempts(job)[0]['started_at'] is None
        self.passed('cancel-after-assignment', job)
        self.gateway.corrupt_archive = True
        job = self.job('manual-retry-race')
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'FAILED')
        old = self.attempts(job)[0]
        self.gateway.corrupt_archive = False
        with ThreadPoolExecutor(2) as pool:
            outcomes = list(pool.map(lambda _: self.api(f'/jobs/{job}/retry', b'', expected=None), range(2)))
        assert sum(isinstance(x, dict) and x.get('code') == 'JOB_RETRY_NOT_ALLOWED' for x in outcomes) == 1
        self.completed(job)
        assert len(self.attempts(job)) == 2 and self.attempts(job)[1]['execution_round'] == 2
        self.api(f'/internal/attempts/{old["id"]}/start', b'', expected=409,
                 headers={**self.auth, 'X-Worker-Id': str(old['worker_id'])})
        self.passed('manual-retry-race', job, oldStartRejected=True)
        self.quiesce('operations')

    def pressure(self):
        name = 'crash-after-local'
        before = list((self.root / name / 'result-recovery').glob('*/submission.json'))
        assert before
        retained = sum(p.stat().st_size for p in (self.root / name).rglob('*') if p.is_file())
        self.start_worker(name, {'WORKER_RESULT_PRESSURE_BYTES': '1'})
        self.wait(lambda: any(w['name'] == 'issue113-' + name and w['availableSlots'] == 0
                             and not w['activeTasks'] and w['status'] != 'OFFLINE' for w in self.api('/workers')))
        job = self.job('retention-pressure')
        time.sleep(3)
        assert not self.attempts(job) and all(p.exists() for p in before)
        self.stop(name)
        self.start_worker(name)
        self.completed(job)
        assert all(p.exists() for p in before)
        self.passed('retention-pressure', job, retainedRecords=len(before), retainedBytes=retained,
                    testOnlyPressureBytes=1, preserved=True)
        self.quiesce(name)

    def network(self):
        self.start_worker('network')
        self.idle('network')
        rule = self.gateway.barrier('/received', 'after')
        job = self.job('received-response-loss')
        self.seen(rule)
        row = self.snapshot('received-response-loss-fault', job)['attempts'][0]
        assert row['received_at'] and row['started_at'] is None
        rule.drop = True
        rule.release.set()
        self.completed(job)
        assert len(self.attempts(job)) == 1
        attempt_id = row['id']
        assert sum(e['path'] == f'/api/v1/internal/attempts/{attempt_id}/start' for e in self.gateway.events) == 1
        self.passed('received-response-loss', job, sameAttempt=True)

        stopped = self.gateway.barrier('/candidate/stopped')
        job = self.job('network-lease-late-result', 'slow.blend')
        self.seen(stopped)
        original = self.attempts(job)[0]
        self.gateway.blocked.add(original['worker_id'])
        stopped.drop = True
        stopped.release.set()
        self.wait(lambda: self.attempts(job)[0]['status'] == 'EXPIRED', 100)
        expired = self.snapshot('network-expired', job)['attempts'][0]
        assert expired['retry_count'] == 1 and expired['retry_available_at']
        replacement_stopped = self.gateway.barrier('/candidate/stopped')
        self.start_worker('replacement')
        self.seen(replacement_stopped)
        current = self.attempts(job)[-1]
        assert current['id'] != original['id'] and current['started_at']
        # 최초 보류가 timeout돼도 후속 종료 보고가 먼저 통과하지 않게 한다.
        self.gateway.blocked_paths.add((current['worker_id'], '/candidate/stopped'))
        self.api(f'/internal/attempts/{original["id"]}/start', b'', expected=409,
                 headers={**self.auth, 'X-Worker-Id': str(original['worker_id'])})
        cancellation = self.gateway.barrier('/cancelled')
        self.gateway.blocked.remove(original['worker_id'])
        self.completed(job)
        self.seen(cancellation)
        rows = self.snapshot('late-result-before-stop-confirmation', job)['attempts']
        target = next(a for a in rows if a['id'] == current['id'])
        assert target['stop_requested_at'] and target['stop_confirmed_at'] is None
        assert self.api(f'/workers/{current["worker_id"]}')['availableSlots'] == 0
        cancellation.release.set()
        replacement_stopped.drop = True
        replacement_stopped.release.set()
        self.gateway.blocked_paths.remove((current['worker_id'], '/candidate/stopped'))
        self.wait(lambda: self.attempts(job)[-1]['stop_confirmed_at'])
        output = self.rows(f'SELECT o.attempt_id FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job}')
        assert output[0]['attempt_id'] == original['id']
        self.passed('network-lease-late-result', job, naturalLeaseExpiry=True, adoptedOriginalResult=True,
                    staleStartRejected=True, slotProtectedUntilConfirmed=True)
        self.quiesce('network')
        self.quiesce('replacement')

    def transition(self):
        self.stop('server')
        self.start_server('PULL')
        rule = self.gateway.barrier('/candidate/stopped')
        self.start_worker('legacy')
        job = self.job('pull-to-central')
        self.seen(rule)
        old = self.snapshot('pull-before-transition', job)['attempts'][0]
        assert old['delivery_mode'] == 'PULL' and old['credential_bound'] and old['received_at'] is None
        self.gateway.blocked_paths.add((old['worker_id'], '/candidate/stopped'))
        self.stop('server')
        self.start_server('CENTRAL_LONG_POLL')
        self.api('/internal/tasks/claim', {'workerId': old['worker_id']}, expected=409, headers=self.auth)
        self.api(f'/internal/attempts/{old["id"]}/start', b'', expected=204,
                 headers={**self.auth, 'X-Worker-Id': str(old['worker_id'])})
        self.gateway.blocked_paths.remove((old['worker_id'], '/candidate/stopped'))
        rule.release.set()
        self.completed(job)
        assert len(self.attempts(job)) == 1
        self.passed('pull-to-central', job, originalPullStartPreserved=True)
        self.stop('legacy')

        self.start_worker('rollback')
        rule = self.gateway.barrier('/receive', 'after')
        job = self.job('central-to-pull')
        self.seen(rule)
        row = self.snapshot('central-before-rollback', job)['attempts'][0]
        self.api(f'/internal/attempts/{row["id"]}/start', b'', expected=409,
                 headers={**self.auth, 'X-Worker-Id': str(row['worker_id'])})
        self.stop('server')
        self.start_server('PULL')
        rule.drop = True
        rule.release.set()
        self.completed(job)
        assert len(self.attempts(job)) == 1
        after = self.snapshot('central-after-rollback', job)['attempts'][0]
        assert after['delivery_mode'] == 'CENTRAL_LONG_POLL' and after['received_at'] and after['credential_bound']
        self.passed('central-to-pull', job, receiptRequired=True, existingDeliveryRecovered=True)
        self.stop('rollback')
        self.start_worker('pull-new')
        next_job = self.job('rollback-new-pull')
        self.completed(next_job)
        assert self.snapshot('rollback-new-pull-check', next_job)['attempts'][0]['delivery_mode'] == 'PULL'
        self.passed('rollback-new-pull', next_job)
        self.stop('pull-new')
        self.stop('server')
        self.start_server('CENTRAL_LONG_POLL')

    def connections(self):
        java = Path(shutil.which(self.context['java']) or self.context['java'])
        jcmd = java.with_name('jcmd.exe' if os.name == 'nt' else 'jcmd')
        def histogram():
            output = command(str(jcmd), str(self.processes['server'].pid), 'GC.class_histogram', timeout=30)
            return histogram_counts(output)
        def sockets():
            pid = self.processes['server'].pid
            output = command('powershell', '-NoProfile', '-Command',
                             f"Get-NetTCPConnection -OwningProcess {pid} -ErrorAction Stop | Group-Object State | ForEach-Object {{ @{{state=$_.Name; count=$_.Count}} }} | ConvertTo-Json -Compress")
            rows = json.loads(output)
            return {row['state']: row['count'] for row in (rows if isinstance(rows, list) else [rows])}
        worker = self.api('/internal/workers/register', {'name': 'issue113-connection', 'cpuCores': 1}, expected=201, headers=self.auth)['workerId']
        self.api(f'/internal/workers/{worker}/heartbeat', dict(availableSlots=1, activeAttemptIds=[]), headers=self.auth)
        headers = {**self.auth, 'X-Worker-Id': str(worker)}
        before = histogram()
        sockets_before = sockets()
        with ThreadPoolExecutor(1) as pool:
            for _ in range(100):
                request = str(uuid.uuid4())
                future = pool.submit(self.api, '/internal/tasks/receive', {'requestId': request}, headers=headers, expected=204)
                deadline = time.monotonic() + 3
                while not future.done() and time.monotonic() < deadline:
                    self.api('/internal/tasks/receive/' + request, method='DELETE', expected=204, headers=headers)
                    time.sleep(.02)
                future.result(5)
        # 실제 30초 timeout도 여러 Worker에서 동시에 검증한다. 반복 100회는 명시적 해제 경로다.
        with ThreadPoolExecutor(3) as pool:
            def timeout_once(index):
                worker = self.api('/internal/workers/register', {'name': 'issue113-timeout-' + str(index), 'cpuCores': 1}, expected=201, headers=self.auth)['workerId']
                self.api(f'/internal/workers/{worker}/heartbeat', dict(availableSlots=1, activeAttemptIds=[]), headers=self.auth)
                connection = http_client.HTTPConnection('127.0.0.1', self.server_port, timeout=35)
                try:
                    connection.request('POST', '/api/v1/internal/tasks/receive', json.dumps({'requestId': str(uuid.uuid4())}),
                                       {**self.auth, 'X-Worker-Id': str(worker), 'Content-Type': 'application/json'})
                    response = connection.getresponse()
                    assert response.status == 204
                    response.read()
                finally: connection.close()
            list(pool.map(timeout_once, range(3)))
        after = histogram()
        time.sleep(.5)
        sockets_after = sockets()
        self.save('connection-observation.json', dict(before=before, after=after, socketsBefore=sockets_before, socketsAfter=sockets_after))
        assert after['waiting'] == 0 and after['deferred'] <= before['deferred']
        assert sockets_after.get('CloseWait', 0) == 0
        self.passed('connection-lifecycle', cycles=100, actualTimeouts=3, timeoutSeconds=30, before=before, after=after,
                    socketsBefore=sockets_before, socketsAfter=sockets_after)

    def worker_connections(self):
        """실제 Worker 수신 클라이언트도 여러 연결 실패 뒤 같은 프로세스로 복귀하는지 확인한다."""
        rules = [self.gateway.barrier('/receive') for _ in range(6)]
        for rule in rules:
            rule.drop = True
            rule.release.set()
        self.start_worker('reconnect')
        worker = self.idle('reconnect')
        java = Path(shutil.which(self.context['java']) or self.context['java'])
        jcmd = java.with_name('jcmd.exe')
        pid = self.processes['reconnect'].pid
        def selectors():
            output = command(str(jcmd), str(pid), 'Thread.print', timeout=30)
            return len(re.findall(r'"HttpClient-\d+-SelectorManager"', output))
        before = selectors()
        for rule in rules: self.seen(rule)
        self.wait(lambda: sum(e['path'].endswith('/receive') and e['workerId'] == worker['id'] for e in self.gateway.events) >= 7, 90)
        after = selectors()
        assert after <= before + 1
        assert self.processes['reconnect'].poll() is None
        self.quiesce('reconnect')
        self.passed('worker-reconnections', workerId=worker['id'], connectionFailures=6,
                    selectorThreadsBefore=before, selectorThreadsAfter=after, sameProcess=True)

    def mixed_cancel(self):
        self.start_worker('mixed')
        job = self.job('completed-frame-preserved', 'slow.blend', end=2)
        self.wait(lambda: self.rows(f"SELECT id FROM task WHERE job_id={job} AND frame_number=1 AND status='COMPLETED'"))
        output_before = self.rows(f'SELECT o.id,o.attempt_id,o.storage_path,o.file_size FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job}')
        assert len(output_before) == 1
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'CANCELLED', 90)
        output_after = self.rows(f'SELECT o.id,o.attempt_id,o.storage_path,o.file_size FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job}')
        assert output_before == output_after
        for output in output_after:
            path = self.storage / 'outputs' / output['storage_path']
            assert path.is_file() and path.stat().st_size == output['file_size']
        self.passed('completed-frame-preserved', job, originalOutputPreserved=True)
        self.quiesce('mixed')

    def stale_round(self):
        for file in (self.storage / 'operations' / 'result-recovery').glob('*/submission.json'):
            entry = json.loads(file.read_text(encoding='utf-8'))
            task = entry['task']
            rows = self.rows(f'SELECT execution_round FROM task WHERE id={int(task["taskId"])}')
            if rows and rows[0]['execution_round'] > task['executionRound']: break
        else: raise AssertionError('실제 수동 재실행 전 회차의 보관 기록을 찾지 못했습니다.')
        output_before = self.rows(f'SELECT id,attempt_id,file_size FROM render_output WHERE task_id={int(task["taskId"])}')
        body = dict(inputFingerprint=task['inputFingerprint'], executionRound=task['executionRound'],
                    fileFormat='PNG', fileSize=1, sha256='0' * 64)
        for action in ('check', 'adopt'):
            result = self.api(f'/internal/attempts/{task["attemptId"]}/candidate/{action}', body,
                              headers={**self.auth, 'X-Recovery-Secret': task['recoverySecret']})
            assert result['status'] == 'ROUND_CHANGED'
        assert output_before == self.rows(f'SELECT id,attempt_id,file_size FROM render_output WHERE task_id={int(task["taskId"])}')
        self.passed('stale-round-result', sourceAttemptId=task['attemptId'], resultDisposition='ROUND_CHANGED',
                    metadataOnly=True, currentOutputPreserved=True)

    def empty_heartbeat(self):
        rule = self.gateway.barrier('/receive', 'after')
        self.start_worker('empty-heartbeat')
        job = self.job('unreceived-empty-heartbeat')
        self.seen(rule)
        assigned = self.attempts(job)[0]
        assigned_at = datetime.fromisoformat(assigned['assigned_at'])
        heartbeat = self.wait(lambda: completed_empty_heartbeat(self.gateway.events, assigned['worker_id'], assigned_at), 20)
        self.snapshot('unreceived-empty-heartbeat-fault', job)
        assert self.api(f'/workers/{assigned["worker_id"]}')['availableSlots'] == 0
        assert len(self.attempts(job)) == 1 and self.attempts(job)[0]['lease_expires_at'] == assigned['lease_expires_at']
        rule.release.set()
        self.completed(job)
        assert len(self.attempts(job)) == 1
        self.passed('unreceived-empty-heartbeat', job, reportedSlots=1, reportedActiveAttempts=0,
                    serverSlots=0, leaseNotExtended=True, sameAttempt=True,
                    heartbeatHttpStatus=heartbeat['status'], heartbeatRequestAt=heartbeat['at'],
                    heartbeatResponseReceivedAt=heartbeat['responseReceivedAt'])
        self.quiesce('empty-heartbeat')

    def run(self, cases, allow_existing=False, cancel_pending=False):
        self.start_server()
        assert allow_existing or self.sql('SELECT count(*) FROM job;') == '0', '전용 DB도 기존 Job이 있으면 중단합니다.'
        if cancel_pending:
            assert allow_existing
            pending = self.rows("SELECT id FROM job WHERE status='PENDING'")
            for row in pending:
                self.api(f'/jobs/{row["id"]}/cancel', b'', expected=202)
                self.record('setup_cancelled_pending_job', job=row['id'])
        self.project()
        for case in cases:
            getattr(self, case)()
        self.summary['durationSeconds'] = time.monotonic() - self.started
        self.save('runtime-summary.json', self.summary)

    def close(self):
        self.monitor_stop.set()
        with self.launch_lock:
            self.save('observed-blender-pids.json', {str(k): sorted(v) for k, v in self.launches.items()})
        super().close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', required=True, type=Path)
    parser.add_argument('--storage-root', type=Path, help='후속 실행에서는 원래 서버의 프로젝트·결과 저장 위치를 유지한다.')
    parser.add_argument('--java', default='java')
    parser.add_argument('--blender', required=True)
    parser.add_argument('--container', default='rendergrid-issue-113-postgres')
    parser.add_argument('--db-port', type=int, default=15443)
    parser.add_argument('--cases', nargs='+', choices=['server_boundaries', 'worker_boundaries', 'operations', 'pressure', 'network', 'transition', 'connections', 'worker_connections', 'mixed_cancel', 'stale_round', 'empty_heartbeat'],
                        default=['server_boundaries', 'worker_boundaries', 'operations', 'pressure', 'network', 'transition', 'connections', 'worker_connections', 'mixed_cancel'])
    parser.add_argument('--allow-existing', action='store_true', help='같은 이슈 전용 DB의 앞선 검증 결과를 보존하며 후속 사례를 실행한다.')
    parser.add_argument('--cancel-pending', action='store_true', help='도구 점검 중 남은 전용 DB의 미배정 Job을 실제 취소 API로 정리한다.')
    args = parser.parse_args()
    if args.allow_existing and not args.storage_root: parser.error('--allow-existing에는 --storage-root가 필요합니다.')
    verification = CentralVerification(args)
    try: verification.run(args.cases, args.allow_existing, args.cancel_pending)
    except BaseException as failure:
        verification.summary['failure'] = type(failure).__name__ + ': ' + str(failure)
        verification.save('runtime-summary.json', verification.summary)
        raise
    finally: verification.close()


if __name__ == '__main__': main()
