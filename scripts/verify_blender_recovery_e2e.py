"""#128 실제 Blender와 전용 Worker의 정상 실행·한 번의 종료를 유한 시간 안에서 검증한다."""
import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import secrets
import re
import sys
import subprocess
import threading
import time
import uuid
import zipfile

from verify_result_recovery import command, free_port, http
from windows_e2e_scope import WindowsScope
from harness_initialization import initialization_safe, on_initialization_failure, close_initialization_handles, stop_initialization_thread

REPOSITORY = Path(__file__).resolve().parents[1]


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


def render_events(text):
    events = []
    for line in text.splitlines():
        if not line.startswith('RG_PERF '): continue
        try: events.append(json.loads(line[8:])['event'])
        except (ValueError, KeyError): continue
    return events


def parse_budget(value):
    try: seconds = int(value)
    except ValueError as failure: raise argparse.ArgumentTypeError('실행 상한은 정수 초여야 합니다.') from failure
    if not 1 <= seconds <= 300: raise argparse.ArgumentTypeError('실행 상한은 1~300초여야 합니다.')
    return seconds


def owned_root(path):
    root = path.resolve(); allowed = (REPOSITORY / 'data/issue128').resolve()
    if root == allowed or allowed not in root.parents: raise ValueError('검증 경로는 저장소 data/issue128 아래의 새 실행 디렉터리여야 합니다.')
    if root.exists(): raise ValueError('기존 실행은 덮어쓰거나 강제 종료를 반복하지 않습니다. 먼저 상태를 확인해 주세요.')
    return root


class GateBlocked(RuntimeError):
    """환경·권한·자원·주입 경계를 안전하게 확보하지 못한 검증 보류다."""


def require(condition, message):
    if not condition: raise AssertionError(message)


class Run:
    expected_db_project = 'rendergrid-issue-128'
    @initialization_safe
    def __init__(self, args):
        self.args = args; self.budget = args.budget_seconds; self.root = owned_root(args.root)
        self.root.mkdir(parents=True)
        (self.root / "temp").mkdir()
        self.schema = 'rg128_' + uuid.uuid4().hex[:16]
        self.port = free_port(); self.base = f'http://127.0.0.1:{self.port}'
        self.started = time.monotonic(); self.phase = 'SETUP'
        self.handles = []; self.processes = {}; self.identities = {}; self.abort = None
        on_initialization_failure(self, lambda handles=self.handles: close_initialization_handles(handles))
        self.scope = WindowsScope()
        on_initialization_failure(self, self.scope.close)
        self.token = secrets.token_urlsafe(32); self.auth = {'Authorization': 'Bearer ' + self.token}
        self.stop_monitor = threading.Event(); self.events = []
        self.summary = {'scope': 'actual-blender-native-e2e', 'schema': self.schema, 'scenarios': {}, 'jobs': [],
                        'defaults': {'mode': 'PULL', 'leaseSeconds': 60, 'heartbeatSeconds': 10, 'claimMillis': 2000, 'detectionDelaySeconds': 5},
                        'limits': {'seconds': self.budget, 'jobCommitHardBytes': 3 * 1024 ** 3, 'diskSoftStopBytes': 384 * 1024 ** 2,
                                   'diskPhysicalQuota': False}, 'processes': {}}
        write_json(self.root / 'summary.json', self.summary)
        self.monitor = threading.Thread(target=self.monitor_resources, daemon=True)
        on_initialization_failure(self, lambda thread=self.monitor, event=self.stop_monitor: stop_initialization_thread(thread, event))
        self.monitor.start()

    def event(self, event_name, **data):
        event = {'event': event_name, 'at': datetime.now(timezone.utc).isoformat(), 'elapsedSeconds': time.monotonic() - self.started, **data}
        self.events.append(event)
        with (self.root / 'timeline.jsonl').open('a', encoding='utf-8') as output: output.write(json.dumps(event, ensure_ascii=False) + '\n')

    def monitor_resources(self):
        while not self.stop_monitor.wait(1):
            try:
                disk = 0
                for file in self.root.rglob('*'):
                    try:
                        if file.is_file(): disk += file.stat().st_size
                    except FileNotFoundError: continue
                usage = self.scope.usage()
                self.summary['resourcePeak'] = {'diskBytes': max(disk, self.summary.get('resourcePeak', {}).get('diskBytes', 0)), **usage, 'peakWorkingSetBytes': max(usage['workingSetBytes'], self.summary.get('resourcePeak', {}).get('peakWorkingSetBytes', 0))}
                if disk > 384 * 1024 ** 2 or usage["workingSetBytes"] > 2560 * 1024 ** 2 or time.monotonic() - self.started > self.budget:
                    self.abort = '실행 시간 또는 저장 공간 감시 상한을 초과했습니다.'
                    self.scope.kernel.TerminateJobObject(self.scope.job, 137); return
            except (OSError, RuntimeError) as failure:
                self.abort = str(failure); return

    def guard(self):
        if self.abort: raise GateBlocked(self.abort) from getattr(self, 'image_observation_error', None)
        if time.monotonic() - self.started > self.budget: raise GateBlocked(f'전체 검증 {self.budget}초 상한을 초과했습니다.')

    def wait(self, condition, seconds=60):
        deadline = min(self.started + self.budget, time.monotonic() + seconds)
        while time.monotonic() < deadline:
            self.guard(); result = condition()
            if result: return result
            time.sleep(.2)
        raise TimeoutError('검증 조건을 제한 시간 내에 확인하지 못했습니다.')

    def command(self, *args, **kwargs):
        self.guard()
        return command(*args, timeout=max(.1, min(10, self.started + self.budget - time.monotonic())), **kwargs)

    def sql(self, statement):
        self.guard()
        return self.command('docker', 'exec', '-i', self.db_identity, 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1',
            '-U', 'rendergrid', '-d', 'rendergrid', input=f'SET search_path TO {self.schema};\n' + statement)

    def rows(self, query):
        return json.loads(self.sql(f"SELECT coalesce(json_agg(r),'[]') FROM ({query}) r;"))

    def api(self, path, data=None, method=None, expected=200, headers=None):
        import urllib.request
        import urllib.error
        self.guard(); headers = dict(headers or {})
        if data is not None and not isinstance(data, bytes):
            headers['Content-Type'] = 'application/json'; data = json.dumps(data).encode()
        try:
            with urllib.request.urlopen(urllib.request.Request(self.base + '/api/v1' + path, data, headers, method=method),
                    timeout=max(.1, min(10, self.started + self.budget - time.monotonic()))) as response:
                status, payload = response.status, response.read()
        except urllib.error.HTTPError as failure: status, payload = failure.code, failure.read()
        if status != expected: raise AssertionError(f'{path}: HTTP {status}, 기대 {expected}')
        return json.loads(payload) if payload[:1] in (b'{', b'[') else payload

    def spawn(self, name, args, env, core):
        log = (self.root / (name + '.log')).open('wb'); self.handles.append(log)
        process, identity = self.scope.spawn(args, {**os.environ, 'TEMP': str(self.root / 'temp'), 'TMP': str(self.root / 'temp'), **env}, log, core)
        self.processes[name] = process; self.identities[name] = identity
        self.summary['processes'][name] = {**identity, 'command': args, 'cpuMask': self.scope.cores[core]}
        self.event('process_started', name=name, **identity)
        return process

    def java(self):
        return [self.args.java, '-XX:ActiveProcessorCount=1', '-Xms64m', '-Xmx384m', '-Djava.io.tmpdir=' + str(self.root / 'temp'), '-Drendergrid.verification.root=' + str(self.root)]

    def start(self):
        inspect = json.loads(self.command('docker', 'inspect', self.args.db_container))[0]
        labels = inspect['Config'].get('Labels', {})
        if labels.get('io.rendergrid.issue') != '128' or labels.get('com.docker.compose.project') != self.expected_db_project:
            raise RuntimeError('DB 컨테이너의 #128 전용 라벨을 확인하지 못했습니다.')
        if inspect['HostConfig']['Memory'] > 512 * 1024 ** 2 or inspect['HostConfig']['Memory'] == 0:
            raise RuntimeError('전용 DB 메모리 512MiB 이하 제한이 필요합니다.')
        require(inspect['State']['Running'], '전용 DB가 실행 중이 아닙니다.')
        bindings = inspect['NetworkSettings']['Ports'].get('5432/tcp') or []
        require(len(bindings) == 1 and bindings[0]['HostIp'] == '127.0.0.1'
                and bindings[0]['HostPort'] == str(self.args.db_port), '서버 DB 포트와 전용 컨테이너의 바인딩이 다릅니다.')
        require(0 < inspect['HostConfig']['NanoCpus'] <= 1_000_000_000, 'DB CPU 1개 이하 제한이 필요합니다.')
        self.db_identity = inspect['Id']
        self.summary['db'] = {'containerId': inspect['Id'], 'name': self.args.db_container, 'memoryBytes': inspect['HostConfig']['Memory']}
        self.sql('CREATE SCHEMA ' + self.schema)
        common = {'INTERNAL_API_TOKEN': self.token, 'BLENDER_EXECUTABLE': self.args.blender}
        server_env = {**common, 'DB_URL': f'jdbc:postgresql://127.0.0.1:{self.args.db_port}/rendergrid',
            'DB_USERNAME': 'rendergrid', 'DB_PASSWORD': os.environ['TEST_DB_PASSWORD'],
            'SPRING_DATASOURCE_HIKARI_SCHEMA': self.schema, 'SPRING_FLYWAY_DEFAULT_SCHEMA': self.schema,
            'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA': self.schema,
            'SERVER_PORT': str(self.port), 'SERVER_BIND_ADDRESS': '127.0.0.1',
            'PROJECTS_DIRECTORY': str(self.root / 'projects'), 'OUTPUTS_DIRECTORY': str(self.root / 'outputs'),
            'ANALYSIS_DIRECTORY': str(self.root / 'analysis'), 'WORKER_LEASE_DURATION': '60s',
            'WORKER_OFFLINE_THRESHOLD': '60s', 'WORKER_DETECTION_DELAY': '5s', 'WORKER_DETECTION_BATCH_SIZE': '200',
            'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE': 'PULL', 'RENDERGRID_WORKER_TEST_LONG_POLL_ENABLED': 'false'}
        self.spawn('server', self.java() + ['-jar', str(REPOSITORY / 'server/build/libs/server-0.1.0-SNAPSHOT.jar')], server_env, 0)
        def healthy():
            if self.processes['server'].poll() is not None: raise RuntimeError('실제 서버가 조기에 종료됐습니다.')
            try: return http(self.base, '/actuator/health').get('status') == 'UP'
            except OSError: return False
        self.wait(healthy, 60)
        fixture = self.spawn('fixture', [self.args.blender, '--background', '--factory-startup', '--disable-autoexec',
            '--python-exit-code', '20', '--python', str(REPOSITORY / 'scripts/blender_recovery_e2e_fixture.py'), '--', str(self.root / 'fixture')], {}, 0)
        self.wait(lambda: fixture.poll() is not None, 30)
        if fixture.returncode: raise RuntimeError('Blender fixture 생성이 실패했습니다.')
        self.summary['blenderVersionLine'] = next((line for line in (self.root / 'fixture.log').read_text(encoding='utf-8', errors='replace').splitlines() if line.startswith('Blender ')), '미확인')
        source = self.root / 'fixture/verification.blend'; self.summary['inputSha256'] = hashlib.sha256(source.read_bytes()).hexdigest()
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as output: output.write(source, 'verification.blend')
        boundary = 'rendergrid128'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="verification.zip"\r\nContent-Type: application/zip\r\n\r\n').encode() + archive.getvalue() + f'\r\n--{boundary}--\r\n'.encode()
        self.project = self.api('/projects', body, expected=201, headers={'Content-Type': 'multipart/form-data; boundary=' + boundary})['id']
        analysis_path = f'/projects/{self.project}/analyses?blendFile=verification.blend'
        self.api(analysis_path, method='POST', expected=202)
        self.wait(lambda: self.api(analysis_path)['status'] == 'READY', 45)
        analyzed = self.api(analysis_path)['result']
        if {scene['name'] for scene in analyzed['scenes']} != {'Fast PNG', 'Fast EXR', 'Slow PNG'}:
            raise GateBlocked('실제 저장 분석에 필요한 3개 Scene이 없습니다. Worker를 시작하지 않습니다.')
        for index, name in enumerate(('worker-a', 'worker-b'), 1):
            env = {**common, 'SERVER_URL': self.base, 'WORKER_NAME': self.schema + '-' + name,
                   'WORKER_WORK_DIRECTORY': str(self.root / name), 'WORKER_HEARTBEAT_INTERVAL_SECONDS': '10',
                   'WORKER_CLAIM_INTERVAL_MILLIS': '2000', 'WORKER_ASSIGNMENT_MODE': 'PULL', 'WORKER_MEMORY_ISOLATION': 'NONE', 'RENDERGRID_TEST_PERFORMANCE': 'true'}
            self.spawn(name, self.java() + ['-cp', str(REPOSITORY / 'worker/build/install/worker/lib/*'), 'io.rendergrid.worker.WorkerApplication'], env, index)
        self.wait(lambda: len(self.rows("SELECT id FROM worker WHERE available_slots=1")) == 2)

    def job(self, scene, start, end, prefix=None):
        request = {'projectId': self.project, 'blendFile': 'verification.blend', 'sceneName': scene, 'startFrame': start, 'endFrame': end}
        if prefix is not None: request['outputPrefix'] = prefix
        job = self.api('/jobs', request, expected=201)['jobId']
        self.summary['jobs'].append({'jobId': job, 'scene': scene, 'start': start, 'end': end, 'prefix': prefix})
        self.event('job_created', jobId=job, scene=scene)
        return job

    def completed(self, job, seconds=80):
        self.wait(lambda: self.api(f'/jobs/{job}')['status'] == 'COMPLETED', seconds)
        self.event('job_completed', jobId=job)

    def attempts(self, job):
        return self.rows(f'SELECT a.id,a.task_id,a.worker_id,a.status,a.assigned_at,a.started_at,a.finished_at,a.lease_expires_at,a.execution_duration_millis,t.frame_number,t.current_attempt_id,t.retry_count FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE t.job_id={job} ORDER BY a.id')

    def verify_outputs(self, job, expected_names):
        outputs = self.api(f'/jobs/{job}/outputs'); downloaded = {}
        for output, expected in zip(outputs, expected_names, strict=True):
            # 헤더와 본문을 같은 실제 HTTP 응답에서 검사한다.
            import urllib.request
            with urllib.request.urlopen(self.base + f"/api/v1/jobs/{job}/outputs/{output['frameNumber']}/download", timeout=max(.1, min(10, self.started + self.budget - time.monotonic()))) as response:
                if f'filename="{expected}"' not in response.headers['Content-Disposition']: raise AssertionError('개별 파일 이름이 다릅니다.')
                downloaded[expected] = response.read()
        archive = self.api(f'/jobs/{job}/outputs/download')
        with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
            assert zipped.namelist() == expected_names
            for name, data in downloaded.items(): assert zipped.read(name) == data
        hashes = {name: hashlib.sha256(data).hexdigest() for name, data in downloaded.items()}
        records = self.rows(f'SELECT o.storage_path,o.attempt_id,t.current_attempt_id,t.frame_number,t.status AS task_status,a.status AS attempt_status FROM render_output o JOIN task t ON t.id=o.task_id JOIN task_attempt a ON a.id=o.attempt_id WHERE t.job_id={job} ORDER BY t.frame_number')
        require(len(records) == len(expected_names), '확정 결과 DB 행 수와 다운로드 개수가 다릅니다.')
        for record, name in zip(records, expected_names, strict=True):
            require(record['task_status'] == 'COMPLETED' and record['attempt_status'] == 'COMPLETED', '확정 결과의 Task·Attempt가 완료 상태가 아닙니다.')
            require(record['attempt_id'] == record['current_attempt_id'], '이 시나리오의 최신 성공 Attempt와 결과 소유가 다릅니다.')
            stored = (self.root / 'outputs' / record['storage_path']).resolve()
            require((self.root / 'outputs').resolve() in stored.parents, '확정 결과 저장 경로가 전용 영역 밖입니다.')
            require(hashlib.sha256(stored.read_bytes()).hexdigest() == hashes[name], '저장 원본과 다운로드 해시가 다릅니다.')
        self.summary.setdefault('downloads', {})[str(job)] = hashes
        return downloaded

    def run(self):
        self.start()
        self.phase = 'EXECUTION'
        normal = self.job('Fast PNG', 1, 2, 'EJD_001'); self.completed(normal)
        attempts = self.attempts(normal)
        require(len(attempts) == 2 and all(row['status'] == 'COMPLETED' for row in attempts), '정상 2프레임의 완료 Attempt가 일치하지 않습니다.')
        self.summary['normalWorkerDistribution'] = {'workerIds': [row['worker_id'] for row in attempts], 'twoWorkerCoverage': 'PASS' if len({row['worker_id'] for row in attempts}) == 2 else 'NOT TESTED'}
        self.verify_outputs(normal, ['EJD_001.0001.png', 'EJD_001.0002.png'])
        self.summary['scenarios']['normal'] = 'PASS'
        negative = self.job('Fast EXR', -1, -1, 'EJD_001'); self.completed(negative)
        self.verify_outputs(negative, ['EJD_001.-0001.exr'])
        legacy = self.job('Fast PNG', -1, -1); self.completed(legacy)
        self.verify_outputs(legacy, ['frame--1.png']); self.summary['scenarios']['prefix_and_legacy'] = 'PASS'
        crash = self.job('Slow PNG', 1, 1, 'Crash')
        progress_samples = {}
        def rendering():
            for name in ('worker-a', 'worker-b'):
                for journal in (self.root / name / 'result-recovery').glob('*/submission.json'):
                    try: entry = json.loads(self.scope.read_shared(journal).decode('utf-8'))
                    except FileNotFoundError: continue
                    if entry['phase'] == 'RENDERING' and entry['task']['taskId'] and entry.get('processId'):
                        rows = self.attempts(crash)
                        if any(row['id'] == entry['task']['attemptId'] and row['status'] == 'RUNNING' for row in rows):
                            log_files = list(journal.parent.rglob('blender.log'))
                            active_log = None
                            for log_file in log_files:
                                try: events = render_events(self.scope.read_shared(log_file).decode('utf-8', errors='replace'))
                                except FileNotFoundError: continue
                                if 'render_begin' in events and 'render_end' not in events: active_log = log_file; break
                            if active_log is None: continue
                            require(entry['processId'] in self.scope.members(), '렌더 진행 PID가 전용 Job에서 사라졌습니다.')
                            identity = self.scope.inspect_pid(entry['processId'])
                            require(Path(identity['image']).resolve() == Path(self.args.blender).resolve(), '렌더 PID 실행 파일이 Blender가 아닙니다.')
                            require(identity['cpuMask'].bit_count() == 1, '실제 Blender가 CPU 1개 제한을 상속하지 않았습니다.')
                            key = entry['task']['attemptId']
                            if key not in progress_samples:
                                handle = self.scope.observe_pid(entry['processId'], identity)
                                progress_samples[key] = (handle, time.monotonic(), self.scope.cpu_seconds(handle))
                                continue
                            handle, first_at, first_cpu = progress_samples[key]
                            cpu_delta = self.scope.cpu_seconds(handle) - first_cpu
                            wall_delta = time.monotonic() - first_at
                            if cpu_delta < 1 or wall_delta < 1: continue
                            command_line = self.command('powershell', '-NoProfile', '-Command',
                                f'(Get-CimInstance Win32_Process -Filter "ProcessId = {entry["processId"]}").CommandLine')
                            require(str(self.root) in command_line, '실제 Blender 명령에서 검증 경로를 확인하지 못했습니다.')
                            process_epoch = identity['creationFileTime'] / 10_000_000 - 11644473600
                            journal_epoch = datetime.fromisoformat(entry['processStartedAt'].replace('Z', '+00:00')).timestamp()
                            require(abs(process_epoch - journal_epoch) <= .002, 'Blender PID 시작 시각이 저널과 다릅니다.')
                            self.event('render_progress_observed', worker=name, attemptId=entry['task']['attemptId'],
                                       blender=identity, renderBeginObserved=True, cpuDeltaSeconds=cpu_delta, wallDeltaSeconds=wall_delta, startTimeToleranceMillis=2,
                                       startTimeDifferenceMillis=abs(process_epoch - journal_epoch) * 1000)
                            return name, entry, journal.parent, handle, active_log
            return None
        self.phase = 'FAULT_GATE'
        name, entry, old_directory, blender_handle, active_log = self.wait(rendering, 25)
        self.phase = 'FAULT_INJECTION'
        # 실제 Blender가 Job 안에 있고 살아 있을 때에만 Worker 한 대의 종료를 주입한다.
        require(entry['processId'] in self.scope.members(), '저널의 Blender가 전용 Job 안에 없습니다.')
        current_db = json.loads(self.command('docker', 'inspect', self.args.db_container))[0]
        require(current_db['Id'] == self.db_identity, '장애 주입 직전 DB 소유권이 바뀌었습니다.')
        self.event('worker_crash_requested', name=name, attemptId=entry['task']['attemptId'], blenderPid=entry['processId'])
        self.scope.kill_owned(self.processes[name], self.identities[name], self.args.java, str(self.root), self.started + self.budget - time.monotonic(),
            pre_kill=lambda: require(not self.scope.exited(blender_handle) and 'render_end' not in render_events(self.scope.read_shared(active_log).decode('utf-8', errors='replace')), 'Worker 종료 직전에 Blender 렌더가 끝났으므로 장애를 주입하지 않습니다.'))
        self.event('worker_java_terminated', name=name, pid=self.processes[name].pid)
        self.phase = 'RECOVERY'
        self.wait(lambda: self.scope.exited(blender_handle) and entry['processId'] not in self.scope.members(), 25)
        self.event('orphan_blender_exited', pid=entry['processId'])
        self.completed(crash, 110)
        rows = self.attempts(crash); write_json(self.root / 'crash-attempts.json', rows)
        assert len(rows) == 2 and rows[0]['status'] == 'EXPIRED' and rows[1]['status'] == 'COMPLETED'
        assert rows[0]['worker_id'] != rows[1]['worker_id']
        data = self.verify_outputs(crash, ['Crash.0001.png'])['Crash.0001.png']; before = hashlib.sha256(data).hexdigest()
        headers = {**self.auth, 'X-Worker-Id': str(rows[0]['worker_id'])}
        self.api(f"/internal/attempts/{rows[0]['id']}/output", b'old-result-must-not-win', method='PUT', expected=409, headers={**headers, 'Content-Type': 'application/octet-stream'})
        self.api(f"/internal/attempts/{rows[0]['id']}/complete", {'fileFormat': 'PNG'}, expected=409, headers=headers)
        headers['X-Worker-Id'] = str(rows[1]['worker_id'])
        self.api(f"/internal/attempts/{rows[1]['id']}/output", data, method='PUT', expected=201, headers={**headers, 'Content-Type': 'application/octet-stream'})
        self.api(f"/internal/attempts/{rows[1]['id']}/complete", {'fileFormat': 'PNG'}, headers=headers)
        after = self.verify_outputs(crash, ['Crash.0001.png'])['Crash.0001.png']
        assert before == hashlib.sha256(after).hexdigest()
        old_file = old_directory / 'output/result.png'
        if old_file.is_file():
            old_data = old_file.read_bytes()
            candidate = {'inputFingerprint': entry['task']['inputFingerprint'], 'executionRound': entry['task']['executionRound'],
                'fileFormat': 'PNG', 'fileSize': len(old_data), 'sha256': hashlib.sha256(old_data).hexdigest()}
            recovery_headers = {**self.auth, 'X-Recovery-Secret': entry['task']['recoverySecret']}
            self.api(f"/internal/attempts/{rows[0]['id']}/candidate/check", candidate, expected=409, headers=recovery_headers)
            require(self.scope.exited(blender_handle), '중단 보고 직전에 실제 Blender 종료를 확인하지 못했습니다.')
            self.api(f"/internal/attempts/{rows[0]['id']}/candidate/stopped", method='POST', expected=204,
                     headers={**recovery_headers, 'X-Recovery-Task-Id': str(rows[0]['task_id'])})
            self.event('harness_reported_physical_stop', attemptId=rows[0]['id'], blenderPid=entry['processId'])
            for action in ('check', 'adopt'):
                decision = self.api(f"/internal/attempts/{rows[0]['id']}/candidate/{action}", candidate, headers=recovery_headers)
                require(decision['status'] == 'ALREADY_COMPLETED', '새 성공 결과가 있는 이전 후보를 잘못 채택했습니다.')
            self.summary['scenarios']['old_candidate_after_success'] = 'PASS'
            require(before == hashlib.sha256(self.verify_outputs(crash, ['Crash.0001.png'])['Crash.0001.png']).hexdigest(), '이전 후보 요청이 새 결과를 변경했습니다.')
        else: self.summary['scenarios']['old_candidate_after_success'] = 'NOT TESTED'
        self.summary['scenarios']['worker_crash_lease_recovery'] = 'PASS'
        self.summary['scenarios']['late_and_duplicate_submission'] = 'PASS'
        self.summary['scenarios']['cancellation'] = 'NOT TESTED'
        if self.started + self.budget - time.monotonic() > 35:
            cancelled = self.job('Slow PNG', 1, 1, 'Cancel')
            self.wait(lambda: any(row['status'] == 'RUNNING' for row in self.attempts(cancelled)), 20)
            self.api(f'/jobs/{cancelled}/cancel', method='POST', expected=202)
            self.wait(lambda: self.api(f'/jobs/{cancelled}')['status'] == 'CANCELLED', 20)
            self.summary['scenarios']['cancellation'] = 'PASS'
            self.event('job_cancelled', jobId=cancelled)
        self.summary['scenarios']['failure_classification'] = 'NOT TESTED'
        self.summary['attempts'] = {str(job['jobId']): self.attempts(job['jobId']) for job in self.summary['jobs']}

    def close(self):
        self.stop_monitor.set(); self.monitor.join(5)
        self.summary['elapsedSeconds'] = time.monotonic() - self.started
        errors = []
        try:
            try: self.summary['beforeCleanup'] = self.scope.usage()
            except Exception as failure: errors.append(failure)
            try: self.scope.close(); self.summary['cleanup'] = 'OWNED JOB TERMINATED'
            except Exception as failure: errors.append(failure); self.summary['cleanup'] = 'UNCONFIRMED'
        finally:
            for log in self.handles:
                try: log.close()
                except Exception as failure: errors.append(failure)
            self.summary['cleanupErrors'] = [str(failure) for failure in errors]
            write_json(self.root / 'summary.json', self.summary)
        if errors: raise ExceptionGroup('검증 종료 후 정리 확인에 실패했습니다.', errors)


def main():
    if sys.flags.optimize: raise RuntimeError("검증 판정이 생략되지 않도록 Python -O 실행을 거부합니다.")
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', required=True, type=Path); parser.add_argument('--java', required=True)
    parser.add_argument('--blender', required=True); parser.add_argument('--db-container', default='rendergrid-issue-128-postgres')
    parser.add_argument('--budget-seconds', type=parse_budget, default=300)
    parser.add_argument('--db-port', type=int, default=15128); parser.add_argument('--execute-approved', action='store_true')
    args = parser.parse_args()
    plan = {'mode': 'actual' if args.execute_approved else 'dry-run', 'root': str(owned_root(args.root)), 'budgetSeconds': args.budget_seconds,
            'java': args.java, 'blender': args.blender, 'dbContainer': args.db_container, 'forcedWorkerTerminations': 1}
    if not args.execute_approved:
        print(json.dumps(plan, ensure_ascii=False, indent=2)); return
    if not Path(args.java).is_file() or not Path(args.blender).is_file(): raise RuntimeError('실제 Java 또는 Blender 실행 파일이 없습니다.')
    run = Run(args)
    try: run.run()
    except BaseException as failure:
        run.summary['failure'] = {'type': type(failure).__name__, 'message': str(failure)}
        verdict = 'BLOCKED' if isinstance(failure, GateBlocked) or run.phase in ('SETUP', 'FAULT_GATE', 'FAULT_INJECTION') else 'FAIL'
        run.summary['failure']['phase'] = run.phase
        run.summary['scenarios'].setdefault('incomplete', verdict); raise
    finally: run.close()


if __name__ == '__main__': main()
