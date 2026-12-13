"""실제 재할당 실행과 이전 완성 결과의 채택을 두 순서로 한 번씩 검증한다."""
import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import zipfile

from verify_blender_recovery_e2e import Run, GateBlocked, require, render_events, parse_budget, owned_root, write_json
from verify_worker_restart_reuse import RestartRun
from harness_initialization import initialization_safe


REPOSITORY = Path(__file__).resolve().parents[1]
MANAGEMENT = REPOSITORY / 'data/issue128-race-management'
MANAGEMENT_KIND = 'rendergrid-attempt-adoption-race'


def resolve_management_file(checkout=None, requested=None):
    """체크아웃 깊이와 무관하게 해당 체크아웃의 전용 data 영역만 사용한다."""
    checkout = Path(checkout or REPOSITORY).resolve()
    area = checkout / 'data/issue128-race-management'
    path = Path(requested) if requested is not None else area / 'status.json'
    if not path.is_absolute(): path = checkout / path
    for candidate in (checkout / 'data', area, path):
        if candidate.is_symlink() or getattr(candidate, 'is_junction', lambda: False)():
            raise GateBlocked('관리 기록에 심볼릭 링크나 junction을 사용할 수 없습니다.')
    if path.resolve().parent != area or path.suffix != '.json':
        raise GateBlocked('관리 기록은 현재 체크아웃의 전용 관리 디렉터리 안 JSON 파일이어야 합니다.')
    return path.resolve()


def read_management(path):
    state = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(state, dict) or state.get('harness') != MANAGEMENT_KIND:
        raise GateBlocked('다른 용도의 파일을 관리 기록으로 덮어쓸 수 없습니다.')
    return state


def record_management(*, path=None, **values):
    path = resolve_management_file(requested=path)
    state = read_management(path)
    state.update(values, updatedUtc=datetime.now(timezone.utc).isoformat())
    descriptor, staged_name = tempfile.mkstemp(prefix='status-', suffix='.tmp', dir=path.parent)
    staged = Path(staged_name)
    try:
        with os.fdopen(descriptor, 'w', encoding='utf-8') as output:
            json.dump(state, output, ensure_ascii=False, indent=2)
            output.flush(); os.fsync(output.fileno())
        os.replace(staged, path)
    except BaseException as failure:
        try: staged.unlink(missing_ok=True)
        except BaseException as cleanup_failure:
            raise BaseExceptionGroup('관리 기록 쓰기와 임시 파일 정리에 실패했습니다.', [failure, cleanup_failure]) from failure
        raise


def prepare_management(path):
    """Job·스레드·proxy 생성 전에 관리 파일의 소유·읽기·쓰기와 중복 실행을 확인한다."""
    path = resolve_management_file(requested=path)
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        with path.open('x', encoding='utf-8') as output:
            json.dump({'harness': MANAGEMENT_KIND, 'activeRun': None, 'status': 'initialized'}, output)
            output.flush(); os.fsync(output.fileno())
    except FileExistsError: pass
    state = read_management(path)
    if state.get('activeRun') is not None or state.get('status') == 'actual-running':
        raise GateBlocked('관리 기록에 진행 중인 실행이 있습니다. 중복으로 시작하지 않습니다.')
    record_management(path=path, preflightCheckedUtc=datetime.now(timezone.utc).isoformat())
    return path


def verify_owner(case, rows, output, old_id, replacement_id):
    require(len(rows) == 2 and len(output) == 1, 'Attempt 또는 확정 출력 개수가 다릅니다.')
    old = next(row for row in rows if row['id'] == old_id)
    replacement = next(row for row in rows if row['id'] == replacement_id)
    require(old['status'] == 'EXPIRED' and old['task_status'] == 'COMPLETED', '이전 실행 이력 또는 Task 완료가 다릅니다.')
    require(old['current_attempt_id'] == replacement_id, '현재 실행 참조가 재할당 Attempt와 다릅니다.')
    if case == 'A':
        require(output[0]['attempt_id'] == old_id and output[0]['adopted_at'] is not None, '이전 결과가 채택되지 않았습니다.')
        require(replacement['status'] == 'EXPIRED' and replacement['stop_reason'] == 'RESULT_SUPERSEDED', '대체 실행 권한이 회수되지 않았습니다.')
        require(replacement['stop_confirmed_at'] is not None and replacement['execution_stopped_at'] is not None, '대체 실행의 실제 중단 확인이 없습니다.')
    else:
        require(replacement['status'] == 'COMPLETED' and output[0]['attempt_id'] == replacement_id
                and output[0]['adopted_at'] is None, '이미 확정한 대체 결과가 변경됐습니다.')


class AdoptionRaceRun(RestartRun):
    expected_db_project = 'rendergrid-issue-128-race'

    @initialization_safe
    def __init__(self, args):
        super().__init__(args)
        self.management_file = args.management_file
        self.active_names = {'worker-a': 'worker-a', 'worker-b': 'worker-b'}
        self.generations = {'worker-a': 0, 'worker-b': 0}
        self.summary.update(scope='actual-reassigned-attempt-versus-old-result',
            cases={case: {'verdict': 'NOT TESTED'} for case in ('A', 'B')}, diagnostics=[], faultInjectionCount=0, restartCount=0)

    def snapshot_state(self, job):
        return self.rows(f'''SELECT a.id,a.worker_id,a.status,a.assigned_at,a.started_at,a.finished_at,
            a.lease_expires_at,a.execution_stopped_at,a.stop_requested_at,a.stop_confirmed_at,a.stop_reason,
            t.status AS task_status,t.current_attempt_id,t.retry_count,t.retry_available_at
            FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE t.job_id={job} ORDER BY a.id''')

    def output_state(self, job):
        return self.rows(f'''SELECT o.attempt_id,o.sha256,o.adopted_at,o.storage_path,o.file_size
            FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id={job}''')

    def rendering(self, job, target=None):
        samples = {}
        def observe():
            rows = self.snapshot_state(job)
            for slot, process_name in self.active_names.items():
                for journal in (self.root / slot / 'result-recovery').glob('*/submission.json'):
                    try: entry = json.loads(self.scope.read_shared(journal).decode('utf-8'))
                    except FileNotFoundError: continue
                    attempt_id = entry['task']['attemptId']
                    if target is not None and attempt_id != target: continue
                    if entry['phase'] != 'RENDERING' or not entry.get('processId'): continue
                    if not any(row['id'] == attempt_id and row['status'] == 'RUNNING' for row in rows): continue
                    for log in journal.parent.rglob('blender.log'):
                        events = render_events(self.scope.read_shared(log).decode('utf-8', errors='replace'))
                        if 'render_begin' not in events or 'render_end' in events: continue
                        identity = self.scope.inspect_pid(entry['processId'])
                        require(Path(identity['image']).resolve() == Path(self.args.blender).resolve(), '실행 이미지가 Blender와 다릅니다.')
                        require(identity['cpuMask'].bit_count() == 1, 'Blender CPU 제한이 다릅니다.')
                        epoch = identity['creationFileTime'] / 10_000_000 - 11644473600
                        require(abs(epoch - datetime.fromisoformat(entry['processStartedAt'].replace('Z', '+00:00')).timestamp()) <= .002, 'Blender 시작 정보가 저널과 다릅니다.')
                        if attempt_id not in samples:
                            handle = self.scope.observe_pid(entry['processId'], identity)
                            samples[attempt_id] = handle, self.scope.cpu_seconds(handle), time.monotonic()
                            continue
                        handle, first_cpu, first_wall = samples[attempt_id]
                        cpu_delta, wall_delta = self.scope.cpu_seconds(handle) - first_cpu, time.monotonic() - first_wall
                        if cpu_delta < 1 or wall_delta < 1: continue
                        self.event('race_render_gate', attemptId=attempt_id, worker=slot, processName=process_name,
                                   blenderPid=entry['processId'], cpuDeltaSeconds=cpu_delta, wallDeltaSeconds=wall_delta)
                        return slot, process_name, entry, journal.parent, handle, log
            return None
        return self.wait(observe, 25)

    def terminate_original(self, case, job):
        self.phase = 'FAULT_GATE'
        slot, name, entry, directory, handle, log = self.rendering(job)
        self.phase = 'FAULT_INJECTION'
        require(self.summary['faultInjectionCount'] < 2, '승인된 장애 주입 횟수를 초과했습니다.')
        info = json.loads(self.command('docker', 'inspect', self.args.db_container))[0]
        require(info['Id'] == self.db_identity, '장애 주입 전 DB 소유권이 다릅니다.')
        self.event('race_crash_requested', case=case, worker=slot, attemptId=entry['task']['attemptId'])
        self.scope.kill_owned(self.processes[name], self.identities[name], self.args.java, str(self.root),
            self.started + self.budget - time.monotonic(), pre_kill=lambda: require(not self.scope.exited(handle)
            and 'render_end' not in render_events(self.scope.read_shared(log).decode('utf-8', errors='replace')), '렌더가 끝나 장애 주입을 중단합니다.'))
        self.summary['faultInjectionCount'] += 1
        record_management(path=self.management_file, status='actual-running', faultInjectionCount=self.summary['faultInjectionCount'], currentCase=case)
        self.event('race_original_java_terminated', case=case, worker=slot, pid=self.processes[name].pid)
        self.phase = 'RECOVERY'
        self.wait(lambda: self.scope.exited(handle) and entry['processId'] not in self.scope.members(), 25)
        private = self.root / ('private-case-' + case); private.mkdir()
        for file in (directory / 'submission.json', directory / 'execution.json', directory / 'output/result.png', log):
            require(file.is_file(), '이전 실행의 완성 결과 또는 진단이 없습니다.')
            (private / file.name).write_bytes(self.scope.read_shared(file))
        diagnostic = json.loads((private / 'execution.json').read_text(encoding='utf-8'))
        require(diagnostic.get('failureReason') is None and diagnostic.get('frame') == 1
                and diagnostic.get('engine') == 'CYCLES' and diagnostic.get('device') == 'CPU', '성공 진단이 아닙니다.')
        self.event('race_old_file_ready', case=case, attemptId=entry['task']['attemptId'], sha256=hashlib.sha256((private / 'result.png').read_bytes()).hexdigest())
        return slot, entry, directory, private

    def restart_original(self, case, slot):
        prior = self.active_names[slot]
        env = self.private_environments[prior]
        self.generations[slot] += 1
        name = slot + '-generation-' + str(self.generations[slot])
        self.spawn(name, self.java() + ['-cp', str(Path(__file__).resolve().parents[1] / 'worker/build/install/worker/lib/*'),
                   'io.rendergrid.worker.WorkerApplication'], env, 1 if slot == 'worker-a' else 2)
        self.active_names[slot] = name
        self.summary['restartCount'] += 1
        record_management(path=self.management_file, restartCount=self.summary['restartCount'])
        self.event('race_java_restarted', case=case, worker=slot, pid=self.processes[name].pid)

    def diagnostic(self, case, entry, data, action, expected, expected_decision=None):
        # 자동 Worker 복구와 구분해, 이미 끝난 판정의 멱등성만 명시적으로 재요청한다.
        body = {'inputFingerprint': entry['task']['inputFingerprint'], 'executionRound': entry['task']['executionRound'],
                'fileFormat': 'PNG', 'fileSize': len(data), 'sha256': hashlib.sha256(data).hexdigest()}
        headers = {**self.auth, 'X-Recovery-Secret': entry['task']['recoverySecret']}
        if action == 'output':
            headers.update({'X-Input-Fingerprint': body['inputFingerprint'], 'X-Execution-Round': str(body['executionRound']),
                'X-Output-Format': 'PNG', 'X-Output-Size': str(len(data)), 'X-Output-Sha256': body['sha256'], 'Content-Type': 'application/octet-stream'})
        if action == 'stopped': headers['X-Recovery-Task-Id'] = str(entry['task']['taskId'])
        response = Run.api(self, f"/internal/attempts/{entry['task']['attemptId']}/candidate/{action}",
            data if action == 'output' else None if action == 'stopped' else body,
            method='PUT' if action == 'output' else 'POST', expected=expected, headers=headers)
        if expected_decision is not None: require(response['status'] == expected_decision, '진단 재요청 판정이 다릅니다.')
        event = {'case': case, 'actor': 'harness_diagnostic', 'action': action, 'httpStatus': expected}
        if expected == 409:
            require(response.get('code') == 'OUTPUT_CONFLICT', '후보 파일 거부의 오류 코드가 다릅니다.')
            event['errorCode'] = response['code']
        if expected_decision: event['decision'] = expected_decision
        self.summary['diagnostics'].append(event); self.event('race_diagnostic', **event)

    def download(self, case, job):
        data = self.api(f'/jobs/{job}/outputs/1/download')
        archive = self.api(f'/jobs/{job}/outputs/download')
        (self.root / ('download-' + case + '.png')).write_bytes(data)
        (self.root / ('download-' + case + '.zip')).write_bytes(archive)
        with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
            require(zipped.namelist() == [f'Race{case}.0001.png'] and zipped.read(zipped.namelist()[0]) == data, 'ZIP 결과와 개별 결과가 다릅니다.')
        output = self.output_state(job)
        require(len(output) == 1, '확정 결과가 하나가 아닙니다.')
        stored = (self.root / 'outputs' / output[0]['storage_path']).resolve()
        require((self.root / 'outputs').resolve() in stored.parents, '결과 파일이 전용 경로 밖입니다.')
        require(stored.read_bytes() == data, '서버 원본과 다운로드 바이트가 다릅니다.')
        return data, output

    def run_case(self, case):
        job = self.job('Slow PNG', 1, 1, 'Race' + case)
        case_data = self.summary['cases'][case] = {'verdict': 'NOT TESTED', 'phase': 'running', 'jobId': job}
        slot, entry, directory, private = self.terminate_original(case, job)
        old_id = entry['task']['attemptId']; old_data = (private / 'result.png').read_bytes()
        case_data.update(oldAttemptId=old_id, oldSha256=hashlib.sha256(old_data).hexdigest())
        def replacement():
            rows = self.snapshot_state(job)
            return next((row for row in rows if row['id'] != old_id), None)
        new = self.wait(replacement, 100)
        case_data['replacementAttemptId'] = new['id']
        self.event('race_replacement_assigned', case=case, attemptId=new['id'], status=new['status'])
        if case == 'A':
            replacement_render = self.rendering(job, new['id'])
            before = self.snapshot_state(job)
            require(any(row['id'] == new['id'] and row['status'] == 'RUNNING' for row in before), '활성 대체 실행 창을 놓쳤습니다.')
            case_data['beforeRestart'] = before
            self.restart_original(case, slot)
            self.completed(job, 25)
            self.wait(lambda: any(row['id'] == new['id'] and row['stop_confirmed_at'] is not None for row in self.snapshot_state(job)), 25)
            self.wait(lambda: self.scope.exited(replacement_render[4]) and replacement_render[2]['processId'] not in self.scope.members(), 10)
            self.event('race_replacement_physical_stop', case=case, attemptId=new['id'], blenderPid=replacement_render[2]['processId'])
        else:
            self.completed(job, 30)
            before = self.snapshot_state(job)
            case_data['beforeRestart'] = before
            winning_before, output_before = self.download(case, job)
            self.restart_original(case, slot)
        self.wait(lambda: not directory.exists(), 15)
        after = self.snapshot_state(job)
        case_data['afterRecovery'] = after
        winning, output = self.download(case, job)
        case_data['outputObserved'] = [{k: row[k] for k in ('attempt_id', 'sha256', 'adopted_at', 'file_size')} for row in output]
        if case == 'A' and output[0]['attempt_id'] == new['id']:
            raise GateBlocked('이전 후보 채택 전에 대체 실행의 성공이 먼저 확정됐습니다. 경쟁 창을 반복하지 않습니다.')
        verify_owner(case, after, output, old_id, new['id'])
        if case == 'A': require(winning == old_data, '채택한 이전 파일 바이트가 다릅니다.')
        else: require(winning == winning_before and output == output_before, '확정 성공 결과가 재시작 후 바뀌었습니다.')
        decision = 'ACCEPTED' if case == 'A' else 'ALREADY_COMPLETED'
        for action in ('check', 'adopt'): self.diagnostic(case, entry, old_data, action, 200, decision)
        stopped_before = next(row['execution_stopped_at'] for row in after if row['id'] == old_id)
        self.diagnostic(case, entry, old_data, 'stopped', 204)
        self.diagnostic(case, entry, old_data, 'output', 409)
        require(next(row['execution_stopped_at'] for row in self.snapshot_state(job) if row['id'] == old_id) == stopped_before, '중복 종료 보고가 최초 시각을 바꿨습니다.')
        for attempt_id, worker_id, expired in ((old_id, entry['workerId'], True), (new['id'], new['worker_id'], case == 'A')):
            normal_headers = {**self.auth, 'X-Worker-Id': str(worker_id)}
            for action in ('output', 'complete'):
                expected = 409 if expired else 201 if action == 'output' else 200
                response = Run.api(self, f'/internal/attempts/{attempt_id}/{action}', winning if action == 'output' else {'fileFormat': 'PNG'},
                    method='PUT' if action == 'output' else 'POST', expected=expected,
                    headers={**normal_headers, 'Content-Type': 'application/octet-stream'} if action == 'output' else normal_headers)
                event = {'case': case, 'actor': 'harness_diagnostic', 'attemptId': attempt_id, 'action': 'normal_' + action, 'httpStatus': expected}
                if expired:
                    require(response.get('code') == 'TASK_OWNERSHIP_INVALID', '지연 일반 제출 거부의 오류 코드가 다릅니다.')
                    event['errorCode'] = response['code']
                self.summary['diagnostics'].append(event); self.event('race_diagnostic', **event)
        final_data, final_output = self.download(case, job)
        require(final_data == winning and final_output == output, '중복·지연 요청이 확정 결과를 바꿨습니다.')
        candidate = f'/api/v1/internal/attempts/{old_id}/candidate/'
        observed = [event for event in self.proxy.snapshot() if event['path'].startswith(candidate)]
        require(any(event.get('decision') == ('UPLOAD' if case == 'A' else 'ALREADY_COMPLETED') for event in observed), 'Worker 자동 후보 판정 근거가 없습니다.')
        if case == 'A': require(any(event.get('decision') == 'ACCEPTED' and event['path'].endswith('/adopt') for event in observed), '자동 채택 근거가 없습니다.')
        self.summary['cases'][case] = {'verdict': 'PASS', 'jobId': job, 'oldAttemptId': old_id, 'replacementAttemptId': new['id'],
            'beforeRestart': before, 'afterRecovery': after, 'finalAttempts': self.snapshot_state(job),
            'finalOutput': {k: output[0][k] for k in ('attempt_id', 'sha256', 'adopted_at', 'file_size')},
            'oldSha256': hashlib.sha256(old_data).hexdigest(), 'winnerSha256': hashlib.sha256(winning).hexdigest(),
            'sameBytes': old_data == winning, 'automaticProtocol': observed}
        self.event('race_case_pass', case=case)

    def run(self):
        self.start()
        for case in ('A', 'B'):
            if case == 'B' and self.started + self.budget - time.monotonic() < 110:
                self.summary['cases']['B'] = {'verdict': 'NOT TESTED', 'reason': '남은 시간 예산이 부족합니다.'}; break
            self.current_case = case
            self.phase = 'EXECUTION'; record_management(path=self.management_file, currentCase=case)
            self.run_case(case)
        dump = self.command('docker', 'exec', self.db_identity, 'pg_dump', '-U', 'rendergrid', '-d', 'rendergrid',
                            '--no-owner', '--no-privileges', '--schema=' + self.schema)
        require('PostgreSQL database dump complete' in dump, 'DB 덤프 완료 표시가 없습니다.')
        (self.root / 'database.sql').write_text(dump, encoding='utf-8')
        self.summary['databaseDump'] = {'complete': True, 'bytes': (self.root / 'database.sql').stat().st_size,
                                      'sha256': hashlib.sha256((self.root / 'database.sql').read_bytes()).hexdigest()}

    def close(self):
        deadline = time.monotonic() + 20; errors = []
        self.cleanup_started = time.monotonic() - self.started
        self.summary['cleanupStartedElapsedSeconds'] = self.cleanup_started
        self.scope.cleanup_deadline = deadline
        if hasattr(self, 'db_identity') and 'databaseDump' not in self.summary:
            try:
                backup = subprocess.run(['docker', 'exec', self.db_identity, 'pg_dump', '-U', 'rendergrid', '-d', 'rendergrid',
                    '--no-owner', '--no-privileges', '--schema=' + self.schema], capture_output=True,
                    timeout=max(.1, min(3, deadline - time.monotonic())), check=True)
                require(b'PostgreSQL database dump complete' in backup.stdout, '실패 시점 DB 덤프 완료 표시가 없습니다.')
                (self.root / 'database.sql').write_bytes(backup.stdout)
                self.summary['databaseDump'] = {'complete': True, 'failureTimeSnapshot': True,
                    'bytes': len(backup.stdout), 'sha256': hashlib.sha256(backup.stdout).hexdigest()}
            except Exception as failure: errors.append(failure)
        self.stop_images.set(); self.image_thread.join(max(.01, min(3, deadline - time.monotonic())))
        if self.image_thread.is_alive(): errors.append(RuntimeError('실행 이미지 관측 스레드가 남았습니다.'))
        try: Run.close(self)
        except Exception as failure: errors.append(failure)
        try:
            self.proxy.close(max(.01, min(4, deadline - time.monotonic())))
            self.summary['proxyCleanup'] = 'CLOSED'
        except Exception as failure: errors.append(failure); self.summary['proxyCleanup'] = 'UNCONFIRMED'
        try:
            with self.image_lock: samples = list(self.image_samples)
            write_json(self.root / 'process-image-samples.json', samples)
            if hasattr(self, 'db_identity'):
                remaining = max(.1, min(8, deadline - time.monotonic()))
                logs = subprocess.run(['docker', 'logs', self.db_identity], capture_output=True, timeout=remaining, check=True)
                (self.root / 'postgres.log').write_bytes(logs.stdout + logs.stderr)
                subprocess.run(['docker', 'stop', '--time', '2', self.db_identity], capture_output=True,
                               timeout=max(.1, deadline - time.monotonic()), check=True)
                state = subprocess.check_output(['docker', 'inspect', '--format', '{{.State.Running}}', self.db_identity],
                                                timeout=max(.1, deadline - time.monotonic()))
                require(state.strip() == b'false', '전용 DB 중지를 확인하지 못했습니다.')
                self.summary['dbCleanup'] = 'STOPPED'
        except Exception as failure: errors.append(failure); self.summary['dbCleanup'] = 'UNCONFIRMED'
        self.summary['totalIncludingCleanupSeconds'] = time.monotonic() - self.started
        self.summary['workerProtocol'] = self.proxy.snapshot()
        self.summary['finalCleanupErrors'] = [str(error) for error in errors]
        write_json(self.root / 'summary.json', self.summary)
        if errors: raise ExceptionGroup('경합 검증 자원 정리에 실패했습니다.', errors)


def execute(args):
    args.management_file = prepare_management(resolve_management_file(requested=args.management_file))
    run = None
    errors = []
    try:
        run = AdoptionRaceRun(args)
        # 생성 이후의 관리 기록 실패도 반드시 아래 finally의 소유 자원 정리를 거친다.
        record_management(path=args.management_file, status='actual-running', activeRun=str(args.root), faultInjectionCount=0)
        run.run()
    except BaseException as failure:
        errors.append(failure)
        if run is not None:
            run.summary['failure'] = {'type': type(failure).__name__, 'message': str(failure), 'phase': run.phase}
            run.summary['scenarios']['incomplete'] = 'BLOCKED' if isinstance(failure, (GateBlocked, TimeoutError)) else 'FAIL'
            if hasattr(run, 'current_case'):
                run.summary['cases'].setdefault(run.current_case, {})['verdict'] = run.summary['scenarios']['incomplete']
    finally:
        if run is not None:
            try: run.close()
            except BaseException as failure: errors.append(failure)
            try:
                record_management(path=args.management_file, status='actual-finished-needs-report',
                    faultInjectionCount=run.summary['faultInjectionCount'], restartCount=run.summary['restartCount'], activeRun=None)
            except BaseException as failure: errors.append(failure)
    if len(errors) == 1: raise errors[0]
    if errors: raise BaseExceptionGroup('경합 검증 실패와 후속 정리·기록 실패를 함께 보존합니다.', errors)


def main():
    if sys.flags.optimize: raise RuntimeError('Python -O는 검증을 생략하므로 허용하지 않습니다.')
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True); parser.add_argument('--java', required=True); parser.add_argument('--blender', required=True)
    parser.add_argument('--db-container', default='rendergrid-issue-128-race-postgres'); parser.add_argument('--db-port', type=int, default=15130)
    parser.add_argument('--management-file', type=Path)
    parser.add_argument('--budget-seconds', type=parse_budget, default=300); parser.add_argument('--execute-approved', action='store_true')
    args = parser.parse_args()
    if not args.execute_approved:
        print(json.dumps({'mode': 'dry-run', 'root': str(owned_root(args.root)), 'managementFile': str(resolve_management_file(requested=args.management_file)),
                          'budgetSeconds': args.budget_seconds, 'cases': ['A', 'B'], 'maxFaultInjections': 2})); return
    execute(args)


if __name__ == '__main__': main()
