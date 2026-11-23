"""실제 Linux Blender OOM 이후 Worker 생존과 서버의 메모리 예산 재배정을 검증한다.

권한이 필요한 private cgroup TEST 컨테이너만 사용한다. 운영 Compose는 변경하지 않는다.
전용 PostgreSQL은 호출자가 준비한다. 컨테이너는 검사 후 정지하며 원본 증거는 보존한다.
"""
from metadata_client import ensure_metadata
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import time
import urllib.error
import urllib.request
import zipfile

REPOSITORY = Path(__file__).resolve().parents[1]


def command(*args, timeout=90):
    result = subprocess.run(args, capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=timeout)
    if result.returncode:
        # 명령에는 인증 환경 변수가 포함될 수 있으므로 실패 출력만 보관한다.
        raise RuntimeError(result.stdout[-2000:] + result.stderr[-2000:])
    return result.stdout.strip()


class Verification:
    def __init__(self, args):
        self.args = args
        self.root = args.root.resolve()
        self.root.mkdir(parents=True, exist_ok=False)
        self.token = secrets.token_urlsafe(32)
        self.prefix = 'rendergrid-issue-107-' + self.root.name
        self.network = self.prefix
        self.containers = []
        self.results = {'scope': 'actual-linux-cgroup-blender-http', 'cases': [], 'modes': [],
                        'testOnlyPrivilegedPrivateCgroup': True}
        self.base = f'http://127.0.0.1:{args.server_port}'
        source = Path(__file__).read_bytes()
        (self.root / 'verification-tool.py').write_bytes(source)
        self.results['toolSha256'] = hashlib.sha256(source).hexdigest()
        for name, artifact in [('server', next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))),
                               ('worker', next((REPOSITORY / 'worker/build/install/worker/lib').glob('worker-*.jar')))]:
            self.results[name + 'JarSha256'] = hashlib.sha256(artifact.read_bytes()).hexdigest()

    def docker(self, *args):
        return command('docker', *args)

    def run_container(self, name, options, image_args):
        name = self.prefix + '-' + name
        self.docker('run', '-d', '--name', name, '--network', self.network,
                    '--label', 'io.rendergrid.issue=107', '--label', 'com.docker.compose.project=rendergrid-issue-107',
                    *options, *image_args)
        self.containers.append(name)
        return name

    def http(self, path, data=None, expected=200, method=None, headers=None):
        request_headers = {'Authorization': 'Bearer ' + self.token, **(headers or {})}
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data).encode()
            request_headers['Content-Type'] = 'application/json'
        request = urllib.request.Request(self.base + path, data, request_headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=65) as response:
                status, payload = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, payload = error.code, error.read()
        if expected is not None:
            assert status == expected, (path, status, payload[:300])
        return json.loads(payload) if payload[:1] in (b'{', b'[') else payload

    def wait(self, check, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            result = check()
            if result:
                return result
            time.sleep(0.25)
        raise TimeoutError('검증 조건을 제한 시간 안에 확인하지 못했습니다.')

    def api(self, path, *args, **kwargs):
        return self.http('/api/v1' + path, *args, **kwargs)

    def worker(self, mode, suffix, limit):
        return self.run_container(mode.lower() + suffix, ['--privileged', '--cgroupns', 'private',
            '--memory', '2g', '--memory-swap', '2g', '--cpus', '3',
            '--mount', f'type=bind,source={REPOSITORY / "worker/build/install/worker/lib"},target=/app/lib,readonly',
            '--mount', f'type=bind,source={REPOSITORY / "scripts/start_memory_isolated_worker.sh"},target=/start-memory.sh,readonly',
            '-e', 'SERVER_URL=http://server:8080', '-e', 'INTERNAL_API_TOKEN=' + self.token,
            '-e', 'WORKER_NAME=' + mode + suffix, '-e', 'WORKER_WORK_DIRECTORY=/work',
            '-e', 'WORKER_HEARTBEAT_INTERVAL_SECONDS=2', '-e', 'WORKER_ASSIGNMENT_MODE=' + mode,
            '-e', 'WORKER_MEMORY_ISOLATION=CGROUP_V2', '-e', 'WORKER_CGROUP_ROOT=/sys/fs/cgroup',
            '-e', f'BLENDER_MEMORY_LIMIT_BYTES={limit}', '-e', 'WORKER_MEMORY_RESERVE_BYTES=402653184',
            '--entrypoint', '/bin/sh'], [self.args.image, '/start-memory.sh', 'java', '-Xmx192m', '-cp', '/app/lib/*',
                                        'io.rendergrid.worker.WorkerApplication'])

    def start_server(self, mode):
        schema = "rg_memory_" + mode.lower() + "_" + hashlib.sha256(self.prefix.encode()).hexdigest()[:8]
        jar = next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))
        return self.run_container(mode.lower() + '-server', ['--network-alias', 'server', '--memory', '1536m', '--cpus', '2',
            '-p', f'127.0.0.1:{self.args.server_port}:8080',
            '--mount', f'type=bind,source={jar},target=/app/server.jar,readonly',
            '--mount', f'type=bind,source={self.root},target=/evidence',
            '--mount', f'type=bind,source={REPOSITORY / "scripts/result_recovery_fixture.py"},target=/fixture.py,readonly',
            '-e', 'SERVER_BIND_ADDRESS=0.0.0.0', '-e', 'DB_URL=jdbc:postgresql://' + self.args.db_container + ':5432/rendergrid',
            '-e', 'DB_USERNAME=rendergrid', '-e', 'DB_PASSWORD=' + self.args.db_password,
            '-e', 'INTERNAL_API_TOKEN=' + self.token,
            '-e', 'SPRING_DATASOURCE_HIKARI_SCHEMA=' + schema, '-e', 'SPRING_FLYWAY_DEFAULT_SCHEMA=' + schema,
            '-e', 'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA=' + schema,
            '-e', 'PROJECTS_DIRECTORY=/evidence/' + mode + '/projects', '-e', 'OUTPUTS_DIRECTORY=/evidence/' + mode + '/outputs',
            '-e', 'ANALYSIS_DIRECTORY=/evidence/' + mode + '/analysis',
            '-e', 'RENDERGRID_SCHEDULER_ASSIGNMENT_MODE=' + mode,
            '-e', 'RENDERGRID_WORKER_TEST_LONG_POLL_ENABLED=true', '--entrypoint', 'java'],
            [self.args.image, '-Xmx512m', '-jar', '/app/server.jar'])

    def healthy(self):
        try:
            return self.http('/actuator/health', expected=None).get('status') == 'UP'
        except OSError:
            return False

    def job(self, project, blend):
        ensure_metadata(self.base, project, blend)
        return self.api('/jobs', {'projectId': project, 'blendFile': blend, 'sceneName': '검증 Scene',
                                 'startFrame': 1, 'endFrame': 1}, expected=201)['jobId']

    def status(self, job, expected):
        return self.api(f'/jobs/{job}')['status'] == expected

    def evidence(self, job):
        tasks = self.api(f'/jobs/{job}/tasks')['items']
        return {'job': self.api(f'/jobs/{job}'), 'tasks': tasks,
                'attempts': [self.api(f'/jobs/{job}/tasks/{task["id"]}/attempts')['items'] for task in tasks]}

    def render_pids(self, container):
        return self.docker('exec', container, '/bin/sh', '-c',
                           'for group in /sys/fs/cgroup/attempt-*/cgroup.procs; do '
                           'test -f "$group" && cat "$group"; done; true')

    def execute(self):
        self.docker('network', 'create', '--label', 'io.rendergrid.issue=107',
                    *(['--subnet', self.args.network_subnet] if self.args.network_subnet else []), self.network)
        self.docker('network', 'connect', self.network, self.args.db_container)
        for mode in self.args.modes:
            server = self.start_server(mode)
            self.wait(self.healthy, 90)
            if not (self.root / 'fixture.zip').exists():
                self.docker('exec', server, '/opt/blender/blender', '--background', '--factory-startup',
                            '--python-exit-code', '20', '--python', '/fixture.py', '--', '/evidence/fixture')
                expression = ("import bpy; bpy.ops.wm.open_mainfile(filepath='/evidence/fixture/fast.blend'); "
                              "s=bpy.context.scene; s.render.resolution_x=1024; s.render.resolution_y=1024; "
                              "s.cycles.samples=1; s.cycles.use_adaptive_sampling=False; "
                              "bpy.ops.wm.save_as_mainfile(filepath='/evidence/fixture/memory.blend')")
                self.docker('exec', server, '/opt/blender/blender', '--background', '--factory-startup',
                            '--python-exit-code', '20', '--python-expr', expression)
                with zipfile.ZipFile(self.root / 'fixture.zip', 'w', zipfile.ZIP_DEFLATED) as archive:
                    for name in ('fast.blend', 'slow.blend', 'memory.blend'):
                        archive.write(self.root / 'fixture' / name, name)
            archive = (self.root / 'fixture.zip').read_bytes()
            boundary = 'issue107-upload'
            body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.zip"\r\n'
                    'Content-Type: application/zip\r\n\r\n').encode() + archive + f'\r\n--{boundary}--\r\n'.encode()
            project = self.api('/projects', body, expected=201,
                               headers={'Content-Type': f'multipart/form-data; boundary={boundary}'})['id']
            invalid = self.worker(mode, '-invalid-budget', 2147483648)
            self.wait(lambda: self.docker('inspect', '--format', '{{.State.Running}}', invalid) == 'false')
            assert self.docker('inspect', '--format', '{{.State.ExitCode}}', invalid) != '0'
            assert not any(w['name'] == mode + '-invalid-budget' for w in self.api('/workers'))
            self.results['cases'].append({'mode': mode, 'invalidBudgetRejectedBeforeRegistration': True})
            small = self.worker(mode, '-small', 402653184)
            self.wait(lambda: any(w['name'] == mode + '-small' and w['availableSlots'] == 1 for w in self.api('/workers')))
            failed = self.job(project, 'memory.blend')
            self.wait(lambda: self.status(failed, 'FAILED'))
            snapshot = self.evidence(failed)
            attempts = snapshot['attempts'][0]
            assert len(attempts) == 1 and attempts[0]['failureReason'] == 'MEMORY_LIMIT_EXCEEDED', attempts
            assert attempts[0]['memoryUsage']['oomCount'] > 0 and attempts[0]['memoryUsage']['oomKillCount'] > 0
            worker_before = next(w for w in self.api('/workers') if w['name'] == mode + '-small')
            healthy_job = self.job(project, 'fast.blend')
            self.wait(lambda: self.status(healthy_job, 'COMPLETED'))
            worker_after = next(w for w in self.api('/workers') if w['id'] == worker_before['id'])
            assert worker_after['lastHeartbeatAt'] > worker_before['lastHeartbeatAt']
            assert self.docker('inspect', '--format', '{{.State.Running}}', small) == 'true'
            self.results['cases'].append({'mode': mode, 'noLarger': snapshot, 'nextHealthyJob': self.evidence(healthy_job),
                                          'heartbeatContinued': True, 'workerSurvived': True})
            # 첫 실패를 확인한 뒤 대용량 Worker를 추가해 수동 복구 경로를 검증한다.
            large = self.worker(mode, '-large', 1610612736)
            self.wait(lambda: any(w['name'] == mode + '-large' and w['availableSlots'] == 1 for w in self.api('/workers')))
            self.api(f'/jobs/{failed}/retry', {}, expected=202)
            def repaired():
                state = self.api(f'/jobs/{failed}')['status']
                assert state != 'FAILED', '복구 Worker에서도 실패했습니다. Attempt 증거를 확인해야 합니다.'
                return state == 'COMPLETED'
            self.wait(repaired, 180)
            recovered = self.evidence(failed)
            assert len(recovered['attempts'][0]) == 2
            assert recovered['attempts'][0][0]['workerId'] != worker_before['id']
            self.results['cases'][-1]['manualRepair'] = recovered
            self.docker('stop', '-t', '15', small)
            # OOM이 아닌 강제 종료와 사용자 취소가 메모리 실패로 분류되지 않는지 실제 프로세스로 검사한다.
            killed = self.job(project, 'slow.blend')
            self.wait(lambda: self.render_pids(large))
            self.docker('exec', large, '/bin/sh', '-c',
                        'for group in /sys/fs/cgroup/attempt-*/cgroup.procs; do '
                        'test -f "$group" || continue; for pid in $(cat "$group"); do kill -9 "$pid"; done; done')
            self.wait(lambda: any(a['status'] == 'FAILED' for a in self.evidence(killed)['attempts'][0]))
            kill_snapshot = self.evidence(killed)
            assert kill_snapshot['attempts'][0][0]['failureReason'] == 'RENDER_ERROR'
            assert kill_snapshot['attempts'][0][0]['memoryUsage']['oomCount'] == 0
            assert kill_snapshot['tasks'][0]['minimumRenderBudgetBytes'] is None
            self.api(f'/jobs/{killed}/cancel', {}, expected=202)
            self.wait(lambda: self.status(killed, 'CANCELLED'))
            cancelled = self.job(project, 'slow.blend')
            self.wait(lambda: self.render_pids(large))
            self.api(f'/jobs/{cancelled}/cancel', {}, expected=202)
            self.wait(lambda: self.status(cancelled, 'CANCELLED'))
            cancel_snapshot = self.evidence(cancelled)
            assert cancel_snapshot['attempts'][0][0]['status'] == 'CANCELLED'
            assert cancel_snapshot['attempts'][0][0]['failureReason'] != 'MEMORY_LIMIT_EXCEEDED'
            assert cancel_snapshot['tasks'][0]['minimumRenderBudgetBytes'] is None
            # 취소 확정 뒤 로컬 저널 삭제는 기존 계약이다. 이미 삭제한 report.json을 다시 요구하지 않는다.
            self.results['cases'][-1]['plainKill'] = kill_snapshot
            self.results['cases'][-1]['cancellation'] = cancel_snapshot
            self.results['modes'].append(mode)
            self.docker('stop', '-t', '15', large, server)
        self.results['inputSha256'] = hashlib.sha256((self.root / 'fixture.zip').read_bytes()).hexdigest()

    def close(self):
        for container in self.containers:
            (self.root / (container + '.log')).write_text(self.docker('logs', container), encoding='utf-8')
            self.docker('stop', '-t', '15', container)
        self.results['finishedAt'] = datetime.now(timezone.utc).isoformat()
        (self.root / 'summary.json').write_text(json.dumps(self.results, ensure_ascii=False, indent=2), encoding='utf-8')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--image', required=True)
    parser.add_argument('--network-subnet')
    parser.add_argument('--modes', nargs='+', choices=['PULL', 'CENTRAL_LONG_POLL'], default=['PULL', 'CENTRAL_LONG_POLL'])
    parser.add_argument('--db-container', required=True)
    parser.add_argument('--db-password', required=True)
    parser.add_argument('--server-port', type=int, default=15448)
    verification = Verification(parser.parse_args())
    try:
        verification.execute()
    finally:
        verification.close()


if __name__ == '__main__':
    main()
