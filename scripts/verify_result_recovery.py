"""전용 PostgreSQL과 실제 Java/Blender 프로세스로 #93의 작은 정확성 검증을 수행한다."""

from metadata_client import ensure_metadata
import argparse
from datetime import datetime, timezone
import hashlib
import http.client as http_client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
import zipfile


REPOSITORY = Path(__file__).resolve().parents[1]
NO_WINDOW = getattr(subprocess, 'CREATE_NO_WINDOW', 0)


def command(*args, input=None, timeout=30):
    result = subprocess.run(args, input=input, capture_output=True, text=True, encoding='utf-8',
                            errors='replace', timeout=timeout, creationflags=NO_WINDOW)
    if result.returncode:
        raise RuntimeError(f'검증 명령 실패: {args[0]}\n{result.stdout[-1000:]}\n{result.stderr[-1000:]}')
    return result.stdout.strip()


def free_port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def c_free_gib():
    return shutil.disk_usage('C:/').free / 1024 ** 3


def http(base, path, data=None, method=None, expected=200, headers=None):
    headers = dict(headers or {})
    if data is not None and not isinstance(data, bytes):
        headers['Content-Type'] = 'application/json'
        data = json.dumps(data).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(base + path, data, headers, method=method), timeout=10) as response:
            status, payload = response.status, response.read()
    except urllib.error.HTTPError as failure:
        status, payload = failure.code, failure.read()
    if expected is not None and status != expected:
        try:
            decoded = json.loads(payload)
            detail = {key: decoded[key] for key in ('code', 'message', 'status') if key in decoded}
        except (ValueError, TypeError):
            detail = {'responseBytes': len(payload)}
        raise AssertionError(f'{path}: HTTP {status}, 기대 {expected}: {detail}')
    return json.loads(payload) if payload[:1] in (b'{', b'[') else payload


class Gateway:
    """전송만 보류하며 인증 헤더, claim 본문과 복구 자격은 기록하지 않는다."""
    def __init__(self, port, upstream_port, record):
        self.upstream_port = upstream_port
        self.record = record
        self.holds = {}
        self.events = []
        gateway = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                return

            def handle_request(self):
                path = self.path
                size = int(self.headers.get('Content-Length', '0'))
                if size > 8 * 1024 * 1024:
                    self.send_error(413)
                    return
                body = self.rfile.read(size)
                event = {'method': self.command, 'path': path, 'startedAt': datetime.now(timezone.utc).isoformat(),
                         'requestBytes': size}
                if self.command == 'PUT' and path.endswith('/output'):
                    event['requestSha256'] = hashlib.sha256(body).hexdigest()
                gateway.events.append(event)
                hold = next((flag for suffix, flag in list(gateway.holds.items()) if path.endswith(suffix)), None)
                if hold is not None:
                    gateway.record('gateway_held', path=path)
                    if not hold.wait(60):
                        gateway.record('gateway_hold_timeout', path=path)
                        self.send_error(503)
                        return
                connection = http_client.HTTPConnection('127.0.0.1', gateway.upstream_port, timeout=15)
                try:
                    connection.request(self.command, path, body, dict(self.headers))
                    response = connection.getresponse()
                    payload = response.read()
                    event['status'] = response.status
                    event['responseBytes'] = len(payload)
                    self.send_response(response.status)
                    for key, value in response.getheaders():
                        if key.lower() not in ('connection', 'transfer-encoding', 'content-length'):
                            self.send_header(key, value)
                    self.send_header('Content-Length', str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except (ConnectionError, OSError, http_client.HTTPException) as failure:
                    event['transportError'] = type(failure).__name__
                    try:
                        self.send_response(503)
                        self.send_header('Content-Length', '0')
                        self.end_headers()
                    except (ConnectionError, OSError):
                        event['clientDisconnected'] = True
                finally:
                    connection.close()
                    event['finishedAt'] = datetime.now(timezone.utc).isoformat()

            do_GET = do_POST = do_PUT = do_DELETE = handle_request

        self.server = ThreadingHTTPServer(('127.0.0.1', port), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def hold(self, suffix):
        self.holds[suffix] = threading.Event()

    def release(self, suffix):
        flag = self.holds.pop(suffix, None)
        if flag is not None:
            flag.set()

    def close(self):
        for suffix in list(self.holds):
            self.release(suffix)
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(5)


class Verification:
    def __init__(self, root, remaining=False, start_at=0, post_delete_restart=False):
        self.root = root.resolve()
        self.start_at = 2 if remaining or post_delete_restart else start_at
        self.post_delete_restart = post_delete_restart
        self.context = json.loads((self.root / 'context.json').read_text(encoding='utf-8-sig'))
        assert self.context['root'].replace('\\', '/') == str(self.root).replace('\\', '/')
        assert command('docker', 'inspect', '--format', '{{index .Config.Labels "rendergrid.verification"}}',
                       self.context['container']) == 'issue93'
        self.started = time.monotonic()
        self.events = []
        self.summary = {'scope': 'integration-correctness', 'jobs': [], 'passed': [], 'minimumCFreeGiB': c_free_gib()}
        self.summary['verificationToolSha256'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        for module, artifact in (
                ('server', next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))),
                ('worker', next((REPOSITORY / 'worker/build/install/worker/lib').glob('worker-*.jar')))):
            self.summary[module + 'JarSha256'] = hashlib.sha256(artifact.read_bytes()).hexdigest()
        shutil.copyfile(__file__, self.root / 'verification-tool.py')
        self.processes = {}
        self.handles = []
        self.generations = {}
        self.server_port = free_port()
        self.gateway_port = free_port()
        self.base = f'http://127.0.0.1:{self.server_port}'
        self.token = secrets.token_urlsafe(32)
        self.auth = {'Authorization': 'Bearer ' + self.token}
        self.gateway = Gateway(self.gateway_port, self.server_port, self.record)

    def save(self, name, value):
        (self.root / name).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')

    def record(self, event, **fields):
        self.events.append({'event': event, 'at': datetime.now(timezone.utc).isoformat(), **fields})
        self.save('runtime-events.json', self.events)
        if event != 'gateway_held':
            print(event, json.dumps(fields, ensure_ascii=False), flush=True)

    def guard(self):
        free = c_free_gib()
        self.summary['minimumCFreeGiB'] = min(self.summary['minimumCFreeGiB'], free)
        if free < 20:
            raise RuntimeError('C: 여유 공간이 20GiB 미만입니다.')
        if time.monotonic() - self.started > 900:
            raise RuntimeError('실제 검증의 15분 상한에 도달했습니다.')

    def wait(self, check, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            self.guard()
            value = check()
            if value:
                return value
            time.sleep(0.2)
        raise AssertionError('통합 검증의 조건 대기 시간이 초과됐습니다.')

    def api(self, path, data=None, **kwargs):
        return http(self.base, '/api/v1' + path, data, **kwargs)

    def sql(self, statement):
        return command('docker', 'exec', '-i', self.context['container'], 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1',
                       '-U', self.context['username'], '-d', self.context['db'], input=statement)

    def rows(self, query):
        return json.loads(self.sql(f"SELECT coalesce(json_agg(x),'[]') FROM ({query}) x;"))

    def attempts(self, job):
        return self.rows(f'''SELECT a.id,a.task_id,a.worker_id,a.status,a.assigned_at,a.started_at,a.finished_at,
            a.stop_requested_at,a.stop_confirmed_at,a.execution_stopped_at,a.execution_round,a.lease_expires_at,
            a.execution_duration_millis FROM task_attempt a JOIN task t ON t.id=a.task_id
            WHERE t.job_id={job} ORDER BY a.id''')

    def spawn(self, name, args, env):
        assert name not in self.processes or self.processes[name].poll() is not None
        generation = self.generations.get(name, 0) + 1
        self.generations[name] = generation
        log = open(self.root / f'{name}-{generation}.log', 'wb')
        self.handles.append(log)
        process = subprocess.Popen(args, cwd=REPOSITORY, env={**os.environ, **env}, stdout=log, stderr=subprocess.STDOUT,
                                   creationflags=NO_WINDOW)
        self.processes[name] = process
        self.record('process_started', name=name, generation=generation, pid=process.pid)

    def stop(self, name):
        process = self.processes.get(name)
        if process is not None and process.poll() is None:
            # 이 실행에서 시작한 Java 프로세스만 종료하며 자식 Blender의 생존은 별도로 관측한다.
            process.kill()
            process.wait(10)
            self.record('process_killed', name=name, pid=process.pid)

    def start_server(self):
        self.guard()
        env = {'SERVER_BIND_ADDRESS': '127.0.0.1', 'SERVER_PORT': str(self.server_port),
               'DB_URL': f"jdbc:postgresql://localhost:{self.context['port']}/{self.context['db']}",
               'DB_USERNAME': self.context['username'], 'DB_PASSWORD': self.context['password'],
               'INTERNAL_API_TOKEN': self.token, 'BLENDER_EXECUTABLE': self.context['blender'],
               'PROJECTS_DIRECTORY': str(self.root / 'projects'), 'OUTPUTS_DIRECTORY': str(self.root / 'outputs'),
               'ANALYSIS_DIRECTORY': str(self.root / 'analysis'), 'WORKER_LEASE_DURATION': '60s',
               'WORKER_OFFLINE_THRESHOLD': '60s', 'WORKER_DETECTION_DELAY': '500ms'}
        jar = next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))
        self.spawn('server', [self.context['java'], '-jar', str(jar)], env)

        def ready():
            try:
                return http(self.base, '/actuator/health', expected=None).get('status') == 'UP'
            except (OSError, urllib.error.URLError):
                return False
        self.wait(ready, 60)
        self.record('server_ready')

    def start_worker(self, name, extra_env=None):
        self.guard()
        env = {'SERVER_URL': f'http://127.0.0.1:{self.gateway_port}', 'INTERNAL_API_TOKEN': self.token,
               'WORKER_NAME': 'issue93-' + name, 'WORKER_WORK_DIRECTORY': str(self.root / name),
               'BLENDER_EXECUTABLE': self.context['blender'], 'WORKER_HEARTBEAT_INTERVAL_SECONDS': '2',
               'WORKER_CLAIM_INTERVAL_MILLIS': '10000'}
        env.update(extra_env or {})
        self.spawn(name, [self.context['java'], '-cp', str(REPOSITORY / 'worker/build/install/worker/lib/*'),
                          'io.rendergrid.worker.WorkerApplication'], env)

    def project(self):
        fixture = self.root / 'fixture'
        with open(self.root / 'fixture.log', 'wb') as log:
            result = subprocess.run([self.context['blender'], '--background', '--factory-startup', '--python-exit-code', '20',
                                     '--python', str(REPOSITORY / 'scripts/result_recovery_fixture.py'), '--', str(fixture)],
                                    stdout=log, stderr=subprocess.STDOUT, timeout=60, creationflags=NO_WINDOW)
        assert result.returncode == 0, 'Blender 입력 생성에 실패했습니다.'
        archive = self.root / 'fixture.zip'
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output:
            for name in ('fast.blend', 'slow.blend'):
                output.write(fixture / name, name)
        self.upload_project(archive)

    def upload_project(self, archive):
        boundary = 'issue93-' + secrets.token_hex(8)
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + archive.read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
        project = self.api('/projects', body, expected=201, headers={'Content-Type': f'multipart/form-data; boundary={boundary}'})
        self.summary['inputSha256'] = hashlib.sha256(archive.read_bytes()).hexdigest()
        self.project_id = project['id']

    def job(self, name, blend='fast.blend', end=1):
        ensure_metadata(self.base, self.project_id, blend)
        self.guard()
        result = self.api('/jobs', {'projectId': self.project_id, 'blendFile': blend, 'sceneName': '검증 Scene',
                                    'startFrame': 1, 'endFrame': end}, expected=201)
        job = result['jobId']
        self.summary['jobs'].append({'scenario': name, 'jobId': job, 'frames': end})
        self.record('job_created', scenario=name, job=job)
        return job

    def completed(self, job):
        return self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'COMPLETED')

    def journal(self, worker, phase=None):
        for file in (self.root / worker / 'result-recovery').glob('*/submission.json'):
            entry = json.loads(file.read_text(encoding='utf-8'))
            if phase is None or entry['phase'] == phase:
                return file, entry
        return None

    def blender_alive(self, pid):
        # PID가 이 실행의 저널에서 나온 Blender인지 확인하고 존재 여부만 조회한다.
        output = command('powershell', '-NoProfile', '-Command',
                         f"$p=Get-CimInstance Win32_Process -Filter 'ProcessId = {int(pid)}' -ErrorAction Stop; if($p -and $p.Name -eq 'blender.exe'){{'alive'}}")
        return output == 'alive'

    def rendering(self, worker, job):
        def ready():
            found = self.journal(worker, 'RENDERING')
            if found and found[1]['processId'] and self.blender_alive(found[1]['processId']):
                entries = self.attempts(job)
                if entries and entries[-1]['id'] == found[1]['task']['attemptId']:
                    return found
            return None
        return self.wait(ready)

    def hold_seen(self, suffix, after=0):
        return self.wait(lambda: any(event['event'] == 'gateway_held' and event['path'].endswith(suffix)
                                     for event in self.events[after:]))

    def pass_scenario(self, name, job):
        self.summary['passed'].append(name)
        self.save('runtime-summary.json', self.summary)
        self.save(f'{name}-attempts.json', self.attempts(job))
        self.record('scenario_passed', scenario=name, job=job)

    def run(self):
        if self.sql("SELECT to_regclass('public.job') IS NOT NULL;") == 't':
            assert self.sql('SELECT count(*) FROM job;') == '0', '기존 Job이 있는 DB에서는 렌더 검증을 시작하지 않습니다.'
        self.record('runtime_started', plannedJobs=5 - self.start_at,
                    plannedFrames=6 if self.start_at == 0 else 5 - self.start_at, budgetSeconds=900, cFreeGiB=c_free_gib())
        self.start_server()
        self.project()
        if self.start_at < 3:
            self.start_worker('worker-a')

        if self.start_at == 0:
            job = self.job('normal-next-claim', end=2)
            self.completed(job)
            attempts = self.attempts(job)
            assert len(attempts) == 2 and len({row['worker_id'] for row in attempts}) == 1
            gap = (datetime.fromisoformat(attempts[1]['assigned_at']) - datetime.fromisoformat(attempts[0]['finished_at'])).total_seconds()
            assert 0 <= gap < 5, '완료 알림 뒤에도 다음 claim이 기존 10초 주기를 기다렸습니다.'
            self.summary['normalCompletionToNextAssignmentSeconds'] = gap
            self.pass_scenario('normal-next-claim', job)

            self.gateway.hold('/output')
            mark = len(self.events)
            job = self.job('server-restart-submission')
            self.hold_seen('/output', mark)
            self.stop('server')
            self.gateway.release('/output')
            self.start_server()
            self.completed(job)
            assert len(self.attempts(job)) == 1, '짧은 서버 재시작에서 불필요한 재렌더가 발생했습니다.'
            self.pass_scenario('server-restart-submission', job)

        if self.start_at < 3:
            self.gateway.hold('/candidate/check')
            mark = len(self.events)
            job = self.job('adoption-stop-restart', 'slow.blend')
            self.hold_seen('/candidate/check', mark)
            file, entry = self.wait(lambda: self.journal('worker-a', 'PENDING'))
            old_id = entry['task']['attemptId']
            source = file.parent / 'output/result.png'
            expected_hash = hashlib.sha256(source.read_bytes()).hexdigest()
            shutil.copyfile(source, self.root / 'adopted-original.png')
            self.stop('worker-a')
            self.gateway.release('/candidate/check')
            self.sql(f"UPDATE task_attempt SET lease_expires_at=clock_timestamp()-INTERVAL '1 second' WHERE id={old_id};")
            self.wait(lambda: self.attempts(job)[0]['status'] == 'EXPIRED')
            self.start_worker('worker-b')
            _, replacement_entry = self.rendering('worker-b', job)
            replacement_id = replacement_entry['task']['attemptId']
            replacement_pid = replacement_entry['processId']
            stopped_path = f'/attempts/{replacement_id}/candidate/stopped'
            cancelled_path = f'/attempts/{replacement_id}/cancelled'
            # 실제 중단 보고의 두 경로를 해당 대체 실행에만 보류한다.
            self.gateway.hold(stopped_path)
            self.gateway.hold(cancelled_path)
            self.start_worker('worker-a')
            self.completed(job)
            self.hold_seen('/cancelled')
            self.wait(lambda: not self.blender_alive(replacement_pid))
            state = self.rows(f'SELECT attempt_id,storage_path FROM render_output WHERE task_id={entry["task"]["taskId"]}')[0]
            assert state['attempt_id'] == old_id
            confirmed_file = self.root / 'outputs' / state['storage_path']
            assert hashlib.sha256(confirmed_file.read_bytes()).hexdigest() == expected_hash
            self.api(f'/jobs/{job}', method='DELETE', expected=409)
            self.stop('server')
            self.start_server()
            replacement = next(row for row in self.attempts(job) if row['id'] == replacement_id)
            assert replacement['stop_requested_at'] and replacement['stop_confirmed_at'] is None
            worker_id = replacement['worker_id']
            assert self.api(f'/workers/{worker_id}')['availableSlots'] == 0
            self.api('/internal/tasks/claim', {'workerId': worker_id}, expected=204, headers=self.auth)
            self.api(f'/jobs/{job}', method='DELETE', expected=409)
            self.save('adoption-before-confirmation.json', self.attempts(job))
            self.gateway.release(stopped_path)
            self.gateway.release(cancelled_path)
            self.wait(lambda: next(row for row in self.attempts(job) if row['id'] == replacement_id)['stop_confirmed_at'])
            self.pass_scenario('adoption-stop-restart', job)
            self.api(f'/jobs/{job}', method='DELETE', expected=204)
            assert self.api(f'/jobs/{job}', expected=404)

            if not any(project['id'] == self.project_id for project in self.api('/projects')):
                self.upload_project(self.root / 'fixture.zip')

            if self.post_delete_restart:
                self.stop('worker-a')
                previous_id = max(worker['id'] for worker in self.api('/workers') if worker['name'] == 'issue93-worker-b')
                self.stop('worker-b')
                self.start_worker('worker-b')
                next_id = self.wait(lambda: next((worker['id'] for worker in self.api('/workers')
                                                 if worker['name'] == 'issue93-worker-b' and worker['id'] > previous_id), None))
                followup = self.job('post-delete-worker-restart')
                self.completed(followup)
                assert len(self.attempts(followup)) == 1 and self.attempts(followup)[0]['worker_id'] == next_id
                self.pass_scenario('post-delete-worker-restart', followup)

        else:
            self.start_worker('worker-b')

        self.stop('worker-a')
        self.gateway.hold('/cancelled')
        job = self.job('user-cancellation', 'slow.blend')
        _, running_entry = self.rendering('worker-b', job)
        self.api(f'/jobs/{job}/cancel', b'', expected=202)
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'CANCELLING')
        self.wait(lambda: not self.blender_alive(running_entry['processId']))
        assert self.api(f'/jobs/{job}')['status'] == 'CANCELLING'
        self.gateway.release('/cancelled')
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'CANCELLED')
        self.pass_scenario('user-cancellation', job)

        if self.post_delete_restart:
            self.summary['durationSeconds'] = time.monotonic() - self.started
            self.summary['finalCFreeGiB'] = c_free_gib()
            self.save('runtime-summary.json', self.summary)
            return

        self.stop('worker-b')
        self.start_worker('worker-a')
        job = self.job('worker-restart-rendering', 'slow.blend')
        _, running_entry = self.rendering('worker-a', job)
        old_id = running_entry['task']['attemptId']
        old_pid = running_entry['processId']
        self.stop('worker-a')
        assert self.blender_alive(old_pid), 'Worker만 종료했을 때 자식 Blender의 생존을 관측하지 못했습니다.'
        self.start_worker('worker-a')
        self.wait(lambda: not self.blender_alive(old_pid))
        self.wait(lambda: self.attempts(job)[0]['execution_stopped_at'])
        self.sql(f"UPDATE task_attempt SET lease_expires_at=clock_timestamp()-INTERVAL '1 second' WHERE id={old_id};")
        self.completed(job)
        assert len(self.attempts(job)) == 2
        self.pass_scenario('worker-restart-rendering', job)
        self.summary['durationSeconds'] = time.monotonic() - self.started
        self.summary['finalCFreeGiB'] = c_free_gib()
        self.save('runtime-summary.json', self.summary)

    def close(self):
        self.gateway.close()
        for name in list(self.processes):
            self.stop(name)
        for handle in self.handles:
            handle.close()
        self.save('gateway-events.json', self.gateway.events)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', required=True, type=Path)
    parser.add_argument('--remaining', action='store_true', help='통과한 앞의 두 시나리오를 반복하지 않는다.')
    parser.add_argument('--start-at', type=int, choices=(0, 2, 3), default=0, help='검증을 시작할 시나리오 위치')
    parser.add_argument('--post-delete-restart', action='store_true', help='채택 후 삭제와 Worker 재시작 및 취소의 3 Job 집중 회귀')
    args = parser.parse_args()
    verification = Verification(args.root, args.remaining, args.start_at, args.post_delete_restart)
    try:
        verification.run()
    except BaseException as failure:
        verification.summary['failure'] = str(failure)
        verification.save('runtime-summary.json', verification.summary)
        raise
    finally:
        verification.close()


if __name__ == '__main__':
    main()
