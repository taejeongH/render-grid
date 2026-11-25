"""실제 Worker 기동 복구가 기존 Blender 결과를 자동 제출하는지 별도 전용 실행에서 확인한다."""
import argparse
from datetime import datetime
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import sys
import threading
import time
import urllib.request
import zipfile

from verify_blender_recovery_e2e import Run, GateBlocked, require, render_events, parse_budget, owned_root, write_json
from harness_initialization import initialization_safe, on_initialization_failure, stop_initialization_thread


def observation_diagnostic(failure, pid=None, stage='inspect_pid', api='inspect_pid'):
    """예외 본문·이미지 경로 대신 허용한 식별 정보만 진단에 남긴다."""
    allowed_apis = {'OpenProcess', 'GetProcessTimes', 'QueryFullProcessImageNameW', 'GetProcessAffinityMask',
                    'QueryInformationJobObject', 'inspect_pid', 'members'}
    allowed_stages = {'open_process', 'process_times', 'image_name', 'affinity', 'job_members', 'inspect_pid', 'members'}
    recorded_api = getattr(failure, 'observation_api', api)
    recorded_stage = getattr(failure, 'observation_stage', stage)
    recorded_pid = getattr(failure, 'observation_pid', pid)
    code = getattr(failure, 'winerror', None)
    return {'pid': recorded_pid if isinstance(recorded_pid, int) and recorded_pid >= 0 else None,
            'api': recorded_api if isinstance(recorded_api, str) and recorded_api in allowed_apis else 'unknown',
            'stage': recorded_stage if isinstance(recorded_stage, str) and recorded_stage in allowed_stages else 'unknown',
            'win32Code': code if isinstance(code, int) else None,
            'failureType': 'OSError' if isinstance(failure, OSError) else 'RuntimeError'}


class WorkerProxy:
    """Worker 요청을 그대로 전달하되 경로·상태·허용된 판정만 보존한다. 본문·인증은 저장하지 않는다."""
    @initialization_safe
    def __init__(self, run):
        self.run = run; self.events = []; self.active = 0; self.connections = set(); self.lock = threading.Lock()
        proxy = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def setup(self):
                super().setup(); self.connection.settimeout(4)
            def relay(self):
                connection = None
                with proxy.lock: proxy.active += 1
                try:
                    length = int(self.headers.get('Content-Length', '0'))
                    if not 0 <= length <= 8 * 1024 ** 2: raise ValueError('작은 검증 요청의 본문 상한을 초과했습니다.')
                    body = self.rfile.read(length)
                    remaining = max(.1, min(4, run.started + run.budget - time.monotonic()))
                    connection = http.client.HTTPConnection('127.0.0.1', run.port, timeout=remaining)
                    connection.request(self.command, self.path, body, dict(self.headers))
                    response = connection.getresponse(); payload = response.read(8 * 1024 ** 2 + 1)
                    if len(payload) > 8 * 1024 ** 2: raise ValueError('작은 검증 응답의 상한을 초과했습니다.')
                    event = {'method': self.command, 'path': self.path.split('?')[0], 'status': response.status,
                             'elapsedSeconds': time.monotonic() - run.started, 'phase': 'cleanup' if getattr(run, 'cleanup_started', None) is not None else 'execution'}
                    if '/candidate/' in self.path and self.command == 'POST' and response.status == 200:
                        try:
                            decision = json.loads(payload).get('status')
                            if decision in ('NORMAL', 'UPLOAD', 'ACCEPTED', 'CANCELLED', 'ROUND_CHANGED', 'ALREADY_COMPLETED'): event['decision'] = decision
                        except (ValueError, AttributeError): pass
                    with proxy.lock: proxy.events.append(event)
                    self.send_response(response.status)
                    for name, value in response.getheaders():
                        if name.lower() not in ('connection', 'transfer-encoding', 'content-length'): self.send_header(name, value)
                    self.send_header('Content-Length', str(len(payload))); self.end_headers(); self.wfile.write(payload)
                except (OSError, ValueError, http.client.HTTPException) as failure:
                    with proxy.lock: proxy.events.append({'method': self.command, 'path': self.path.split('?')[0], 'transportError': type(failure).__name__, 'elapsedSeconds': time.monotonic() - run.started, 'phase': 'cleanup' if getattr(run, 'cleanup_started', None) is not None else 'execution'})
                    try: self.send_error(502)
                    except OSError: pass
                finally:
                    if connection: connection.close()
                    with proxy.lock: proxy.active -= 1
            do_GET = do_POST = do_PUT = do_DELETE = relay
        class TrackedServer(ThreadingHTTPServer):
            def process_request(self, request, client_address):
                # 헤더를 읽기 전의 accepted 소켓도 종료 확인 대상이다.
                with proxy.lock: proxy.connections.add(request)
                try: super().process_request(request, client_address)
                except BaseException:
                    self.shutdown_request(request)
                    raise
            def shutdown_request(self, request):
                try: super().shutdown_request(request)
                finally:
                    if request.fileno() == -1:
                        with proxy.lock: proxy.connections.discard(request)
        # 소켓 생성 뒤 bind/listen 실패도 직접 소유한 서버의 정리 경계를 거치게 한다.
        self.server = TrackedServer(('127.0.0.1', 0), Handler, bind_and_activate=False)
        on_initialization_failure(self, self.server.server_close)
        self.server.server_bind(); self.server.server_activate()
        self.server.daemon_threads = True; self.server.block_on_close = False
        self.base = 'http://127.0.0.1:' + str(self.server.server_port)
        self.thread = threading.Thread(target=lambda: self.server.serve_forever(poll_interval=.1), daemon=True)
        on_initialization_failure(self, lambda thread=self.thread, shutdown=self.server.shutdown: stop_initialization_thread(thread, shutdown=shutdown))
        self.thread.start()

    def snapshot(self):
        with self.lock: return list(self.events)

    def close(self, timeout_seconds=5):
        deadline = time.monotonic() + timeout_seconds
        self.server.shutdown(); self.thread.join(max(.01, deadline - time.monotonic()))
        while time.monotonic() < deadline:
            with self.lock: active, connections = self.active, len(self.connections)
            if active == 0 and connections == 0: break
            time.sleep(.05)
        self.server.server_close()
        with self.lock: active, connections = self.active, len(self.connections)
        if self.thread.is_alive() or active or connections: raise RuntimeError('Worker proxy 또는 진행 중 요청의 종료를 확인하지 못했습니다.')


class RestartRun(Run):
    expected_db_project = 'rendergrid-issue-128-restart'

    @initialization_safe
    def __init__(self, args):
        self.image_samples = []; self.image_lock = threading.Lock(); self.restart_at = None
        self.stop_images = threading.Event()
        super().__init__(args)
        self.image_thread = threading.Thread(target=self.observe_images, daemon=True)
        on_initialization_failure(self, lambda thread=self.image_thread, event=self.stop_images: stop_initialization_thread(thread, event))
        self.image_thread.start()
        self.private_environments = {}; self.proxy = WorkerProxy(self)
        on_initialization_failure(self, self.proxy.close)
        self.summary['scope'] = 'actual-worker-startup-reuse-after-natural-lease-expiry'
        self.summary['scenarios'] = {}; self.cleanup_started = None
        self.summary['harnessCandidateApiGuard'] = {'enforced': True, 'blockedAttempts': 0}

    def api(self, path, *args, **kwargs):
        if '/candidate/' in path or path.endswith('/candidate'):
            self.summary['harnessCandidateApiGuard']['blockedAttempts'] += 1
            raise GateBlocked('하네스는 Worker의 후보 API를 대행할 수 없습니다.')
        return super().api(path, *args, **kwargs)

    def observe_images(self):
        while not self.stop_images.wait(.2):
            pid = None
            stage = 'members'
            try:
                sample = {'elapsedSeconds': time.monotonic() - self.started, 'processes': []}
                for pid in self.scope.members():
                    stage = 'inspect_pid'
                    try:
                        identity = self.scope.inspect_pid(pid)
                        sample['processes'].append({'pid': pid, 'creationFileTime': identity['creationFileTime'], 'image': Path(identity['image']).name})
                    except OSError as failure:
                        if failure.winerror not in (87, 1168): raise
                with self.image_lock: self.image_samples.append(sample)
            except (OSError, RuntimeError) as failure:
                diagnostic = observation_diagnostic(failure, pid, stage, 'members' if stage == 'members' else 'inspect_pid')
                self.image_observation_error = failure
                self.summary['imageObservationFailure'] = diagnostic
                self.abort = ('전용 실행 이미지 관측 실패: '
                    f"PID={diagnostic['pid']}, API={diagnostic['api']}, 단계={diagnostic['stage']}, Win32={diagnostic['win32Code']}")
                try: self.event('image_observation_failed', **diagnostic)
                except (OSError, RuntimeError) as recording_failure:
                    self.summary['imageObservationFailure']['recordingFailureType'] = type(recording_failure).__name__
                    self.image_observation_error = ExceptionGroup('관측 실패와 진단 기록 실패를 함께 보존합니다.', [failure, recording_failure])
                return

    def spawn(self, name, args, env, core):
        if name.startswith('worker-'):
            env = {**env, 'SERVER_URL': self.proxy.base}
            self.private_environments[name] = dict(env)
        return super().spawn(name, args, env, core)

    def running_gate(self, job):
        samples = {}
        def sample():
            rows = self.attempts(job)
            for name in ('worker-a', 'worker-b'):
                for journal in (self.root / name / 'result-recovery').glob('*/submission.json'):
                    try: entry = json.loads(self.scope.read_shared(journal).decode('utf-8'))
                    except FileNotFoundError: continue
                    if entry['phase'] != 'RENDERING' or not entry.get('processId'): continue
                    attempt = next((row for row in rows if row['id'] == entry['task']['attemptId'] and row['status'] == 'RUNNING'), None)
                    if not attempt: continue
                    for log in journal.parent.rglob('blender.log'):
                        try: observed = render_events(self.scope.read_shared(log).decode('utf-8', errors='replace'))
                        except FileNotFoundError: continue
                        if 'render_begin' not in observed or 'render_end' in observed: continue
                        identity = self.scope.inspect_pid(entry['processId'])
                        require(Path(identity['image']).resolve() == Path(self.args.blender).resolve(), 'Blender 이미지가 다릅니다.')
                        require(identity['cpuMask'].bit_count() == 1, '실제 Blender CPU 제한이 다릅니다.')
                        epoch = identity['creationFileTime'] / 10_000_000 - 11644473600
                        require(abs(epoch - datetime.fromisoformat(entry['processStartedAt'].replace('Z', '+00:00')).timestamp()) <= .002, 'Blender 시작 시각이 저널과 다릅니다.')
                        key = attempt['id']
                        if key not in samples:
                            handle = self.scope.observe_pid(entry['processId'], identity)
                            samples[key] = (handle, self.scope.cpu_seconds(handle), time.monotonic()); continue
                        handle, first_cpu, first_wall = samples[key]
                        cpu, wall = self.scope.cpu_seconds(handle) - first_cpu, time.monotonic() - first_wall
                        if cpu < 1 or wall < 1: continue
                        command_line = self.command('powershell', '-NoProfile', '-Command',
                            f'(Get-CimInstance Win32_Process -Filter "ProcessId = {entry["processId"]}").CommandLine')
                        require(str(self.root) in command_line, 'Blender 명령의 전용 경로를 확인하지 못했습니다.')
                        self.event('restart_render_gate', attemptId=key, cpuDeltaSeconds=cpu, wallDeltaSeconds=wall,
                                   blenderPid=entry['processId'], worker=name)
                        return name, entry, journal.parent, handle, log
            return None
        return self.wait(sample, 25)

    def snapshot_state(self, job):
        return self.rows(f'SELECT a.id,a.worker_id,a.status,a.lease_expires_at,a.execution_stopped_at,(a.lease_expires_at > now()) AS lease_valid,t.status AS task_status,t.current_attempt_id,t.retry_count,t.retry_available_at FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE t.job_id={job} ORDER BY a.id')

    def run(self):
        self.start(); self.phase = 'EXECUTION'
        job = self.job('Slow PNG', 1, 1, 'Restart')
        self.phase = 'FAULT_GATE'; name, entry, directory, handle, log = self.running_gate(job)
        source_id = entry['task']['attemptId']; source_worker_id = entry['workerId']
        self.phase = 'FAULT_INJECTION'
        current_db = json.loads(self.command('docker', 'inspect', self.args.db_container))[0]
        require(current_db['Id'] == self.db_identity, '종료 직전 전용 DB 소유권이 다릅니다.')
        self.event('restart_crash_requested', worker=name, attemptId=source_id)
        self.scope.kill_owned(self.processes[name], self.identities[name], self.args.java, str(self.root), self.started + self.budget - time.monotonic(),
            pre_kill=lambda: require(not self.scope.exited(handle) and 'render_end' not in render_events(self.scope.read_shared(log).decode('utf-8', errors='replace')), '렌더 종료 뒤에는 Worker 종료를 주입하지 않습니다.'))
        self.event('restart_original_java_terminated', worker=name, pid=self.processes[name].pid)
        self.phase = 'RECOVERY'
        self.wait(lambda: self.scope.exited(handle) and entry['processId'] not in self.scope.members(), 25)
        raw = self.root / 'private-before-restart'; raw.mkdir()
        for file in (directory / 'submission.json', directory / 'execution.json', directory / 'output/result.png', log):
            if not file.is_file(): raise GateBlocked('재시작 전에 완성 원본·진단·저널을 확인하지 못했습니다.')
            (raw / file.name).write_bytes(self.scope.read_shared(file))
        diagnostic = json.loads((raw / 'execution.json').read_text(encoding='utf-8'))
        require(diagnostic.get('failureReason') is None and diagnostic.get('frame') == 1 and diagnostic.get('engine') == 'CYCLES' and diagnostic.get('device') == 'CPU', '원래 Blender의 성공 진단이 없습니다.')
        source_bytes = (raw / 'result.png').read_bytes(); source_hash = hashlib.sha256(source_bytes).hexdigest()
        before = self.snapshot_state(job); self.summary['beforeExpiry'] = before
        if len(before) != 1: raise GateBlocked('재시작 준비 전에 대체 Attempt가 생겨 경쟁을 관측했습니다.')
        original_journal = json.loads((raw / 'submission.json').read_text(encoding='utf-8'))
        require(original_journal['phase'] == 'RENDERING', '원래 실행 저널 상태가 예상과 다릅니다.')
        require(before[0]['lease_valid'] and before[0]['status'] == 'RUNNING', '파일 준비 시점의 만료 전 관측 전제를 충족하지 못했습니다.')
        self.summary['orphanEvidence'] = {'phase': original_journal['phase'], 'engine': diagnostic['engine'], 'device': diagnostic['device'], 'frame': diagnostic['frame'], 'leaseValidBeforeExpiry': True}
        self.event('restart_orphan_file_ready', attemptId=source_id, sha256=source_hash, observedStatus=before[0]['status'])
        self.wait(lambda: any(row['id'] == source_id and row['status'] == 'EXPIRED' for row in self.snapshot_state(job)), 90)
        expired = self.snapshot_state(job); self.summary['atExpiry'] = expired
        if len(expired) != 1: raise GateBlocked('만료 감지 창에서 대체 Attempt가 먼저 생겼습니다. 자동 재실행하지 않습니다.')
        self.event('restart_source_expired', attemptId=source_id)
        restart_time = time.monotonic() - self.started
        self.restart_at = restart_time
        core = 1 if name == 'worker-a' else 2
        env = self.private_environments[name]
        original_name = env['WORKER_NAME']; original_path = env['WORKER_WORK_DIRECTORY']
        # 이름과 작업 경로만 유지한다. 서버 등록 ID는 매번 새로 발급된다.
        self.spawn(name + '-restarted', self.java() + ['-cp', str(Path(__file__).resolve().parents[1] / 'worker/build/install/worker/lib/*'), 'io.rendergrid.worker.WorkerApplication'], env, core)
        self.event('restart_java_started', worker=name, previousWorkerId=source_worker_id)
        self.completed(job, 30)
        self.wait(lambda: not directory.exists(), 10)
        rows = self.rows(f"SELECT id,name,available_slots FROM worker WHERE name='{original_name}' ORDER BY id")
        require(len(rows) == 2 and rows[-1]['id'] != source_worker_id, '새 Worker 등록 ID를 확인하지 못했습니다.')
        require(self.private_environments[name + '-restarted']['WORKER_WORK_DIRECTORY'] == original_path, '재시작 작업 경로가 달라졌습니다.')
        after = self.snapshot_state(job); self.summary['afterRecovery'] = after
        if len(after) != 1: raise GateBlocked('재시작과 대체 배정이 경쟁하여 새 Attempt가 생겼습니다.')
        require(after[0]['status'] == 'EXPIRED' and after[0]['task_status'] == 'COMPLETED' and after[0]['execution_stopped_at'] is not None, '재렌더 없는 만료 원본 채택 상태가 아닙니다.')
        output = self.rows(f'SELECT o.attempt_id,o.sha256,o.adopted_at,o.storage_path FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job}')
        require(len(output) == 1 and output[0]['attempt_id'] == source_id and output[0]['adopted_at'] is not None and output[0]['sha256'] == source_hash, '원래 Attempt 원본이 채택되지 않았습니다.')
        downloaded = self.api(f'/jobs/{job}/outputs/1/download')
        require(hashlib.sha256(downloaded).hexdigest() == source_hash, '원본과 다운로드 해시가 다릅니다.')
        zipped = self.api(f'/jobs/{job}/outputs/download'); (self.root / 'downloaded.zip').write_bytes(zipped)
        (self.root / 'downloaded.png').write_bytes(downloaded)
        with zipfile.ZipFile(io.BytesIO(zipped)) as archive:
            require(archive.namelist() == ['Restart.0001.png'] and archive.read('Restart.0001.png') == downloaded, 'ZIP 원본이나 이름이 다릅니다.')
        protocol = [event for event in self.proxy.snapshot() if event.get('elapsedSeconds', 0) >= restart_time]
        candidate_path = f'/api/v1/internal/attempts/{source_id}/candidate'
        require(any(event['path'] == candidate_path + '/stopped' and event.get('status') == 204 for event in protocol), 'Worker의 자동 중단 보고가 없습니다.')
        require(any(event['path'] == candidate_path + '/check' and event.get('decision') == 'UPLOAD' for event in protocol), 'Worker의 자동 후보 심사가 없습니다.')
        require(any(event['path'] == candidate_path + '/output' and event.get('status') == 201 for event in protocol), 'Worker의 자동 원본 제출이 없습니다.')
        require(any(event['path'] == candidate_path + '/adopt' and event.get('decision') == 'ACCEPTED' for event in protocol), 'Worker의 자동 후보 채택이 없습니다.')
        require(not any(event['path'].endswith('/start') for event in protocol), '재시작 뒤 새 렌더 시작 요청이 있었습니다.')
        self.summary['originalOutputSha256'] = source_hash
        self.summary['workerIdentity'] = {'originalId': source_worker_id, 'newId': rows[-1]['id'], 'sameName': True, 'sameWorkDirectory': True}
        self.summary['localJournalDiscarded'] = not directory.exists()
        self.summary['finalOutput'] = {key: output[0][key] for key in ('attempt_id', 'sha256', 'adopted_at')}
        restarted_log = self.scope.read_shared(self.root / (name + '-restarted.log')).decode('utf-8', errors='replace')
        require('"event":"worker_received"' not in restarted_log and '"event":"preparation_begin"' not in restarted_log, '재시작 Worker가 새 렌더 준비를 시작했습니다.')
        with self.image_lock: image_samples = [sample for sample in self.image_samples if sample['elapsedSeconds'] >= restart_time]
        require(len(image_samples) > 0, '재시작 뒤 실행 이미지 관측 표본이 없습니다.')
        observed_blenders = {process['pid'] for sample in image_samples for process in sample['processes'] if process['image'].lower() == 'blender.exe'}
        require(not observed_blenders, '재시작 이후 새로운 Blender를 관측했습니다.')
        self.summary['observedNoNewRender'] = {'databaseAttempts': len(after), 'startRequestsAfterRestart': 0,
            'protocolAndDatabaseEvidence': True, 'cpuSamplingAloneNotUsed': True, 'newRenderPreparationLogs': 0,
            'imageSampleCount': len(image_samples), 'observedBlenderPidsAfterRestart': sorted(observed_blenders)}
        self.summary['scenarios']['startup_reuse_after_expiry'] = 'PASS'

    def close(self):
        errors = []; deadline = time.monotonic() + 20
        self.cleanup_started = time.monotonic() - self.started
        self.summary['cleanupStartedElapsedSeconds'] = self.cleanup_started
        self.scope.cleanup_deadline = deadline
        try:
            self.stop_images.set(); self.image_thread.join(max(.01, min(5, deadline - time.monotonic())))
            if self.image_thread.is_alive(): errors.append(RuntimeError('실행 이미지 관측 스레드 종료를 확인하지 못했습니다.'))
            try: super().close()
            except Exception as failure: errors.append(failure)
            try: self.proxy.close(max(.01, min(5, deadline - time.monotonic()))); self.summary['proxyCleanup'] = 'CLOSED'
            except Exception as failure: errors.append(failure); self.summary['proxyCleanup'] = 'UNCONFIRMED'
        finally:
            self.summary['workerProtocol'] = self.proxy.snapshot()
            self.summary['proxyCleanupErrors'] = [str(failure) for failure in errors]
            write_json(self.root / 'summary.json', self.summary)
        if errors: raise ExceptionGroup('재시작 검증 관측기 정리에 실패했습니다.', errors)


def restart_budget(value):
    seconds = parse_budget(value)
    if seconds > 180: raise argparse.ArgumentTypeError('이번 재시작 검증은 최대 180초입니다.')
    return seconds


def main():
    if sys.flags.optimize: raise RuntimeError('Python -O로 검증을 실행할 수 없습니다.')
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True); parser.add_argument('--java', required=True); parser.add_argument('--blender', required=True)
    parser.add_argument('--db-container', default='rendergrid-issue-128-restart-postgres'); parser.add_argument('--db-port', type=int, default=15129)
    parser.add_argument('--budget-seconds', type=restart_budget, default=180); parser.add_argument('--execute-approved', action='store_true')
    args = parser.parse_args()
    if not args.execute_approved:
        print(json.dumps({'mode': 'dry-run', 'root': str(owned_root(args.root)), 'budgetSeconds': args.budget_seconds, 'scenario': 'one kill, same name/path restart after EXPIRED'}, ensure_ascii=False)); return
    run = RestartRun(args)
    try: run.run()
    except BaseException as failure:
        run.summary['failure'] = {'type': type(failure).__name__, 'message': str(failure), 'phase': run.phase}
        run.summary['scenarios']['incomplete'] = 'BLOCKED' if isinstance(failure, GateBlocked) or run.phase in ('SETUP', 'FAULT_GATE', 'FAULT_INJECTION') else 'FAIL'
        raise
    finally: run.close()


if __name__ == '__main__': main()
