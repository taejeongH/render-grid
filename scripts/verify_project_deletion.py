"""실제 서버·PostgreSQL·Worker·Blender로 Project 재사용과 실행·분석 중 삭제를 검증한다."""
import argparse
from concurrent.futures import ThreadPoolExecutor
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


def command(*args):
    result = subprocess.run(args, capture_output=True, text=True, encoding='utf-8', timeout=90)
    if result.returncode:
        raise RuntimeError(result.stdout[-2000:] + result.stderr[-2000:])
    return result.stdout.strip()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--image', required=True)
    parser.add_argument('--db-container', required=True)
    parser.add_argument('--db-password', required=True)
    parser.add_argument('--subnet', required=True)
    parser.add_argument('--port', type=int, default=15466)
    args = parser.parse_args()
    root = args.root.resolve(); root.mkdir(parents=True, exist_ok=False)
    prefix = 'rendergrid-issue-65-' + root.name
    token = secrets.token_urlsafe(32)
    base = f'http://127.0.0.1:{args.port}'
    containers = []
    evidence = {'scope': 'actual-http-postgres-worker-blender', 'passed': []}
    schema = 'rg65_' + hashlib.sha256(prefix.encode()).hexdigest()[:10]

    def docker(*values): return command('docker', *values)
    def http(path, data=None, method=None, expected=200, headers=None):
        request_headers = {'Authorization': 'Bearer ' + token, **(headers or {})}
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data).encode(); request_headers['Content-Type'] = 'application/json'
        try:
            with urllib.request.urlopen(urllib.request.Request(base + path, data, request_headers, method=method), timeout=65) as response:
                status, payload = response.status, response.read()
        except urllib.error.HTTPError as failure: status, payload = failure.code, failure.read()
        if expected is not None: assert status == expected, (path, status, payload[:200])
        return status, json.loads(payload) if payload[:1] in (b'{', b'[') else None

    def wait(check, timeout=90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            value = check()
            if value: return value
            time.sleep(.2)
        raise TimeoutError('Project 삭제 검증 조건이 제한 시간 안에 충족되지 않았습니다.')

    def run(name, options, image_args):
        name = prefix + '-' + name
        docker('run', '-d', '--name', name, '--network', prefix, '--label', 'io.rendergrid.issue=65',
               '--label', 'com.docker.compose.project=rendergrid-issue-65', *options, args.image, *image_args)
        containers.append(name)
        return name

    def server(name, delayed=False):
        jar = next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar'))
        name = run(name, ['--memory', '1536m', '--cpus', '2', '-p', f'127.0.0.1:{args.port}:8080',
                         '--network-alias', 'server', '--mount', f'type=bind,source={jar},target=/app/server.jar,readonly',
                         '--mount', f'type=bind,source={root},target=/evidence',
                         '--mount', f'type=bind,source={REPOSITORY / "scripts/result_recovery_fixture.py"},target=/fixture.py,readonly',
                         '-e', 'DB_URL=jdbc:postgresql://' + args.db_container + ':5432/rendergrid',
                         '-e', 'DB_USERNAME=rendergrid', '-e', 'DB_PASSWORD=' + args.db_password,
                         '-e', 'SPRING_DATASOURCE_HIKARI_SCHEMA=' + schema, '-e', 'SPRING_FLYWAY_DEFAULT_SCHEMA=' + schema,
                         '-e', 'SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA=' + schema,
                         '-e', 'INTERNAL_API_TOKEN=' + token, '-e', 'SERVER_BIND_ADDRESS=0.0.0.0',
                         '-e', 'PROJECTS_DIRECTORY=/evidence/projects', '-e', 'OUTPUTS_DIRECTORY=/evidence/outputs',
                         '-e', 'ANALYSIS_DIRECTORY=/evidence/analysis',
                         *(['-e', 'METADATA_ANALYSIS_SCRIPT_LOCATION=file:/evidence/delayed-analyze.py'] if delayed else []),
                         '--entrypoint', 'java'], ['-Xmx512m', '-jar', '/app/server.jar'])
        def ready():
            try: return http('/actuator/health', expected=None)[1].get('status') == 'UP'
            except OSError: return False
        wait(ready)
        return name

    def upload():
        boundary = 'issue65-upload'
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + (root / 'fixture.zip').read_bytes() + f'\r\n--{boundary}--\r\n'.encode()
        return http('/api/v1/projects', body, expected=201, headers={'Content-Type': 'multipart/form-data; boundary=' + boundary})[1]['id']
    def job(project, blend):
        return http('/api/v1/jobs', {'projectId': project, 'blendFile': blend, 'sceneName': '검증 Scene', 'startFrame': 1, 'endFrame': 1}, expected=201)[1]['jobId']
    def sql(value): return docker('exec', args.db_container, 'psql', '-U', 'rendergrid', '-d', 'rendergrid', '-XqAt', '-c', value)
    try:
        docker('network', 'create', '--label', 'io.rendergrid.issue=65', '--subnet', args.subnet, prefix)
        docker('network', 'connect', prefix, args.db_container)
        active_server = server('server')
        docker('exec', active_server, '/opt/blender/blender', '--background', '--factory-startup', '--python-exit-code', '20', '--python', '/fixture.py', '--', '/evidence/fixture')
        with zipfile.ZipFile(root / 'fixture.zip', 'w', zipfile.ZIP_DEFLATED) as archive:
            for file in ('fast.blend', 'slow.blend'): archive.write(root / 'fixture' / file, file)
        project, other = upload(), upload()
        worker = run('worker', ['--memory', '1536m', '--cpus', '3',
            '--mount', f'type=bind,source={REPOSITORY / "worker/build/install/worker/lib"},target=/app/lib,readonly',
            '-e', 'SERVER_URL=http://server:8080', '-e', 'INTERNAL_API_TOKEN=' + token,
            '-e', 'WORKER_NAME=issue65', '-e', 'WORKER_WORK_DIRECTORY=/work',
            '-e', 'WORKER_HEARTBEAT_INTERVAL_SECONDS=2'], [])
        first = job(project, 'fast.blend')
        wait(lambda: http(f'/api/v1/jobs/{first}')[1]['status'] == 'COMPLETED')
        http(f'/api/v1/jobs/{first}', method='DELETE', expected=204)
        assert http(f'/api/v1/projects/{project}')[1]['blendFiles']
        evidence['passed'].append('last_job_deleted_project_retained')
        second = job(project, 'slow.blend')
        def blender_running():
            return subprocess.run(['docker', 'exec', worker, 'pgrep', '-x', 'blender'], capture_output=True).returncode == 0
        wait(blender_running)
        http(f'/api/v1/projects/{project}', method='DELETE', expected=202)
        wait(lambda: http(f'/api/v1/projects/{project}', expected=None)[0] == 404)
        assert not blender_running()
        assert sql(f'SELECT count(*) FROM {schema}.job WHERE project_id = {project}') == '0'
        http(f'/api/v1/projects/{other}')
        evidence['passed'].append('delete_during_real_blender_render')
        docker('stop', '-t', '15', worker, active_server)
        source = (REPOSITORY / 'server/src/main/resources/metadata/analyze.py').read_text(encoding='utf-8')
        # 결과 계산은 바꾸지 않고 프로세스 중단을 관찰할 시간만 확보한다.
        (root / 'delayed-analyze.py').write_text('import time\ntime.sleep(15)\n' + source, encoding='utf-8')
        active_server = server('analysis-server', delayed=True)
        analysis_project = upload()
        with ThreadPoolExecutor(max_workers=1) as executor:
            analysis = executor.submit(http, f'/api/v1/projects/{analysis_project}/scenes?blendFile=slow.blend', expected=None)
            wait(lambda: sql(f"SELECT count(*) FROM {schema}.project_analysis_use WHERE project_id = {analysis_project} AND phase = 'RUNNING'") == '1')
            http(f'/api/v1/projects/{analysis_project}', method='DELETE', expected=202)
            assert analysis.result(timeout=30)[0] == 409
            wait(lambda: http(f'/api/v1/projects/{analysis_project}', expected=None)[0] == 404)
        assert sql(f'SELECT count(*) FROM {schema}.project_analysis_use') == '0'
        http(f'/api/v1/projects/{other}')
        evidence['passed'].append('delete_during_real_metadata_analysis')
        evidence['remainingProject'] = other
        evidence['serverJarSha256'] = hashlib.sha256(next((REPOSITORY / 'server/build/libs').glob('*-SNAPSHOT.jar')).read_bytes()).hexdigest()
    finally:
        for name in containers:
            (root / (name + '.log')).write_text(docker('logs', name), encoding='utf-8')
            docker('stop', '-t', '15', name)
        (root / 'summary.json').write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__': main()
